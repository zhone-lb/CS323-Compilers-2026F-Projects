package impl.symbol;

import impl.type.Type;

/** Common interface for names in SPL scopes. */
public interface Symbol {
    String getName();

    Type getType();
}
