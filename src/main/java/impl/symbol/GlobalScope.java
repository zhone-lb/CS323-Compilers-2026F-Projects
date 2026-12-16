package impl.symbol;

import impl.type.StructType;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Global scope: global variables, functions, and struct type definitions. */
public final class GlobalScope extends Scope {
    private final Map<String, StructType> structTypes = new LinkedHashMap<>();

    public GlobalScope() {
        super(null);
    }

    public Collection<StructType> getStructTypes() {
        return Collections.unmodifiableCollection(structTypes.values());
    }

    /** Registers a complete struct type; false on duplicate name. */
    public boolean defineStruct(StructType type) {
        if (structTypes.containsKey(type.getName())) return false;
        structTypes.put(type.getName(), type);
        return true;
    }

    /** Looks up the global struct type table only (not Scope.resolve). */
    public StructType resolveStruct(String name) {
        return structTypes.get(name);
    }
}
