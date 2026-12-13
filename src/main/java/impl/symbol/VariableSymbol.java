package impl.symbol;

import impl.type.Type;

/** SPL variable, parameter, or struct field. */
public final class VariableSymbol implements Symbol {
    private final String name;
    private final Type type;
    /** LLVM storage: "@g" for globals, "%tN" for local allocas, "%pN" for params. */
    private String llvmStorage;

    public VariableSymbol(String name, Type type) {
        this.name = name;
        this.type = type;
    }

    public String getLlvmStorage() {
        return llvmStorage;
    }

    public void setLlvmStorage(String llvmStorage) {
        this.llvmStorage = llvmStorage;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Type getType() {
        return type;
    }
}
