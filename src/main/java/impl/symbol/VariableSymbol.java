package impl.symbol;

import impl.ir.IRValue;
import impl.type.Type;

/** SPL variable, parameter, or struct field. */
public final class VariableSymbol implements Symbol {
    private final String name;
    private final Type type;
    /** LLVM storage: "@g" for globals, "%tN" for local allocas, "%pN" for params. */
    private IRValue llvmStorage;

    public VariableSymbol(String name, Type type) {
        this.name = name;
        this.type = type;
    }

    public IRValue getLlvmStorage() {
        return llvmStorage;
    }

    public void setLlvmStorage(IRValue llvmStorage) {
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
