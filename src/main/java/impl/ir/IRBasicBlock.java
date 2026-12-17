package impl.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Ordered instruction list and its outgoing control-flow edges. */
public final class IRBasicBlock {
    private final String name;
    private final List<IRInstruction> instructions = new ArrayList<>();
    private IRFunction parent;

    public IRBasicBlock(String name) {
        this.name = name;
    }

    public String name() {
        return name;
    }

    public IRFunction parent() {
        return parent;
    }

    void setParent(IRFunction parent) {
        this.parent = parent;
    }

    public List<IRInstruction> instructions() {
        return Collections.unmodifiableList(instructions);
    }

    public IRInstruction terminator() {
        if (instructions.isEmpty()) return null;
        IRInstruction last = instructions.get(instructions.size() - 1);
        return last.isTerminator() ? last : null;
    }

    public List<IRBasicBlock> successors() {
        if (terminator() instanceof IRInstruction.Branch branch) {
            return branch.targets();
        }
        return List.of();
    }

    /** Computed from the current branches, so a CFG edit cannot leave a stale cache. */
    public List<IRBasicBlock> predecessors() {
        return parent == null ? List.of() : parent.predecessorsOf(this);
    }

    public void append(IRInstruction instruction) {
        insert(instructions.size(), instruction);
    }

    public void insert(int index, IRInstruction instruction) {
        if (instruction.parent() != null) {
            throw new IllegalArgumentException("instruction already belongs to a block");
        }
        if (instruction.isTerminator()) {
            if (index != instructions.size() || terminator() != null) {
                throw new IllegalArgumentException("terminator must be the last instruction");
            }
        } else if (index == instructions.size() && terminator() != null) {
            throw new IllegalArgumentException("instruction after terminator");
        }
        instructions.add(index, instruction);
        instruction.setParent(this);
    }

    public void remove(IRInstruction instruction) {
        if (!instructions.remove(instruction)) {
            throw new IllegalArgumentException("instruction is not in this block");
        }
        instruction.setParent(null);
    }
}
