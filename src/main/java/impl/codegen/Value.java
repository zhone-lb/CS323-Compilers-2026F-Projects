package impl.codegen;

import impl.ir.IRValue;
import impl.type.Type;

/** Result of evaluating an SPL expression (Rvalue). */
public final class Value {
    /** SPL type of the value. */
    public final Type type;
    /** LLVM operand: constant like 42, or SSA name like %t3. */
    public final IRValue operand;

    public Value(Type type, IRValue operand) {
        this.type = type;
        this.operand = operand;
    }
}
