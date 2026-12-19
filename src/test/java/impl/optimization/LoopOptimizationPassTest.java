package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRPrinter;
import impl.ir.IRValue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static impl.ir.IRInstruction.Opcode.ADD;
import static impl.ir.IRInstruction.Opcode.LOAD;
import static impl.ir.IRInstruction.Opcode.MUL;
import static impl.ir.IRInstruction.Opcode.SDIV;
import static impl.ir.IRInstruction.Opcode.STORE;
import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/** Regression tests for LICM safety, Mem2Reg integration and loop-carried SSA. */
public final class LoopOptimizationPassTest {
    public static void main(String[] args) throws Exception {
        invariantMemoryAndSpeculation();
        nestedLoopInvariants();
        memoryInductionRequiresMem2Reg();
        ssaUnrollAndRemainder();
        System.out.println("Loop optimization regression tests passed");
    }

    private static void invariantMemoryAndSpeculation() throws Exception {
        IRModule module = new IRModule();
        IRFunction escape = new IRFunction("escape", I32,
                List.of(module.newTemp(PTR)), true);
        module.add(escape);
        IRValue.Local n = module.newTemp(I32);
        IRValue.Local x = module.newTemp(I32);
        IRFunction function = function(module, "licm", n, x);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock header = block(module, function, "header");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");

        IRValue.Local stableSlot = module.newTemp(PTR);
        IRValue.Local indexSlot = module.newTemp(PTR);
        IRValue.Local escapedSlot = module.newTemp(PTR);
        for (IRValue.Local slot : List.of(stableSlot, indexSlot, escapedSlot)) {
            entry.append(new IRInstruction.Alloca(slot, I32));
        }
        entry.append(IRInstruction.store(x, stableSlot));
        entry.append(IRInstruction.store(IRValue.Constant.i32(0), indexSlot));
        entry.append(IRInstruction.store(x, escapedSlot));
        entry.append(new IRInstruction.Call(module.newTemp(I32), escape, List.of(escapedSlot)));
        entry.append(new IRInstruction.Branch(header));

        IRInstruction index = IRInstruction.load(module.newTemp(I32), indexSlot);
        header.append(index);
        IRValue.Local condition = module.newTemp(I1);
        header.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.SLT, index.result(), n));
        header.append(new IRInstruction.Branch(condition, body, exit));

        IRInstruction load = IRInstruction.load(module.newTemp(I32), stableSlot);
        IRInstruction add = IRInstruction.binary(ADD, module.newTemp(I32), load.result(), IRValue.Constant.i32(1));
        IRInstruction multiply = IRInstruction.binary(MUL, module.newTemp(I32), add.result(), x);
        IRInstruction safeDivision = IRInstruction.binary(SDIV, module.newTemp(I32),
                multiply.result(), IRValue.Constant.i32(3));
        IRInstruction unsafeDivision = IRInstruction.binary(SDIV, module.newTemp(I32), multiply.result(), n);
        IRInstruction escapedLoad = IRInstruction.load(module.newTemp(I32), escapedSlot);
        IRInstruction increment = IRInstruction.binary(ADD, module.newTemp(I32),
                index.result(), IRValue.Constant.i32(1));
        for (IRInstruction instruction : List.of(load, add, multiply, safeDivision, unsafeDivision,
                escapedLoad, increment, IRInstruction.store(increment.result(), indexSlot),
                new IRInstruction.Branch(header))) {
            body.append(instruction);
        }
        exit.append(IRInstruction.ret(IRValue.Constant.i32(0)));

        verify(module);
        LoopInvariantCodeMotionPass pass = new LoopInvariantCodeMotionPass();
        check(pass.run(module), "LICM hoists invariant instructions");
        verify(module);
        check(load.parent() == entry && add.parent() == entry && multiply.parent() == entry
                && safeDivision.parent() == entry, "transitive invariant values hoisted");
        check(index.parent() == header && increment.parent() == body, "modified index remains in loop");
        check(unsafeDivision.parent() == body, "possibly trapping division remains in loop");
        check(escapedLoad.parent() == body, "escaped slot load remains in loop");
        check(!pass.run(module), "LICM is stable");
    }

    private static void nestedLoopInvariants() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local outerCondition = module.newTemp(I1);
        IRValue.Local innerCondition = module.newTemp(I1);
        IRValue.Local x = module.newTemp(I32);
        IRFunction function = function(module, "nested_licm", outerCondition, innerCondition, x);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock outer = block(module, function, "outer");
        IRBasicBlock innerPreheader = block(module, function, "inner.preheader");
        IRBasicBlock inner = block(module, function, "inner");
        IRBasicBlock innerBody = block(module, function, "inner.body");
        IRBasicBlock latch = block(module, function, "outer.latch");
        IRBasicBlock exit = block(module, function, "exit");
        entry.append(new IRInstruction.Branch(outer));
        outer.append(new IRInstruction.Branch(outerCondition, innerPreheader, exit));
        innerPreheader.append(new IRInstruction.Branch(inner));
        inner.append(new IRInstruction.Branch(innerCondition, innerBody, latch));
        IRInstruction add = IRInstruction.binary(ADD, module.newTemp(I32), x, IRValue.Constant.i32(1));
        innerBody.append(add);
        innerBody.append(new IRInstruction.Branch(inner));
        latch.append(new IRInstruction.Branch(outer));
        exit.append(IRInstruction.ret(IRValue.Constant.i32(0)));

        verify(module);
        check(new LoopInvariantCodeMotionPass().run(module), "nested LICM changes IR");
        verify(module);
        check(add.parent() == entry, "inner invariant also hoisted out of outer loop");
    }

    private static void memoryInductionRequiresMem2Reg() throws Exception {
        IRModule module = new IRModule();
        IRFunction write = new IRFunction("write", I32, List.of(module.newTemp(I32)), true);
        module.add(write);
        IRValue.Global total = new IRValue.Global("total");
        module.add(new IRModule.GlobalVariable(total, new IRValue.Constant(I32, "zeroinitializer")));
        IRValue.Local n = module.newTemp(I32);
        IRFunction function = function(module, "memory_unroll", n);
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock header = block(module, function, "header");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");
        IRValue.Local slot = module.newTemp(PTR);
        entry.append(new IRInstruction.Alloca(slot, I32));
        entry.append(IRInstruction.store(IRValue.Constant.i32(0), slot));
        entry.append(new IRInstruction.Branch(header));
        IRValue.Local index = module.newTemp(I32);
        header.append(IRInstruction.load(index, slot));
        IRValue.Local condition = module.newTemp(I1);
        header.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.SLE, index, n));
        header.append(new IRInstruction.Branch(condition, body, exit));
        IRValue.Local next = module.newTemp(I32);
        body.append(IRInstruction.binary(ADD, next, index, IRValue.Constant.i32(1)));
        body.append(IRInstruction.store(next, slot));
        IRValue.Local updated = module.newTemp(I32);
        body.append(IRInstruction.load(updated, slot));
        IRValue.Local oldTotal = module.newTemp(I32);
        body.append(IRInstruction.load(oldTotal, total));
        IRValue.Local newTotal = module.newTemp(I32);
        body.append(IRInstruction.binary(ADD, newTotal, oldTotal, updated));
        body.append(IRInstruction.store(newTotal, total));
        body.append(new IRInstruction.Call(module.newTemp(I32), write, List.of(updated)));
        body.append(new IRInstruction.Branch(header));
        exit.append(IRInstruction.ret(index));

        verify(module);
        LoopUnrollingPass pass = new LoopUnrollingPass();
        String before = IRPrinter.print(module);
        check(!pass.run(module) && before.equals(IRPrinter.print(module)),
                "memory-based induction is handled by Mem2Reg before unrolling");
        check(new Mem2RegPass().run(module), "induction slot promoted to SSA");
        verify(module);
        check(function.definitionOf(slot) == null && function.usersOf(slot).isEmpty(),
                "promoted induction slot has no remaining references");
        check(pass.run(module), "promoted SSA loop unrolled");
        verify(module);
        IRBasicBlock expanded = function.blocks().stream()
                .filter(block -> block.name().startsWith("unroll.body")).findFirst().orElseThrow();
        long loads = expanded.instructions().stream().filter(instruction -> instruction.opcode() == LOAD
                && instruction.operands().get(0).equals(total)).count();
        long stores = expanded.instructions().stream().filter(instruction -> instruction.opcode() == STORE
                && instruction.operands().get(1).equals(total)).count();
        long calls = expanded.instructions().stream().filter(IRInstruction.Call.class::isInstance).count();
        check(loads == 4 && stores == 4 && calls == 4, "each iteration preserves its memory accesses and calls");
        check(!pass.run(module), "unroll does not repeatedly expand group or remainder");
    }

    private static void ssaUnrollAndRemainder() throws Exception {
        IRModule module = new IRModule();
        IRFunction read = new IRFunction("read", I32, List.of(), true);
        IRFunction write = new IRFunction("write", I32, List.of(module.newTemp(I32)), true);
        module.add(read);
        module.add(write);
        IRFunction function = function(module, "main0");
        IRBasicBlock entry = block(module, function, "entry");
        IRBasicBlock header = block(module, function, "header");
        IRBasicBlock body = block(module, function, "body");
        IRBasicBlock exit = block(module, function, "exit");

        IRValue.Local n = module.newTemp(I32);
        entry.append(new IRInstruction.Call(n, read, List.of()));
        entry.append(new IRInstruction.Branch(header));
        IRValue.Local i = module.newTemp(I32);
        IRValue.Local iNext = module.newTemp(I32);
        IRValue.Local a = module.newTemp(I32);
        IRValue.Local b = module.newTemp(I32);
        IRValue.Local bNext = module.newTemp(I32);
        IRInstruction.Phi indexPhi = phi(i, IRValue.Constant.i32(0), iNext, entry, body);
        IRInstruction.Phi aPhi = phi(a, IRValue.Constant.i32(1), b, entry, body);
        IRInstruction.Phi bPhi = phi(b, IRValue.Constant.i32(2), bNext, entry, body);
        for (IRInstruction.Phi phi : List.of(indexPhi, aPhi, bPhi)) header.append(phi);
        IRValue.Local condition = module.newTemp(I1);
        header.append(new IRInstruction.Compare(condition, IRInstruction.Predicate.SLT, i, n));
        header.append(new IRInstruction.Branch(condition, body, exit));
        IRValue.Local sum = module.newTemp(I32);
        body.append(IRInstruction.binary(ADD, sum, a, b));
        body.append(IRInstruction.binary(ADD, bNext, sum, i));
        body.append(IRInstruction.binary(ADD, iNext, i, IRValue.Constant.i32(1)));
        body.append(new IRInstruction.Branch(header));
        for (IRValue value : List.of(i, a, b)) {
            exit.append(new IRInstruction.Call(module.newTemp(I32), write, List.of(value)));
        }
        exit.append(IRInstruction.ret(IRValue.Constant.i32(0)));

        verify(module);
        String before = IRPrinter.print(module);
        LoopUnrollingPass pass = new LoopUnrollingPass();
        check(pass.run(module), "SSA loop unrolled");
        verify(module);
        check(indexPhi.incoming().get(0).block().name().startsWith("unroll.cond"),
                "original loop receives state from fast loop");
        check(!pass.run(module), "SSA unroll is stable");
        compareExecutions(before, IRPrinter.print(module));
    }

    private static IRInstruction.Phi phi(IRValue.Local result, IRValue initial, IRValue backedge,
                                         IRBasicBlock preheader, IRBasicBlock body) {
        return new IRInstruction.Phi(result, List.of(
                new IRInstruction.Phi.Incoming(initial, preheader),
                new IRInstruction.Phi.Incoming(backedge, body)));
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

    private static void verify(IRModule module) throws Exception {
        Path path = Files.createTempFile("project6-loop-", ".ll");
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

    private static void compareExecutions(String before, String after) throws Exception {
        Path directory = Files.createTempDirectory("project6-loop-native-");
        Path beforeIR = directory.resolve("before.ll");
        Path afterIR = directory.resolve("after.ll");
        Path beforeExe = directory.resolve("before");
        Path afterExe = directory.resolve("after");
        try {
            compile(before, beforeIR, beforeExe);
            compile(after, afterIR, afterExe);
            for (int n : List.of(-1, 0, 1, 2, 3, 4, 5, 7, 8, 9, 13)) {
                String input = n + "\n";
                check(run(beforeExe, input).equals(run(afterExe, input)),
                        "SSA loop-carried state and remainder, n=" + n);
            }
        } finally {
            for (Path path : List.of(beforeIR, afterIR, beforeExe, afterExe, directory)) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void compile(String ir, Path path, Path exe) throws Exception {
        Files.writeString(path, ir);
        String clang = System.getenv().getOrDefault("P6_CLANG", "clang-19");
        Process process = new ProcessBuilder(clang, "-O0", "-Wno-override-module", path.toString(),
                "runtime/runtime.c", "-o", exe.toString()).inheritIO().start();
        check(process.waitFor() == 0, "native compile failed");
    }

    private static String run(Path exe, String input) throws Exception {
        Process process = new ProcessBuilder(exe.toString()).redirectErrorStream(true).start();
        try {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0, "native run failed");
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
