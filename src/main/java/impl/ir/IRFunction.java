package impl.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Function signature and an ordered list of its CFG blocks. */
public final class IRFunction implements IRModule.Item {
    private final String name;
    private final IRType returnType;
    private final List<IRValue.Local> parameters;
    private final boolean declaration;
    private final List<IRBasicBlock> blocks = new ArrayList<>();

    public IRFunction(String name, IRType returnType, List<IRValue.Local> parameters,
                      boolean declaration) {
        this.name = name;
        this.returnType = returnType;
        this.parameters = List.copyOf(parameters);
        this.declaration = declaration;
    }

    public String name() {
        return name;
    }

    public IRType returnType() {
        return returnType;
    }

    public List<IRValue.Local> parameters() {
        return parameters;
    }

    public boolean isDeclaration() {
        return declaration;
    }

    public List<IRBasicBlock> blocks() {
        return Collections.unmodifiableList(blocks);
    }

    public IRBasicBlock entry() {
        return blocks.get(0);
    }

    public void addBlock(IRBasicBlock block) {
        insertBlock(blocks.size(), block);
    }

    public void insertBlock(int index, IRBasicBlock block) {
        if (declaration || block.parent() != null) {
            throw new IllegalStateException("cannot add basic block to function " + name);
        }
        blocks.add(index, block);
        block.setParent(this);
    }

    public void removeBlock(IRBasicBlock block) {
        if (!blocks.remove(block)) {
            throw new IllegalArgumentException("block is not in this function");
        }
        block.setParent(null);
    }

    List<IRBasicBlock> predecessorsOf(IRBasicBlock target) {
        List<IRBasicBlock> predecessors = new ArrayList<>();
        for (IRBasicBlock block : blocks) {
            if (block.successors().contains(target)) {
                predecessors.add(block);
            }
        }
        return predecessors;
    }

    /** Simple on-demand def-use queries; optimization passes can build an analysis index. */
    public IRInstruction definitionOf(IRValue value) {
        for (IRBasicBlock block : blocks) {
            for (IRInstruction instruction : block.instructions()) {
                if (instruction.result() == value) return instruction;
            }
        }
        return null;
    }

    public List<IRInstruction> usersOf(IRValue value) {
        List<IRInstruction> users = new ArrayList<>();
        for (IRBasicBlock block : blocks) {
            for (IRInstruction instruction : block.instructions()) {
                if (instruction.operands().contains(value)) {
                    users.add(instruction);
                }
            }
        }
        return users;
    }

    public void replaceUses(IRValue oldValue, IRValue newValue) {
        for (IRInstruction user : usersOf(oldValue)) {
            user.replaceOperand(oldValue, newValue);
        }
    }
}
