package impl.type;

import impl.symbol.VariableSymbol;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Named SPL struct type. Member order follows declaration order. */
public final class StructType implements Type {
    private final String name;
    private final Map<String, VariableSymbol> members = new LinkedHashMap<>();

    public StructType(String name) {
        this.name = name;
    }

    public String getName() {
        return name;
    }

    /** Returns false on a duplicate member name. */
    public boolean defineMember(VariableSymbol member) {
        if (members.containsKey(member.getName())) return false;
        members.put(member.getName(), member);
        return true;
    }

    /** Looks up a member only within this struct. */
    public VariableSymbol resolveMember(String memberName) {
        return members.get(memberName);
    }

    /** Zero-based field index in declaration order, or -1 if absent. */
    public int indexOfMember(String memberName) {
        int index = 0;
        for (String name : members.keySet()) {
            if (name.equals(memberName)) return index;
            index++;
        }
        return -1;
    }

    public Collection<VariableSymbol> getMembers() {
        return Collections.unmodifiableCollection(members.values());
    }

    @Override
    public String prettyPrint() {
        return "struct " + name;
    }
}
