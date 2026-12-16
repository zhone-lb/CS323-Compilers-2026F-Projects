package impl.codegen;

import impl.type.Type;

/** Storage location of an SPL lvalue (Address). */
public final class Address {
    /** SPL type of the object stored at this address. */
    public final Type type;
    /** LLVM pointer operand: @global, %alloca, or a GEP result. */
    public final String pointer;

    public Address(Type type, String pointer) {
        this.type = type;
        this.pointer = pointer;
    }
}
