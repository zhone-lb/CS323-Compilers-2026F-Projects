package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRValue;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;

/** CFG simplification and dead-code elimination. */
public final class RedundancyControlFlowPass implements OptimizationPass {
    @Override
    public boolean run(IRModule module) {
        boolean changed = false;
        for (IRFunction function : module.functions()) {
            if (function.isDeclaration()) continue;

            boolean roundChanged;
            do {
                roundChanged = simplifyBranches(function);
                roundChanged |= removeUnreachableBlocks(function);
                roundChanged |= simplifyPhis(function);
                roundChanged |= mergeBlocks(function);
                roundChanged |= eliminateDeadCode(function);
                changed |= roundChanged;
            } while (roundChanged);
        }
        return changed;
    }

    private static boolean simplifyBranches(IRFunction function) {
        boolean changed = false;
        for (IRBasicBlock block : function.blocks()) {
            if (!(block.terminator() instanceof IRInstruction.Branch branch)
                    || branch.targets().size() != 2) {
                continue;
            }

            IRBasicBlock trueTarget = branch.targets().get(0);
            IRBasicBlock falseTarget = branch.targets().get(1);
            Boolean condition = knownCondition(function, branch.operands().get(0));
            if (condition == null && trueTarget != falseTarget) continue;

            boolean takeFalse = Boolean.FALSE.equals(condition);
            IRBasicBlock taken = takeFalse ? falseTarget : trueTarget;
            IRBasicBlock untaken = takeFalse ? trueTarget : falseTarget;
            block.remove(branch);
            block.append(new IRInstruction.Branch(taken));

            // A conditional branch can have two edges to one block. Delete only
            // the discarded edge's incoming entry, including in that case.
            removePhiEdge(untaken, block);
            changed = true;
        }
        return changed;
    }

    /**
     * Recognize literal i1 values and literal i32 comparisons directly used by a
     * branch. The generator uses the latter to translate conditions like if (0).
     */
    private static Boolean knownCondition(IRFunction function, IRValue condition) {
        if (condition instanceof IRValue.Constant constant && constant.type() == I1) {
            return switch (constant.literal()) {
                case "1", "-1", "true" -> true;
                case "0", "false", "zeroinitializer" -> false;
                default -> null;
            };
        }
        if (condition.type() != I1
                || !(function.definitionOf(condition) instanceof IRInstruction.Compare compare)) {
            return null;
        }
        Integer left = literalI32(compare.operands().get(0));
        Integer right = literalI32(compare.operands().get(1));
        if (left == null || right == null) return null;

        int lhs = left;
        int rhs = right;
        return switch (compare.predicate()) {
            case EQ -> lhs == rhs;
            case NE -> lhs != rhs;
            case SLT -> lhs < rhs;
            case SLE -> lhs <= rhs;
            case SGT -> lhs > rhs;
            case SGE -> lhs >= rhs;
            default -> null;
        };
    }

    private static Integer literalI32(IRValue value) {
        if (!(value instanceof IRValue.Constant constant) || constant.type() != I32) {
            return null;
        }
        if (constant.literal().equals("zeroinitializer")) return 0;
        try {
            return new BigInteger(constant.literal()).intValue();
        } catch (NumberFormatException ignored) {
            // Other literal forms such as undef or poison do not determine a branch.
            return null;
        }
    }

    private static void removePhiEdge(IRBasicBlock target, IRBasicBlock predecessor) {
        for (IRInstruction instruction : target.instructions()) {
            if (!(instruction instanceof IRInstruction.Phi phi)) break;
            List<IRInstruction.Phi.Incoming> incoming = phi.incoming();
            for (int i = 0; i < incoming.size(); i++) {
                if (incoming.get(i).block() == predecessor) {
                    phi.removeIncoming(i);
                    break;
                }
            }
        }
    }

