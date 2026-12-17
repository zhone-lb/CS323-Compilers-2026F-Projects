package impl.ir;

/** Types used by the LLVM IR model, including types absent from SPL. */
public sealed interface IRType {
    enum Primitive implements IRType {
        I1, I32, I64, PTR
    }

    record Array(int length, IRType elementType) implements IRType {}

    /** Reference to a named struct definition in the module. */
    record Struct(String name) implements IRType {}
}
