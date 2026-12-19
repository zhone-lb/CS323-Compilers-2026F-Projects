package impl.ir;

import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/**
 * A typed operand. Local SSA values have object identity within their function.
 */
public sealed interface IRValue {
    IRType type();

    /** A function parameter or an instruction result. */
    final class Local implements IRValue {
        private final IRType type;
        private final String name;

        public Local(IRType type, String name) {
            this.type = type;
            this.name = name;
        }

        @Override
        public IRType type() {
            return type;
        }

        public String name() {
            return name;
        }
    }

    /** Literal integer or aggregate initializer. Preserve literal spelling. */
    record Constant(IRType type, String literal) implements IRValue {
        public static Constant i32(String literal) {
            return new Constant(I32, literal);
        }

        public static Constant i32(int value) {
            return i32(Integer.toString(value));
        }

        public static Constant i1(String literal) {
            return new Constant(I1, literal);
        }

        public static Constant i1(int value) {
            return new Constant(I1, value == 0 ? "false" : "true");
        }

        public static Constant i1(boolean bool) {
            return new Constant(I1, bool ? "false" : "true");
        }
    }

    /** Address of a module-level global variable. */
    record Global(String name) implements IRValue {
        @Override
        public IRType type() {
            return PTR;
        }
    }
}
