package impl.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A typed instruction with an optional SSA result and ordered value operands.
 */
public class IRInstruction {
    public enum Opcode {
        ALLOCA, LOAD, STORE, GEP,
        ADD, SUB, MUL, SDIV, SREM,
        ICMP, ZEXT, SEXT, CALL, PHI, BR, RET,
        SHL, LSHR, ASHR, AND
    }

    public enum Predicate {
        EQ, NE, SLT, SLE, SGT, SGE
    }

    private final Opcode opcode;
    private final IRValue.Local result;
    private final List<IRValue> operands;
    private IRBasicBlock parent;

    private IRInstruction(Opcode opcode, IRValue.Local result, List<IRValue> operands) {
        this.opcode = opcode;
        this.result = result;
        this.operands = new ArrayList<>(operands);
    }

    public Opcode opcode() {
        return opcode;
    }

    /** Null for instructions such as store, br and ret. */
    public IRValue.Local result() {
        return result;
    }

    public List<IRValue> operands() {
        return Collections.unmodifiableList(operands);
    }

    public IRBasicBlock parent() {
        return parent;
    }

    void setParent(IRBasicBlock parent) {
        this.parent = parent;
    }

    public void setOperand(int index, IRValue value) {
        if (!operands.get(index).type().equals(value.type())) {
            throw new IllegalArgumentException("operand replacement changes its type");
        }
        operands.set(index, value);
    }

    public void replaceOperand(IRValue oldValue, IRValue newValue) {
        for (int i = 0; i < operands.size(); i++) {
            if (operands.get(i).equals(oldValue)) {
                setOperand(i, newValue);
            }
        }
    }

    public boolean isTerminator() {
        return opcode == Opcode.BR || opcode == Opcode.RET;
    }

    /** Calls are conservatively treated as potentially effectful. */
    public boolean hasSideEffects() {
        return isTerminator() || opcode == Opcode.STORE || opcode == Opcode.CALL;
    }

    public boolean mayReadMemory() {
        return opcode == Opcode.LOAD || opcode == Opcode.CALL;
    }

    public boolean mayWriteMemory() {
        return opcode == Opcode.STORE || opcode == Opcode.CALL;
    }

    /** Whether the instruction can be copied into another straight-line region. */
    public boolean canCopy() {
        return !isTerminator() && (getClass() == IRInstruction.class
                || this instanceof Gep || this instanceof Compare || this instanceof Call);
    }

    /** Copy an instruction with fresh result and remapped operands. */
    public IRInstruction copy(IRValue.Local result, List<IRValue> operands) {
        if (!canCopy()) {
            throw new IllegalStateException("cannot copy instruction: " + opcode);
        }
        if (this instanceof Gep gep) {
            return new Gep(result, gep.sourceType(), operands.get(0), operands.subList(1, operands.size()));
        }
        if (this instanceof Compare compare) {
            return new Compare(result, compare.predicate(), operands.get(0), operands.get(1));
        }
        if (this instanceof Call call) {
            return new Call(result, call.callee(), operands);
        }
        return new IRInstruction(opcode, result, operands);
    }

    public static IRInstruction binary(Opcode opcode, IRValue.Local result,
            IRValue left, IRValue right) {
        switch (opcode) {
            case ADD, SUB, MUL, SDIV, SREM, SHL, LSHR, ASHR, AND:
                return new IRInstruction(opcode, result, List.of(left, right));
            default:
                throw new IllegalArgumentException("not a binary opcode: " + opcode);
        }
    }

    public static IRInstruction load(IRValue.Local result, IRValue address) {
        return new IRInstruction(Opcode.LOAD, result, List.of(address));
    }

    public static IRInstruction store(IRValue value, IRValue address) {
        return new IRInstruction(Opcode.STORE, null, List.of(value, address));
    }

    public static IRInstruction zext(IRValue.Local result, IRValue value) {
        return new IRInstruction(Opcode.ZEXT, result, List.of(value));
    }

