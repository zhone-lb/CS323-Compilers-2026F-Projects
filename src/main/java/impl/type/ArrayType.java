package impl.type;

/**
 * SPL array type. Dimensions are wrapped from innermost to outermost:
 * int a[2][3] => ArrayType(ArrayType(INT, 3), 2), printed as int[2][3].
 */
public final class ArrayType implements Type {
    private final Type elementType;
    private final int length;

    public ArrayType(Type elementType, int length) {
        this.elementType = elementType;
        this.length = length;
    }

    public Type getElementType() {
        return elementType;
    }

    public int getLength() {
        return length;
    }

    @Override
    public String prettyPrint() {
        StringBuilder dimensions = new StringBuilder();
        Type base = this;
        while (base instanceof ArrayType array) {
            dimensions.append("[").append(array.getLength()).append("]");
            base = array.getElementType();
        }
        return base.prettyPrint() + dimensions;
    }
}
