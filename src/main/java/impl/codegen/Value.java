package impl.codegen;

import impl.type.Type;

/** Result of evaluating an SPL expression (Rvalue). */
public final class Value {
    /** SPL type of the value. */
    public final Type type;
    /** LLVM operand: constant like 42, or SSA name like %t3. */
    public final String operand;

    public Value(Type type, String operand) {
        this.type = type;
        this.operand = operand;
    }
}
