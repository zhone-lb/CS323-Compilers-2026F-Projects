package impl.symbol;

import impl.type.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A function is both a named Symbol (in global scope) and a Scope
 * (containing its parameters and top-level locals).
 */
public final class FunctionSymbol extends Scope implements Symbol {
    private final String name;
    private final Type returnType;
    private final List<VariableSymbol> parameters = new ArrayList<>();

    public FunctionSymbol(String name, Type returnType, Scope parent) {
        super(parent);
        this.name = name;
        this.returnType = returnType;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Type getType() {
        return returnType;
    }

    public List<VariableSymbol> getParameters() {
        return Collections.unmodifiableList(parameters);
    }

    /** Adds a parameter to this function scope and to the ordered list. */
    public boolean addParameter(VariableSymbol parameter) {
        if (!define(parameter)) return false;
        parameters.add(parameter);
        return true;
    }
}
