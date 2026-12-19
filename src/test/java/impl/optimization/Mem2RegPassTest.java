package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRPrinter;
import impl.ir.IRType;
import impl.ir.IRValue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static impl.ir.IRInstruction.Opcode.ADD;
import static impl.ir.IRInstruction.Opcode.ALLOCA;
import static impl.ir.IRInstruction.Opcode.LOAD;
import static impl.ir.IRInstruction.Opcode.STORE;
import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/** Standalone tests for full dominator rebuilds and pruned SSA promotion. */
public final class Mem2RegPassTest {
    private static final IRValue.Constant UNDEFINED = new IRValue.Constant(I32, "undef");
    private static final Mem2RegPass PASS = new Mem2RegPass();

    public static void main(String[] args) throws Exception {
        dominatorsAndRebuild();
        straightLineAndUninitialized();
        branchAndUnreachableEdges();
        uninitializedBranch();
        loopAndExistingPhi();
        escapedAndAggregateSlots();
        System.out.println("Mem2Reg regression tests passed");
    }

    private static void dominatorsAndRebuild() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local condition = module.newTemp(I1);
        IRFunction function = function(module, "dominators", condition);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock left = block(module, function, "left");
        IRBasicBlock right = block(module, function, "right");
        IRBasicBlock join = block(module, function, "join");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");
        IRBasicBlock dead = block(module, function, "dead");

        IRInstruction.Branch branch = new IRInstruction.Branch(condition, left, right);
        entry.append(branch);
        left.append(new IRInstruction.Branch(join));
        right.append(new IRInstruction.Branch(join));
        join.append(new IRInstruction.Branch(condition, body, exit));
        body.append(new IRInstruction.Branch(join));
        exit.append(IRInstruction.ret(IRValue.Constant.i32(0)));
        dead.append(new IRInstruction.Branch(join));

        verify(module);
        DominatorTree tree = new DominatorTree(function);
        check(tree.immediateDominator(entry) == null, "entry has no immediate dominator");
        check(tree.immediateDominator(join) == entry, "diamond immediate dominator");
        check(tree.immediateDominator(body) == join && tree.immediateDominator(exit) == join,
                "loop immediate dominators");
        check(tree.frontier(left).equals(Set.of(join)) && tree.frontier(right).equals(Set.of(join)),
                "diamond dominance frontiers");
        check(tree.frontier(join).equals(Set.of(join)) && tree.frontier(body).equals(Set.of(join)),
                "loop header and latch frontiers");
        check(Set.copyOf(tree.children(entry)).equals(Set.of(left, right, join)), "dominator children");
        check(!tree.isReachable(dead) && !tree.dominates(entry, dead), "unreachable block excluded");
        check(!tree.dominates(left, join) && tree.dominates(join, body), "dominates query");

