package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRValue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Hoists safely speculatable loop-invariant instructions to a dedicated preheader. */
public final class LoopInvariantCodeMotionPass implements OptimizationPass {
    @Override
    public boolean run(IRModule module) {
        boolean changed = false;
        for (IRFunction function : module.functions()) {
            if (function.isDeclaration()) continue;
            Map<IRValue.Local, IRInstruction> definitions = LoopAnalysis.definitions(function);
            Set<IRValue> localSlots = StackSlotAnalysis.nonEscapingIntSlots(function);
            for (LoopAnalysis.Loop loop : LoopAnalysis.findLoops(function)) {
                changed |= hoist(function, loop, definitions, localSlots);
            }
        }
        return changed;
    }

    private static boolean hoist(IRFunction function, LoopAnalysis.Loop loop,
                                 Map<IRValue.Local, IRInstruction> definitions,
                                 Set<IRValue> localSlots) {
        Set<IRValue> writtenSlots = new HashSet<>();
        for (IRBasicBlock block : loop.blocks()) {
            for (IRInstruction instruction : block.instructions()) {
                if (instruction.opcode() == IRInstruction.Opcode.STORE) {
                    writtenSlots.add(instruction.operands().get(1));
                }
            }
        }

        boolean changed = false;
        boolean roundChanged;
        do {
            roundChanged = false;
            for (IRBasicBlock block : function.blocks()) {
                if (!loop.blocks().contains(block)) continue;
                for (IRInstruction instruction : List.copyOf(block.instructions())) {
                    if (!canSpeculate(instruction, localSlots, writtenSlots)) continue;
                    if (!instruction.operands().stream().allMatch(value -> invariant(value, loop, definitions))) {
                        continue;
                    }

                    block.remove(instruction);
                    IRBasicBlock preheader = loop.preheader();
                    preheader.insert(preheader.instructions().size() - 1, instruction);
                    roundChanged = true;
                }
            }
            changed |= roundChanged;
        } while (roundChanged);
        return changed;
    }

    private static boolean invariant(IRValue operand, LoopAnalysis.Loop loop,
                                     Map<IRValue.Local, IRInstruction> definitions) {
        IRInstruction definition = definitions.get(operand);
        return definition == null || !loop.blocks().contains(definition.parent());
    }

    private static boolean canSpeculate(IRInstruction instruction, Set<IRValue> localSlots,
                                        Set<IRValue> writtenSlots) {
        return switch (instruction.opcode()) {
            case ADD, SUB, MUL, SHL, LSHR, ASHR, AND, ICMP, ZEXT, SEXT, GEP -> true;
            case SDIV, SREM -> {
                // Signed division by zero or MIN_VALUE / -1 must not be
                // introduced when the original loop would execute zero times.
                Integer divisor = LoopAnalysis.literalI32(instruction.operands().get(1));
                yield divisor != null && divisor != 0 && divisor != -1;
            }
            case LOAD -> {
                IRValue address = instruction.operands().get(0);
                yield localSlots.contains(address) && !writtenSlots.contains(address);
            }
            default -> false;
        };
    }
}
