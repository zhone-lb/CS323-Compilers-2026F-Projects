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

import static impl.ir.IRInstruction.Opcode.AND;
import static impl.ir.IRInstruction.Opcode.ASHR;
import static impl.ir.IRInstruction.Opcode.LSHR;
import static impl.ir.IRInstruction.Opcode.MUL;
import static impl.ir.IRInstruction.Opcode.SDIV;
import static impl.ir.IRInstruction.Opcode.SHL;
import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/** Regression coverage for new binary opcodes and memory aliasing across calls. */
public final class ArithmeticMemoryOptimizationTest {
    public static void main(String[] args) throws Exception {
        binaryInstructionPrinting();
        arithmeticStrengthReduction();
        constantBranchFolding();
        aggregateMemoryAcrossCall();
        System.out.println("Arithmetic and memory optimization regression tests passed");
    }

    private static void binaryInstructionPrinting() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local parameter = module.newTemp(I32);
        IRFunction function = new IRFunction("binary_opcodes", I32, List.of(parameter), false);
        module.add(function);
        IRBasicBlock entry = module.newBlock("entry");
        function.addBlock(entry);
        IRValue value = parameter;
        for (IRInstruction.Opcode opcode : List.of(SHL, LSHR, ASHR, AND)) {
            IRValue.Local result = module.newTemp(I32);
            entry.append(IRInstruction.binary(opcode, result, value, IRValue.Constant.i32(1)));
            value = result;
        }
        entry.append(IRInstruction.ret(value));
        verify(module);
    }

    private static void arithmeticStrengthReduction() throws Exception {
        IRModule module = new IRModule();
        IRValue.Local x = module.newTemp(I32);
        IRFunction function = new IRFunction("strength_reduction", I32, List.of(x), false);
        module.add(function);
        IRBasicBlock entry = module.newBlock("entry");
        function.addBlock(entry);
        IRValue.Local product = module.newTemp(I32);
        entry.append(IRInstruction.binary(MUL, product, x, IRValue.Constant.i32(6)));
        IRValue.Local quotient = module.newTemp(I32);
        entry.append(IRInstruction.binary(SDIV, quotient, product, IRValue.Constant.i32(-4)));
        entry.append(IRInstruction.ret(quotient));

        verify(module);
        ArithmeticOptimization pass = new ArithmeticOptimization();
        check(pass.run(module), "constant multiplication and division are reduced");
        verify(module);
        String ir = IRPrinter.print(module);
        check(ir.contains("shl i32") && ir.contains("ashr i32") && ir.contains("and i32"),
                "strength reduction emits valid shift/mask instructions");
        check(!pass.run(module), "arithmetic optimization is stable");
    }

    private static void constantBranchFolding() throws Exception {
        IRModule module = new IRModule();
        IRFunction function = new IRFunction("constant_branches", I32, List.of(), false);
        module.add(function);
        IRBasicBlock entry = module.newBlock("entry");
        IRBasicBlock unexpected = module.newBlock("unexpected");
        IRBasicBlock next = module.newBlock("next");
        IRBasicBlock exit = module.newBlock("exit");
        for (IRBasicBlock block : List.of(entry, unexpected, next, exit)) function.addBlock(block);

        IRValue.Local falseValue = module.newTemp(I1);
        entry.append(new IRInstruction.Compare(falseValue, IRInstruction.Predicate.NE,
                IRValue.Constant.i32(0), IRValue.Constant.i32(0)));
        entry.append(new IRInstruction.Branch(falseValue, unexpected, next));
        IRValue.Local trueValue = module.newTemp(I1);
        next.append(new IRInstruction.Compare(trueValue, IRInstruction.Predicate.NE,
                IRValue.Constant.i32(1), IRValue.Constant.i32(0)));
        next.append(new IRInstruction.Branch(trueValue, exit, unexpected));
        unexpected.append(IRInstruction.ret(IRValue.Constant.i32(99)));
        exit.append(IRInstruction.ret(IRValue.Constant.i32(0)));

        verify(module);
        check(new ArithmeticOptimization().run(module), "constant comparisons folded");
        check(entry.terminator().operands().equals(List.of(IRValue.Constant.i1("false"))),
                "0 != 0 folds to false");
        check(next.terminator().operands().equals(List.of(IRValue.Constant.i1("true"))),
                "1 != 0 folds to true");
        new RedundancyControlFlowPass().run(module);
        verify(module);
        check(function.blocks().equals(List.of(entry))
                && entry.terminator().operands().equals(List.of(IRValue.Constant.i32(0))),
                "constant CFG cleanup selects the correct branch");
    }

    private static void aggregateMemoryAcrossCall() throws Exception {
        IRModule module = new IRModule();
        IRType.Struct pairType = new IRType.Struct("Pair");
        IRType.Array arrayType = new IRType.Array(2, I32);
        module.add(new IRModule.StructDefinition(pairType, List.of(arrayType)));
        IRFunction mutate = new IRFunction("mutate", I32, List.of(module.newTemp(PTR)), true);
        module.add(mutate);
        IRFunction function = new IRFunction("aggregate_alias", I32, List.of(), false);
        module.add(function);
        IRBasicBlock entry = module.newBlock("entry");
        function.addBlock(entry);
        IRValue.Local pair = module.newTemp(PTR);
        IRValue.Local copy = module.newTemp(PTR);
        entry.append(new IRInstruction.Alloca(pair, pairType));
        entry.append(new IRInstruction.Alloca(copy, pairType));
        IRValue.Constant zero = new IRValue.Constant(pairType, "zeroinitializer");
        IRInstruction initialStore = IRInstruction.store(zero, pair);
        entry.append(initialStore);
        IRValue.Local member = module.newTemp(PTR);
        entry.append(new IRInstruction.Gep(member, pairType, pair,
                List.of(IRValue.Constant.i32(0), IRValue.Constant.i32(0))));
        entry.append(new IRInstruction.Call(module.newTemp(I32), mutate, List.of(member)));

        IRInstruction afterCall = IRInstruction.load(module.newTemp(pairType), pair);
        entry.append(afterCall);
        entry.append(IRInstruction.store(afterCall.result(), copy));
        entry.append(IRInstruction.store(zero, pair));
        IRValue.Local copiedMember = module.newTemp(PTR);
        entry.append(new IRInstruction.Gep(copiedMember, pairType, copy,
                List.of(IRValue.Constant.i32(0), IRValue.Constant.i32(0))));
        IRValue.Local firstElement = module.newTemp(PTR);
        entry.append(new IRInstruction.Gep(firstElement, arrayType, copiedMember,
                List.of(IRValue.Constant.i32(0), IRValue.Constant.i32(0))));
        IRValue.Local result = module.newTemp(I32);
        entry.append(IRInstruction.load(result, firstElement));
        entry.append(IRInstruction.ret(result));

        verify(module);
        new MemoryOptimization().run(module);
        verify(module);
        check(afterCall.parent() == entry, "a call through a struct member invalidates the aggregate load cache");
        check(initialStore.parent() == entry, "a call may observe or modify the earlier aggregate store");
    }

    private static void verify(IRModule module) throws Exception {
        Path path = Files.createTempFile("project6-arithmetic-memory-", ".ll");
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