    private static boolean removeUnreachableBlocks(IRFunction function) {
        Set<IRBasicBlock> reachable = new HashSet<>();
        Deque<IRBasicBlock> worklist = new ArrayDeque<>();
        IRBasicBlock entry = function.entry();
        reachable.add(entry);
        worklist.add(entry);
        while (!worklist.isEmpty()) {
            for (IRBasicBlock successor : worklist.removeFirst().successors()) {
                if (reachable.add(successor)) {
                    worklist.addLast(successor);
                }
            }
        }
        if (reachable.size() == function.blocks().size()) return false;

        for (IRBasicBlock block : List.copyOf(function.blocks())) {
            if (!reachable.contains(block)) {
                function.removeBlock(block);
                continue;
            }
            for (IRInstruction instruction : block.instructions()) {
                if (!(instruction instanceof IRInstruction.Phi phi)) break;
                List<IRInstruction.Phi.Incoming> incoming = phi.incoming();
                for (int i = incoming.size() - 1; i >= 0; i--) {
                    if (!reachable.contains(incoming.get(i).block())) {
                        phi.removeIncoming(i);
                    }
                }
            }
        }
        return true;
    }

    private static boolean simplifyPhis(IRFunction function) {
        boolean changed = false;
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : List.copyOf(block.instructions())) {
                if (!(instruction instanceof IRInstruction.Phi phi)) break;
                List<IRValue> operands = phi.operands();
                if (operands.isEmpty()) continue;
                IRValue replacement = operands.get(0);
                if (replacement == phi.result()
                        || !operands.stream().allMatch(replacement::equals)) {
                    continue;
                }

                function.replaceUses(phi.result(), replacement);
                block.remove(phi);
                changed = true;
            }
        }
        return changed;
    }

    private static boolean mergeBlocks(IRFunction function) {
        boolean changed = false;
        for (IRBasicBlock block : List.copyOf(function.blocks())) {
            if (block.parent() != function) continue;
            while (block.terminator() instanceof IRInstruction.Branch branch
                    && branch.targets().size() == 1) {
                IRBasicBlock next = branch.targets().get(0);
                if (next == block || next == function.entry() || next.parent() != function) break;
                List<IRBasicBlock> predecessors = next.predecessors();
                if (predecessors.size() != 1 || predecessors.get(0) != block) break;

                // The preceding Phi simplification handles single-predecessor
                // Phis. Keep a block separate if any Phi could not be simplified.
                if (next.instructions().stream().anyMatch(IRInstruction.Phi.class::isInstance)) break;

                for (IRBasicBlock successor : next.successors()) {
                    replacePhiPredecessor(successor, next, block);
                }
                block.remove(branch);
                for (IRInstruction instruction : List.copyOf(next.instructions())) {
                    next.remove(instruction);
                    block.append(instruction);
                }
                function.removeBlock(next);
                changed = true;
            }
        }
        return changed;
    }

    private static void replacePhiPredecessor(IRBasicBlock target, IRBasicBlock oldBlock,
                                              IRBasicBlock newBlock) {
        for (IRInstruction instruction : target.instructions()) {
            if (!(instruction instanceof IRInstruction.Phi phi)) break;
            List<IRInstruction.Phi.Incoming> incoming = phi.incoming();
            for (int i = 0; i < incoming.size(); i++) {
                if (incoming.get(i).block() == oldBlock) {
                    phi.setIncomingBlock(i, newBlock);
                }
            }
        }
    }

    /**
     * Mark the instructions required by observable operations, then remove
     * everything else. Marking from roots also eliminates unused Phi cycles.
     * Memory reads and writes are conservatively retained for the memory pass.
     */
    private static boolean eliminateDeadCode(IRFunction function) {
        Map<IRValue.Local, IRInstruction> definitions = new HashMap<>();
        Set<IRInstruction> live = new HashSet<>();
        Deque<IRInstruction> worklist = new ArrayDeque<>();
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : block.instructions()) {
                if (instruction.result() != null) {
                    definitions.put(instruction.result(), instruction);
                }
                if (instruction.result() == null || instruction.hasSideEffects()
                        || instruction.mayReadMemory() || instruction.mayWriteMemory()) {
                    live.add(instruction);
                    worklist.addLast(instruction);
                }
            }
        }

        while (!worklist.isEmpty()) {
            for (IRValue operand : worklist.removeFirst().operands()) {
                IRInstruction definition = definitions.get(operand);
                if (definition != null && live.add(definition)) {
                    worklist.addLast(definition);
                }
            }
        }

        boolean changed = false;
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : List.copyOf(block.instructions())) {
                if (!live.contains(instruction)) {
                    block.remove(instruction);
                    changed = true;
                }
            }
        }
        return changed;
    }
}
