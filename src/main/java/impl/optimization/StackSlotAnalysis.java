package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRValue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static impl.ir.IRType.Primitive.I32;

final class StackSlotAnalysis {
    private StackSlotAnalysis() {}

    /** Entry-block int allocas with only direct, same-typed loads and stores. */
    static Set<IRValue> nonEscapingIntSlots(IRFunction function) {
        Set<IRValue> slots = new HashSet<>();
        for (IRInstruction instruction : function.entry().instructions()) {
            if (instruction instanceof IRInstruction.Alloca alloca && alloca.allocatedType() == I32) {
                slots.add(alloca.result());
            }
        }
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : block.instructions()) {
                List<IRValue> operands = instruction.operands();
                for (int i = 0; i < operands.size(); i++) {
                    boolean directAccess = (instruction.opcode() == IRInstruction.Opcode.LOAD
                            && i == 0 && instruction.result().type() == I32)
                            || (instruction.opcode() == IRInstruction.Opcode.STORE
                            && i == 1 && operands.get(0).type() == I32);
                    if (!directAccess) {
                        slots.remove(operands.get(i));
                    }
                }
            }
        }
        return slots;
    }
}
