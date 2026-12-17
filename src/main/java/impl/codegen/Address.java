package impl.codegen;

import impl.ir.IRValue;
import impl.type.Type;

/** Storage location of an SPL lvalue (Address). */
public final class Address {
    /** SPL type of the object stored at this address. */
    public final Type type;
    /** LLVM pointer operand: @global, %alloca, or a GEP result. */
    public final IRValue pointer;

    public Address(Type type, IRValue pointer) {
        this.type = type;
        this.pointer = pointer;
    }
}