        branch.setTarget(1, left);
        verify(module);
        DominatorTree rebuilt = new DominatorTree(function);
        check(rebuilt.immediateDominator(join) == left && !rebuilt.isReachable(right),
                "dominator tree fully rebuilt for modified CFG");
        check(rebuilt.predecessors(left).equals(List.of(entry)), "duplicate edges deduplicated for analysis");
        check(tree.immediateDominator(join) == entry, "old analysis remains a snapshot");
    }

    private static void straightLineAndUninitialized() throws Exception {
        IRModule module = new IRModule();
        IRFunction read = new IRFunction("read", I32, List.of(), true);
        module.add(read);
        IRValue.Local parameter = module.newTemp(I32);
        IRFunction function = function(module, "straight_line", parameter);
        IRBasicBlock entry = block(module, function, "entry");
        IRValue.Local x = alloca(module, entry);
        IRValue.Local y = alloca(module, entry);
        IRValue.Local unused = alloca(module, entry);
        IRValue.Local uninitialized = alloca(module, entry);

        entry.append(IRInstruction.store(parameter, x));
        IRValue.Local first = load(module, entry, x);
        entry.append(IRInstruction.store(first, y));
        IRValue.Local second = load(module, entry, y);
        entry.append(IRInstruction.store(IRValue.Constant.i32(17), x));
        IRValue.Local latest = load(module, entry, x);
        IRValue.Local neverWritten = load(module, entry, uninitialized);
        IRInstruction undefinedUse = IRInstruction.binary(ADD, module.newTemp(I32), neverWritten, second);
        entry.append(undefinedUse);
        IRInstruction call = new IRInstruction.Call(module.newTemp(I32), read, List.of());
        entry.append(call);
        entry.append(IRInstruction.store(call.result(), unused));
        IRInstruction sum = IRInstruction.binary(ADD, module.newTemp(I32), second, latest);
        entry.append(sum);
        entry.append(IRInstruction.ret(sum.result()));

        promoteAndVerify(module);
        check(entry.instructions().stream().noneMatch(Mem2RegPassTest::memoryInstruction),
                "all eligible straight-line memory operations removed");
        check(sum.operands().equals(List.of(parameter, IRValue.Constant.i32(17))),
                "load-to-store forwarding and updated values");
        check(undefinedUse.operands().equals(List.of(UNDEFINED, parameter)),
                "uninitialized load becomes undef");
        check(call.parent() == entry, "store-only promotion retains side-effectful computation");
    }

    private static void branchAndUnreachableEdges() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local condition = module.newTemp(I1);
        IRFunction function = function(module, "branch_phi", condition);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock left = block(module, function, "left");
        IRBasicBlock right = block(module, function, "right");
        IRBasicBlock join = block(module, function, "join");
        IRBasicBlock dead = block(module, function, "dead");
        IRValue.Local slot = alloca(module, entry);

        entry.append(IRInstruction.store(IRValue.Constant.i32(5), slot));
        entry.append(new IRInstruction.Branch(condition, left, right));
        left.append(IRInstruction.store(IRValue.Constant.i32(8), slot));
        left.append(new IRInstruction.Branch(condition, join, join));
        right.append(new IRInstruction.Branch(join));
        IRValue.Local result = load(module, join, slot);
        join.append(IRInstruction.ret(result));
        IRValue.Local deadLoad = load(module, dead, slot);
        dead.append(IRInstruction.store(deadLoad, slot));
        dead.append(new IRInstruction.Branch(join));

        promoteAndVerify(module);
        IRInstruction.Phi phi = (IRInstruction.Phi) join.instructions().get(0);
        check(phi.incoming().size() == 4, "Phi has every CFG edge, including duplicate and unreachable edges");
        check(phi.incoming().stream().filter(in -> in.block() == left
                && in.value().equals(IRValue.Constant.i32(8))).count() == 2, "duplicate edges have equal values");
        check(phi.incoming().contains(new IRInstruction.Phi.Incoming(IRValue.Constant.i32(5), right)),
                "branch without store receives dominating value");
        check(phi.incoming().contains(new IRInstruction.Phi.Incoming(UNDEFINED, dead)),
                "unreachable edge gets undef");
        check(dead.instructions().size() == 1, "unreachable accesses to removed slot eliminated");
        check(join.terminator().operands().equals(List.of(phi.result())), "load replaced by Phi");
    }

    private static void uninitializedBranch() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local condition = module.newTemp(I1);
        IRFunction function = function(module, "uninitialized_branch", condition);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock initialized = block(module, function, "initialized");
        IRBasicBlock join = block(module, function, "join");
        IRValue.Local slot = alloca(module, entry);
        entry.append(new IRInstruction.Branch(condition, initialized, join));
        initialized.append(IRInstruction.store(IRValue.Constant.i32(42), slot));
        initialized.append(new IRInstruction.Branch(join));
        join.append(IRInstruction.ret(load(module, join, slot)));

        promoteAndVerify(module);
        IRInstruction.Phi phi = (IRInstruction.Phi) join.instructions().get(0);
        check(phi.incoming().contains(new IRInstruction.Phi.Incoming(UNDEFINED, entry)),
                "uninitialized reachable path gets undef");
        check(phi.incoming().contains(new IRInstruction.Phi.Incoming(IRValue.Constant.i32(42), initialized)),
                "initialized path keeps stored value");
    }

    private static void loopAndExistingPhi() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local n = module.newTemp(I32);
        IRFunction function = function(module, "loop", n);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock header = block(module, function, "header");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");
        IRValue.Local indexSlot = alloca(module, entry);
        IRValue.Local sumSlot = alloca(module, entry);
        IRValue.Local scratchSlot = alloca(module, entry);
        entry.append(IRInstruction.store(IRValue.Constant.i32(0), indexSlot));
        entry.append(IRInstruction.store(IRValue.Constant.i32(0), sumSlot));
        entry.append(new IRInstruction.Branch(header));

        IRValue.Local sumLoad = module.newTemp(I32);
        IRValue.Local previous = module.newTemp(I32);
        IRInstruction.Phi existing = new IRInstruction.Phi(previous, List.of(
                new IRInstruction.Phi.Incoming(IRValue.Constant.i32(0), entry),
                new IRInstruction.Phi.Incoming(sumLoad, body)));
        header.append(existing);
        IRValue.Local index = load(module, header, indexSlot);
        IRValue.Local condition = module.newTemp(I1);
        header.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.SLT, index, n));
        header.append(new IRInstruction.Branch(condition, body, exit));

        body.append(IRInstruction.load(sumLoad, sumSlot));
        body.append(IRInstruction.store(index, scratchSlot));
        IRValue.Local scratch = load(module, body, scratchSlot);
        IRValue.Local sum = module.newTemp(I32);
        body.append(IRInstruction.binary(ADD, sum, sumLoad, scratch));
        IRValue.Local total = module.newTemp(I32);
        body.append(IRInstruction.binary(ADD, total, sum, previous));
        body.append(IRInstruction.store(total, sumSlot));
        IRValue.Local next = module.newTemp(I32);
        body.append(IRInstruction.binary(ADD, next, index, IRValue.Constant.i32(1)));
        body.append(IRInstruction.store(next, indexSlot));
        body.append(new IRInstruction.Branch(header));
        exit.append(IRInstruction.ret(load(module, exit, sumSlot)));

        promoteAndVerify(module);
        List<IRInstruction.Phi> phis = header.instructions().stream()
                .filter(IRInstruction.Phi.class::isInstance).map(IRInstruction.Phi.class::cast).toList();
        check(phis.size() == 3, "two loop-carried Phis plus original Phi; scratch slot has no Phi");
        check(phis.get(0) == existing, "new Phis are inserted after existing ones");
        check(existing.incoming().get(1).value() != sumLoad, "backedge use of removed load rewritten");
        check(function.blocks().stream().flatMap(block -> block.instructions().stream())
                .noneMatch(Mem2RegPassTest::memoryInstruction), "loop uses SSA values only");
    }

    private static void escapedAndAggregateSlots() throws Exception {
        IRModule module = new IRModule();
        IRFunction escape = new IRFunction("escape", I32, List.of(module.newTemp(PTR)), true);
        module.add(escape);
        IRValue.Global global = new IRValue.Global("global_int");
        module.add(new IRModule.GlobalVariable(global, new IRValue.Constant(I32, "zeroinitializer")));
        IRFunction function = function(module, "escape_and_aggregate");
        IRBasicBlock entry = block(module, function, "entry");
        IRValue.Local escaping = alloca(module, entry);
        IRValue.Local derived = alloca(module, entry);
        IRValue.Local scalar = alloca(module, entry);
        IRValue.Local array = module.newTemp(PTR);
        IRType.Array arrayType = new IRType.Array(2, I32);
        entry.append(new IRInstruction.Alloca(array, arrayType));

        entry.append(IRInstruction.store(IRValue.Constant.i32(7), escaping));
        entry.append(new IRInstruction.Call(module.newTemp(I32), escape, List.of(escaping)));
        IRValue.Local address = module.newTemp(PTR);
        entry.append(new IRInstruction.Gep(address, I32, derived, List.of(IRValue.Constant.i32(0))));
        entry.append(IRInstruction.store(IRValue.Constant.i32(3), address));
        IRValue.Local element = module.newTemp(PTR);
        entry.append(new IRInstruction.Gep(element, arrayType, array,
                List.of(IRValue.Constant.i32(0), IRValue.Constant.i32(1))));
        entry.append(IRInstruction.store(IRValue.Constant.i32(2), element));
        entry.append(IRInstruction.store(IRValue.Constant.i32(1), global));
        entry.append(IRInstruction.store(IRValue.Constant.i32(9), scalar));
        IRValue.Local value = load(module, entry, scalar);
        IRValue.Local former = load(module, entry, escaping);
        IRInstruction sum = IRInstruction.binary(ADD, module.newTemp(I32), value, former);
        entry.append(sum);
        entry.append(IRInstruction.ret(sum.result()));

        promoteAndVerify(module);
        check(function.definitionOf(scalar) == null, "ordinary int slot promoted");
        check(function.definitionOf(escaping) != null && function.definitionOf(derived) != null
                && function.definitionOf(array) != null, "escaping, GEP and aggregate allocas retained");
        check(function.usersOf(global).size() == 1, "global storage remains");
        check(sum.operands().get(0).equals(IRValue.Constant.i32(9)), "unrelated promoted value replaced");
    }

    private static IRValue.Local alloca(IRModule module, IRBasicBlock block) {
        IRValue.Local slot = module.newTemp(PTR);
        block.append(new IRInstruction.Alloca(slot, I32));
        return slot;
    }

    private static IRValue.Local load(IRModule module, IRBasicBlock block, IRValue address) {
        IRValue.Local result = module.newTemp(I32);
        block.append(IRInstruction.load(result, address));
        return result;
    }

    private static boolean memoryInstruction(IRInstruction instruction) {
        return instruction.opcode() == ALLOCA || instruction.opcode() == LOAD || instruction.opcode() == STORE;
    }

    private static IRFunction function(IRModule module, String name, IRValue.Local... parameters) {
        IRFunction function = new IRFunction(name, I32, List.of(parameters), false);
        module.add(function);
        return function;
    }

    private static IRBasicBlock block(IRModule module, IRFunction function, String prefix) {
        IRBasicBlock block = module.newBlock(prefix);
        function.addBlock(block);
        return block;
    }

    private static void promoteAndVerify(IRModule module) throws Exception {
        verify(module);
        check(PASS.run(module), "Mem2Reg changes eligible slots");
        verify(module);
        check(!PASS.run(module), "Mem2Reg is stable");
    }

    private static void verify(IRModule module) throws Exception {
        Path path = Files.createTempFile("project6-mem2reg-", ".ll");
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
