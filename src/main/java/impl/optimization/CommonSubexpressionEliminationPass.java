package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRType;
import impl.ir.IRValue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Local common-subexpression elimination over typed SSA operands. */
public final class CommonSubexpressionEliminationPass implements OptimizationPass {
    @Override
    public boolean run(IRModule module) {
        boolean changed = false;
        for (IRFunction function : module.functions()) {
            if (!function.isDeclaration()) {
                changed |= eliminateCommonExpressions(function);
            }
        }
        return changed;
    }

    private record ExpressionKey(IRInstruction.Opcode opcode, IRType resultType,
                                 Object detail, List<IRValue> operands) {
        private static ExpressionKey of(IRInstruction instruction, Map<IRValue, Integer> operandOrder) {
            List<IRValue> operands = instruction.operands();
            Object detail = null;
            switch (instruction.opcode()) {
                case ADD, MUL, AND -> operands = orderedPair(operands, operandOrder);
                case SUB, SDIV, SREM, SHL, LSHR, ASHR, ZEXT, SEXT -> { }
                case GEP -> detail = ((IRInstruction.Gep) instruction).sourceType();
                case ICMP -> {
                    IRInstruction.Predicate predicate = ((IRInstruction.Compare) instruction).predicate();
                    // Canonical relational comparisons: a > b == b < a,
                    // and a >= b == b <= a. Equality is commutative.
                    switch (predicate) {
                        case SGT -> {
                            predicate = IRInstruction.Predicate.SLT;
                            operands = reversedPair(operands);
                        }
                        case SGE -> {
                            predicate = IRInstruction.Predicate.SLE;
                            operands = reversedPair(operands);
                        }
                        case EQ, NE -> operands = orderedPair(operands, operandOrder);
                        default -> { }
                    }
                    detail = predicate;
                }
                default -> {
                    return null;
                }
            }
            return new ExpressionKey(instruction.opcode(), instruction.result().type(),
                    detail, List.copyOf(operands));
        }

        /** Use stable, block-local value numbers to canonicalize unordered operands. */
        private static List<IRValue> orderedPair(List<IRValue> operands, Map<IRValue, Integer> order) {
            int left = order.computeIfAbsent(operands.get(0), value -> order.size());
            int right = order.computeIfAbsent(operands.get(1), value -> order.size());
            return left <= right ? operands : reversedPair(operands);
        }

        private static List<IRValue> reversedPair(List<IRValue> operands) {
            return List.of(operands.get(1), operands.get(0));
        }
    }

    /** An earlier definition in the same block dominates the redundant instruction. */
    private static boolean eliminateCommonExpressions(IRFunction function) {
        Map<IRValue.Local, IRValue.Local> replacements = new HashMap<>();
        for (IRBasicBlock block : function.blocks()) {
            Map<ExpressionKey, IRValue.Local> available = new HashMap<>();
            Map<IRValue, Integer> operandOrder = new HashMap<>();
            for (IRInstruction instruction : List.copyOf(block.instructions())) {
                // Match subsequent expressions using their representative operands.
                replaceOperands(instruction, replacements);
                ExpressionKey key = ExpressionKey.of(instruction, operandOrder);
                if (key == null) continue;

                IRValue.Local representative = available.putIfAbsent(key, instruction.result());
                if (representative != null) {
                    replacements.put(instruction.result(), representative);
                    block.remove(instruction);
                }
            }
        }
        if (replacements.isEmpty()) return false;

        // A use in another block (especially a loop Phi) may precede its
        // definition in layout order. Update all remaining uses in one sweep.
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : block.instructions()) {
                replaceOperands(instruction, replacements);
            }
        }
        return true;
    }

    private static void replaceOperands(IRInstruction instruction,
                                        Map<IRValue.Local, IRValue.Local> replacements) {
        List<IRValue> operands = instruction.operands();
        for (int i = 0; i < operands.size(); i++) {
            IRValue.Local replacement = replacements.get(operands.get(i));
            if (replacement != null) {
                instruction.setOperand(i, replacement);
            }
        }
    }
}
