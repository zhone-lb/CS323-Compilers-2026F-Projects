package impl.symbol;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Lexical scope supporting shadowing through a parent chain. */
public class Scope {
    protected final Map<String, Symbol> symbols = new LinkedHashMap<>();
    private final Scope parent;

    public Scope(Scope parent) {
        this.parent = parent;
    }

    public Scope getParent() {
        return parent;
    }

    public Collection<Symbol> getLocalSymbols() {
        return Collections.unmodifiableCollection(symbols.values());
    }

    /** Defines a symbol in this scope only; false on duplicate. */
    public boolean define(Symbol symbol) {
        if (symbols.containsKey(symbol.getName())) return false;
        symbols.put(symbol.getName(), symbol);
        return true;
    }

    public Symbol resolveLocal(String name) {
        return symbols.get(name);
    }

    /** Resolves in this scope, then recursively in parents. */
    public Symbol resolve(String name) {
        Scope current = this;
        while (current != null) {
            Symbol symbol = current.resolveLocal(name);
            if (symbol != null) return symbol;
            current = current.getParent();
        }
        return null;
    }
}
