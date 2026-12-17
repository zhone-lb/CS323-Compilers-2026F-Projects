package impl.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Top-level definitions in source order, including external declarations. */
public final class IRModule {
    public interface Item {}

    public record StructDefinition(IRType.Struct type, List<IRType> fields) implements Item {
        public StructDefinition {
            fields = List.copyOf(fields);
        }
    }

    public record GlobalVariable(IRValue.Global address, IRValue.Constant initializer)
            implements Item {}

    private final List<Item> items = new ArrayList<>();
    private int tempId;
    private int labelId;

    /** Fresh SSA names for code generation and later passes. */
    public IRValue.Local newTemp(IRType type) {
        return new IRValue.Local(type, "t" + tempId++);
    }

    /** Create a forward-referenceable block; its owner adds it in layout order. */
    public IRBasicBlock newBlock(String prefix) {
        return new IRBasicBlock(prefix + "." + labelId++);
    }

    public List<Item> items() {
        return Collections.unmodifiableList(items);
    }

    public void add(Item item) {
        items.add(item);
    }

    public List<IRFunction> functions() {
        return items.stream().filter(IRFunction.class::isInstance)
                .map(IRFunction.class::cast).toList();
    }

    public IRFunction function(String name) {
        for (Item item : items) {
            if (item instanceof IRFunction function && function.name().equals(name)) {
                return function;
            }
        }
        throw new IllegalArgumentException("unknown IR function: " + name);
    }
}