    public static IRInstruction sext(IRValue.Local result, IRValue value) {
        return new IRInstruction(Opcode.SEXT, result, List.of(value));
    }

    public static IRInstruction ret(IRValue value) {
        return new IRInstruction(Opcode.RET, null, List.of(value));
    }

    public static final class Alloca extends IRInstruction {
        private final IRType allocatedType;

        public Alloca(IRValue.Local result, IRType allocatedType) {
            super(Opcode.ALLOCA, result, List.of());
            this.allocatedType = allocatedType;
        }

        public IRType allocatedType() {
            return allocatedType;
        }
    }

    public static final class Gep extends IRInstruction {
        private final IRType sourceType;

        public Gep(IRValue.Local result, IRType sourceType, IRValue base,
                List<IRValue> indices) {
            super(Opcode.GEP, result, withBase(base, indices));
            this.sourceType = sourceType;
        }

        private static List<IRValue> withBase(IRValue base, List<IRValue> indices) {
            List<IRValue> operands = new ArrayList<>();
            operands.add(base);
            operands.addAll(indices);
            return operands;
        }

        public IRType sourceType() {
            return sourceType;
        }

        public IRValue base() {
            return operands().get(0);
        }

        public List<IRValue> indices() {
            return operands().subList(1, operands().size());
        }
    }

    public static final class Compare extends IRInstruction {
        private final Predicate predicate;

        public Compare(IRValue.Local result, Predicate predicate, IRValue left, IRValue right) {
            super(Opcode.ICMP, result, List.of(left, right));
            this.predicate = predicate;
        }

        public Predicate predicate() {
            return predicate;
        }
    }

    public static final class Call extends IRInstruction {
        private final IRFunction callee;

        public Call(IRValue.Local result, IRFunction callee, List<IRValue> arguments) {
            super(Opcode.CALL, result, arguments);
            this.callee = Objects.requireNonNull(callee);
        }

        public IRFunction callee() {
            return callee;
        }
    }

    /** The nth input value corresponds to the nth incoming block. */
    public static final class Phi extends IRInstruction {
        public record Incoming(IRValue value, IRBasicBlock block) {
        }

        private final List<IRBasicBlock> incomingBlocks = new ArrayList<>();

        public Phi(IRValue.Local result, List<Incoming> incoming) {
            super(Opcode.PHI, result, List.of());
            for (Incoming input : incoming) {
                addIncoming(input.value(), input.block());
            }
        }

        public List<Incoming> incoming() {
            List<Incoming> incoming = new ArrayList<>();
            for (int i = 0; i < incomingBlocks.size(); i++) {
                incoming.add(new Incoming(operands().get(i), incomingBlocks.get(i)));
            }
            return incoming;
        }

        public void addIncoming(IRValue value, IRBasicBlock block) {
            if (!result().type().equals(value.type())) {
                throw new IllegalArgumentException("phi input has a different type");
            }
            Objects.requireNonNull(block);
            super.operands.add(value);
            incomingBlocks.add(block);
        }

        public void setIncomingBlock(int index, IRBasicBlock block) {
            incomingBlocks.set(index, Objects.requireNonNull(block));
        }

        public void removeIncoming(int index) {
            super.operands.remove(index);
            incomingBlocks.remove(index);
        }
    }

    /**
     * Unconditional or conditional branch, with direct references to target blocks.
     */
    public static final class Branch extends IRInstruction {
        private final List<IRBasicBlock> targets;

        public Branch(IRBasicBlock target) {
            super(Opcode.BR, null, List.of());
            targets = new ArrayList<>(List.of(target));
        }

        public Branch(IRValue condition, IRBasicBlock trueTarget, IRBasicBlock falseTarget) {
            super(Opcode.BR, null, List.of(condition));
            targets = new ArrayList<>(List.of(trueTarget, falseTarget));
        }

        public List<IRBasicBlock> targets() {
            return Collections.unmodifiableList(targets);
        }

        public void setTarget(int index, IRBasicBlock target) {
            targets.set(index, Objects.requireNonNull(target));
        }
    }
}
