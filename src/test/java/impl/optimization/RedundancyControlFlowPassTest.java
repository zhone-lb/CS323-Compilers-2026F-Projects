package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRPrinter;
import impl.ir.IRValue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static impl.ir.IRInstruction.Opcode.ADD;
import static impl.ir.IRInstruction.Opcode.MUL;
import static impl.ir.IRInstruction.Opcode.SUB;
import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/** Standalone regression tests for local CSE, CFG edits and DCE. */
public final class RedundancyControlFlowPassTest {
    private static final CommonSubexpressionEliminationPass CSE = new CommonSubexpressionEliminationPass();
    private static final RedundancyControlFlowPass PASS = new RedundancyControlFlowPass();

    public static void main(String[] args) throws Exception {
        localExpressionsAndSideEffects();
        canonicalComparisons();
        cseUpdatesLoopPhi();
        mergedBlocksExposeCse();
        constantBranchAndUnreachablePhi();
        duplicateBranchEdges();
        mergedBlockUpdatesPhi();
        loopPhiAndDeadCycle();
        System.out.println("RedundancyControlFlowPass regression tests passed");
    }

    private static void localExpressionsAndSideEffects() throws Exception {
        IRModule module = new IRModule();
        IRFunction read = new IRFunction("read", I32, List.of(), true);
        module.add(read);
        IRValue.Local x = module.newTemp(I32);
        IRValue.Local y = module.newTemp(I32);
        IRFunction function = function(module, "local_expressions", x, y);
        IRBasicBlock entry = block(module, function, "entry");

        IRInstruction add = IRInstruction.binary(ADD, module.newTemp(I32), x, y);
        IRInstruction duplicate = IRInstruction.binary(ADD, module.newTemp(I32), y, x);
        IRInstruction subtract = IRInstruction.binary(SUB, module.newTemp(I32),
                add.result(), duplicate.result());
        IRInstruction deadAdd = IRInstruction.binary(ADD, module.newTemp(I32),
                x, IRValue.Constant.i32(9));
        IRInstruction deadMultiply = IRInstruction.binary(MUL, module.newTemp(I32),
                deadAdd.result(), y);
        IRInstruction equal = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.EQ, x, y);
        IRInstruction equalDuplicate = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.EQ, y, x);
        IRInstruction notEqual = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.NE, x, y);
        IRInstruction equalInt = IRInstruction.zext(module.newTemp(I32), equal.result());
        IRInstruction equalIntDuplicate = IRInstruction.zext(module.newTemp(I32), equalDuplicate.result());
        IRInstruction notEqualInt = IRInstruction.zext(module.newTemp(I32), notEqual.result());
        IRInstruction sum = IRInstruction.binary(ADD, module.newTemp(I32),
                equalInt.result(), equalIntDuplicate.result());
        IRInstruction total = IRInstruction.binary(ADD, module.newTemp(I32), sum.result(), notEqualInt.result());
        IRInstruction result = IRInstruction.binary(ADD, module.newTemp(I32), subtract.result(), total.result());
        IRInstruction call = new IRInstruction.Call(module.newTemp(I32), read, List.of());
        IRInstruction slot = new IRInstruction.Alloca(module.newTemp(PTR), I32);
        IRInstruction store = IRInstruction.store(x, slot.result());
        IRInstruction load = IRInstruction.load(module.newTemp(I32), slot.result());
        for (IRInstruction instruction : List.of(add, duplicate, subtract, deadAdd,
                deadMultiply, equal, equalDuplicate, notEqual, equalInt, equalIntDuplicate, notEqualInt,
                sum, total, result, call, slot, store, load, IRInstruction.ret(result.result()))) {
            entry.append(instruction);
        }

        optimizeAndVerify(module);
        check(duplicate.parent() == null, "commutative CSE");
        check(subtract.operands().equals(List.of(add.result(), add.result())), "CSE replaces uses");
        check(deadAdd.parent() == null && deadMultiply.parent() == null, "DCE removes dead chains");
        check(equalDuplicate.parent() == null && equalIntDuplicate.parent() == null,
                "CSE handles commutative comparisons and casts");
        check(notEqual.parent() == entry, "CSE distinguishes comparison predicates");
        check(call.parent() == entry && store.parent() == entry && load.parent() == entry,
                "DCE retains calls and memory accesses");
    }

    private static void canonicalComparisons() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local x = module.newTemp(I32);
        IRValue.Local y = module.newTemp(I32);
        IRFunction function = function(module, "canonical_comparisons", x, y);
        IRBasicBlock entry = block(module, function, "entry");

        IRInstruction greater = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.SGT, y, x);
        IRInstruction less = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.SLT, x, y);
        IRInstruction lessEqual = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.SLE, x, y);
        IRInstruction greaterEqual = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.SGE, y, x);
        IRInstruction opposite = new IRInstruction.Compare(module.newTemp(I1),
                IRInstruction.Predicate.SLT, y, x);
        IRInstruction strict = IRInstruction.zext(module.newTemp(I32), less.result());
        IRInstruction inclusive = IRInstruction.zext(module.newTemp(I32), greaterEqual.result());
        IRInstruction sum = IRInstruction.binary(ADD, module.newTemp(I32),
                strict.result(), inclusive.result());
        for (IRInstruction instruction : List.of(greater, less, lessEqual, greaterEqual,
                opposite, strict, inclusive, sum, IRInstruction.ret(sum.result()))) {
            entry.append(instruction);
        }

        verify(module);
        check(CSE.run(module), "standalone CSE recognizes reversed relational predicates");
        verify(module);
        check(less.parent() == null && strict.operands().get(0) == greater.result(),
                "y > x and x < y share a representative");
        check(greaterEqual.parent() == null && inclusive.operands().get(0) == lessEqual.result(),
                "x <= y and y >= x share a representative");
        check(opposite.parent() == entry && lessEqual.parent() == entry,
                "opposite or inclusive predicates are distinct; CSE does not run DCE");
        check(!CSE.run(module), "standalone CSE is stable");
    }

    private static void cseUpdatesLoopPhi() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local n = module.newTemp(I32);
        IRFunction function = function(module, "cse_loop_phi", n);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock header = block(module, function, "header");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");

        IRValue.Local index = module.newTemp(I32);
        IRInstruction add = IRInstruction.binary(ADD, module.newTemp(I32), index, IRValue.Constant.i32(1));
        IRInstruction duplicate = IRInstruction.binary(ADD, module.newTemp(I32), IRValue.Constant.i32(1), index);
        entry.append(new IRInstruction.Branch(header));
        IRInstruction.Phi phi = new IRInstruction.Phi(index, List.of(
                new IRInstruction.Phi.Incoming(IRValue.Constant.i32(0), entry),
                new IRInstruction.Phi.Incoming(duplicate.result(), body)));
        header.append(phi);
        IRValue.Local condition = module.newTemp(I1);
        header.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.SLT, index, n));
        header.append(new IRInstruction.Branch(condition, body, exit));
        body.append(add);
        body.append(duplicate);
        body.append(new IRInstruction.Branch(header));
        exit.append(IRInstruction.ret(index));

        verify(module);
        check(CSE.run(module), "duplicate loop expression eliminated");
        verify(module);
        check(duplicate.parent() == null && phi.incoming().get(1).value() == add.result(),
                "batched use replacement updates earlier-layout loop phi");
        check(!CSE.run(module), "loop CSE is stable");
    }

    private static void mergedBlocksExposeCse() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local x = module.newTemp(I32);
        IRValue.Local y = module.newTemp(I32);
        IRFunction function = function(module, "merged_cse", x, y);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock next = block(module, function, "next");
        IRInstruction add = IRInstruction.binary(ADD, module.newTemp(I32), x, y);
        IRInstruction duplicate = IRInstruction.binary(ADD, module.newTemp(I32), y, x);
        IRInstruction sum = IRInstruction.binary(ADD, module.newTemp(I32), add.result(), duplicate.result());
        entry.append(add);
        entry.append(new IRInstruction.Branch(next));
        next.append(duplicate);
        next.append(sum);
        next.append(IRInstruction.ret(sum.result()));

        verify(module);
        check(!CSE.run(module), "CSE does not eliminate expressions across separate blocks");
        optimizeAndVerify(module);
        check(next.parent() == null && duplicate.parent() == null,
                "pipeline repeats CSE after CFG block merge");
        check(sum.operands().equals(List.of(add.result(), add.result())), "merged CSE replaces uses");
    }

    private static void constantBranchAndUnreachablePhi() throws Exception {
        IRModule module = new IRModule();
        IRFunction read = new IRFunction("read", I32, List.of(), true);
        module.add(read);
        IRFunction function = function(module, "constant_branch");
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock dead = block(module, function, "dead");
        IRBasicBlock deadLoop = block(module, function, "dead.loop");
        IRBasicBlock live = block(module, function, "live");
        IRBasicBlock join = block(module, function, "join");

        IRValue.Local condition = module.newTemp(I1);
        entry.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.NE,
                IRValue.Constant.i32(0), IRValue.Constant.i32(0)));
        entry.append(new IRInstruction.Branch(condition, dead, live));
        IRValue.Local deadValue = module.newTemp(I32);
        dead.append(new IRInstruction.Call(deadValue, read, List.of()));
        dead.append(new IRInstruction.Branch(deadLoop));
        deadLoop.append(new IRInstruction.Branch(new IRValue.Constant(I1, "false"), deadLoop, join));
        live.append(new IRInstruction.Branch(join));
        IRValue.Local result = module.newTemp(I32);
        join.append(new IRInstruction.Phi(result, List.of(
                new IRInstruction.Phi.Incoming(deadValue, deadLoop),
                new IRInstruction.Phi.Incoming(IRValue.Constant.i32(5), live))));
        join.append(IRInstruction.ret(result));

        optimizeAndVerify(module);
        check(function.blocks().equals(List.of(entry)), "unreachable blocks removed; live chain merged");
        check(entry.instructions().size() == 1, "dead comparison and phi eliminated");
        check(entry.terminator().operands().equals(List.of(IRValue.Constant.i32(5))),
                "phi selects reachable value");
    }

    private static void duplicateBranchEdges() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local condition = module.newTemp(I1);
        IRFunction function = function(module, "duplicate_edges", condition);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock join = block(module, function, "join");

        entry.append(new IRInstruction.Branch(condition, join, join));
        IRValue.Local result = module.newTemp(I32);
        IRValue.Constant value = IRValue.Constant.i32(9);
        join.append(new IRInstruction.Phi(result, List.of(
                new IRInstruction.Phi.Incoming(value, entry),
                new IRInstruction.Phi.Incoming(value, entry))));
        join.append(IRInstruction.ret(result));

        optimizeAndVerify(module);
        check(function.blocks().equals(List.of(entry)), "duplicate branch edges simplified");
        check(entry.terminator().operands().equals(List.of(value)), "one phi edge remains before folding");
    }

    private static void mergedBlockUpdatesPhi() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local condition = module.newTemp(I1);
        IRValue.Local x = module.newTemp(I32);
        IRFunction function = function(module, "merge_phi", condition, x);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock left = block(module, function, "left");
        IRBasicBlock bridge = block(module, function, "bridge");
        IRBasicBlock right = block(module, function, "right");
        IRBasicBlock join = block(module, function, "join");

        entry.append(new IRInstruction.Branch(condition, left, right));
        left.append(new IRInstruction.Branch(bridge));
        IRInstruction leftAdd = IRInstruction.binary(ADD, module.newTemp(I32), x, IRValue.Constant.i32(1));
        bridge.append(leftAdd);
        bridge.append(new IRInstruction.Branch(join));
        IRInstruction rightAdd = IRInstruction.binary(ADD, module.newTemp(I32), x, IRValue.Constant.i32(1));
        right.append(rightAdd);
        right.append(new IRInstruction.Branch(join));
        IRValue.Local result = module.newTemp(I32);
        IRInstruction.Phi phi = new IRInstruction.Phi(result, List.of(
                new IRInstruction.Phi.Incoming(leftAdd.result(), bridge),
                new IRInstruction.Phi.Incoming(rightAdd.result(), right)));
        join.append(phi);
        IRValue.Local equalResult = module.newTemp(I32);
        IRInstruction.Phi equalPhi = new IRInstruction.Phi(equalResult, List.of(
                new IRInstruction.Phi.Incoming(x, bridge),
                new IRInstruction.Phi.Incoming(x, right)));
        join.append(equalPhi);
        IRInstruction sum = IRInstruction.binary(ADD, module.newTemp(I32), result, equalResult);
        join.append(sum);
        join.append(IRInstruction.ret(sum.result()));

        optimizeAndVerify(module);
        check(bridge.parent() == null && leftAdd.parent() == left, "bridge merged");
        check(rightAdd.parent() == right, "CSE remains local to each block");
        check(phi.incoming().get(0).block() == left && phi.incoming().get(1).block() == right,
                "merge relabels successor phi");
        check(equalPhi.parent() == null && sum.operands().get(1) == x,
                "equal phi inputs replaced even with distinct predecessors");
    }

    private static void loopPhiAndDeadCycle() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local n = module.newTemp(I32);
        IRFunction function = function(module, "loop_phi", n);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock header = block(module, function, "header");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");

        entry.append(new IRInstruction.Branch(header));
        IRValue.Local index = module.newTemp(I32);
        IRValue.Local next = module.newTemp(I32);
        IRInstruction.Phi indexPhi = new IRInstruction.Phi(index, List.of(
                new IRInstruction.Phi.Incoming(IRValue.Constant.i32(0), entry),
                new IRInstruction.Phi.Incoming(next, body)));
        IRValue.Local unused = module.newTemp(I32);
        IRValue.Local unusedNext = module.newTemp(I32);
        IRInstruction.Phi deadPhi = new IRInstruction.Phi(unused, List.of(
                new IRInstruction.Phi.Incoming(IRValue.Constant.i32(0), entry),
                new IRInstruction.Phi.Incoming(unusedNext, body)));
        header.append(indexPhi);
        header.append(deadPhi);
        header.append(new IRInstruction.Branch(body));
        body.append(IRInstruction.binary(ADD, next, index, IRValue.Constant.i32(1)));
        IRInstruction deadAdd = IRInstruction.binary(ADD, unusedNext, unused, IRValue.Constant.i32(1));
        body.append(deadAdd);
        IRValue.Local condition = module.newTemp(I1);
        body.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.SLT, next, n));
        body.append(new IRInstruction.Branch(condition, header, exit));
        exit.append(IRInstruction.ret(next));

        optimizeAndVerify(module);
        check(body.parent() == null, "loop body merged into header");
        check(indexPhi.incoming().get(1).block() == header, "loop phi updated for self-loop");
        check(deadPhi.parent() == null && deadAdd.parent() == null, "dead phi cycle removed");
    }

    private static IRFunction function(IRModule module, String name, IRValue.Local... parameters) {
        IRFunction function = new IRFunction(name, I32, List.of(parameters), false);
        module.add(function);
        return function;
    }

    private static IRBasicBlock block(IRModule module, IRFunction function, String name) {
        IRBasicBlock block = module.newBlock(name);
        function.addBlock(block);
        return block;
    }

    private static void optimizeAndVerify(IRModule module) throws Exception {
        verify(module);
        check(runCleanup(module), "first pass should change IR");
        verify(module);
        check(!runCleanup(module), "second pass should be a no-op");
    }

    private static boolean runCleanup(IRModule module) {
        boolean changed = false;
        boolean roundChanged;
        do {
            roundChanged = CSE.run(module);
            roundChanged |= PASS.run(module);
            changed |= roundChanged;
        } while (roundChanged);
        return changed;
    }

    private static void verify(IRModule module) throws Exception {
        Path path = Files.createTempFile("project6-c-pass-", ".ll");
        try {
            Files.writeString(path, IRPrinter.print(module));
            String opt = System.getenv().getOrDefault("P6_OPT", "opt-19");
            Process process = new ProcessBuilder(opt, "-passes=verify", "-disable-output", path.toString())
                    .inheritIO().start();
            check(process.waitFor() == 0, "LLVM verifier rejected IR");
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
