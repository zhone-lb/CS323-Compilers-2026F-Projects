package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A complete snapshot of the reachable CFG's dominator tree and dominance frontiers. */
public final class DominatorTree {
    private record Frame(IRBasicBlock block, Iterator<IRBasicBlock> successors) {}

    private final IRBasicBlock entry;
    private final List<IRBasicBlock> order;
    private final Map<IRBasicBlock, Integer> rank = new HashMap<>();
    private final Map<IRBasicBlock, List<IRBasicBlock>> predecessors = new HashMap<>();
    private final Map<IRBasicBlock, IRBasicBlock> dominators = new HashMap<>();
    private final Map<IRBasicBlock, List<IRBasicBlock>> children = new HashMap<>();
    private final Map<IRBasicBlock, Set<IRBasicBlock>> frontiers = new HashMap<>();

    /** Rebuild all analysis information from the function's current branches. */
    public DominatorTree(IRFunction function) {
        entry = function.entry();
        order = List.copyOf(reversePostorder(entry));
        for (int i = 0; i < order.size(); i++) {
            IRBasicBlock block = order.get(i);
            rank.put(block, i);
            predecessors.put(block, new ArrayList<>());
            children.put(block, new ArrayList<>());
            frontiers.put(block, new LinkedHashSet<>());
        }
        for (IRBasicBlock block : order) {
            for (IRBasicBlock successor : new LinkedHashSet<>(block.successors())) {
                predecessors.get(successor).add(block);
            }
        }
        computeImmediateDominators();
        for (IRBasicBlock block : order) {
            if (block != entry) {
                children.get(dominators.get(block)).add(block);
            }
        }
        computeFrontiers();
    }

    public List<IRBasicBlock> reversePostorder() {
        return order;
    }

    public boolean isReachable(IRBasicBlock block) {
        return rank.containsKey(block);
    }

    /** Reachable predecessors, with duplicate CFG edges represented once. */
    public List<IRBasicBlock> predecessors(IRBasicBlock block) {
        return Collections.unmodifiableList(predecessors.getOrDefault(block, List.of()));
    }

    /** Null for the entry block and for unreachable blocks. */
    public IRBasicBlock immediateDominator(IRBasicBlock block) {
        return block == entry ? null : dominators.get(block);
    }

    public List<IRBasicBlock> children(IRBasicBlock block) {
        return Collections.unmodifiableList(children.getOrDefault(block, List.of()));
    }

    public Set<IRBasicBlock> frontier(IRBasicBlock block) {
        return Collections.unmodifiableSet(frontiers.getOrDefault(block, Set.of()));
    }

    public boolean dominates(IRBasicBlock dominator, IRBasicBlock block) {
        if (!isReachable(dominator) || !isReachable(block)) return false;
        while (rank.get(block) > rank.get(dominator)) {
            block = dominators.get(block);
        }
        return block == dominator;
    }

    private static List<IRBasicBlock> reversePostorder(IRBasicBlock entry) {
        Set<IRBasicBlock> visited = new HashSet<>();
        Deque<Frame> stack = new ArrayDeque<>();
        List<IRBasicBlock> postorder = new ArrayList<>();
        visited.add(entry);
        stack.push(new Frame(entry, entry.successors().iterator()));
        while (!stack.isEmpty()) {
            Frame frame = stack.peek();
            if (frame.successors().hasNext()) {
                IRBasicBlock next = frame.successors().next();
                if (visited.add(next)) {
                    stack.push(new Frame(next, next.successors().iterator()));
                }
            } else {
                postorder.add(stack.pop().block());
            }
        }
        Collections.reverse(postorder);
        return postorder;
    }

    private void computeImmediateDominators() {
        // Internally the root is its own dominator to simplify intersection.
        dominators.put(entry, entry);
        boolean changed;
        do {
            changed = false;
            for (int i = 1; i < order.size(); i++) {
                IRBasicBlock block = order.get(i);
                IRBasicBlock parent = null;
                for (IRBasicBlock predecessor : predecessors.get(block)) {
                    if (!dominators.containsKey(predecessor)) continue;
                    parent = parent == null ? predecessor : intersect(parent, predecessor);
                }
                if (parent != null && dominators.put(block, parent) != parent) {
                    changed = true;
                }
            }
        } while (changed);
    }

    private IRBasicBlock intersect(IRBasicBlock left, IRBasicBlock right) {
        while (left != right) {
            while (rank.get(left) > rank.get(right)) left = dominators.get(left);
            while (rank.get(right) > rank.get(left)) right = dominators.get(right);
        }
        return left;
    }

    private void computeFrontiers() {
        for (IRBasicBlock block : order) {
            List<IRBasicBlock> incoming = predecessors.get(block);
            if (incoming.size() < 2) continue;
            IRBasicBlock parent = dominators.get(block);
            for (IRBasicBlock predecessor : incoming) {
                for (IRBasicBlock runner = predecessor; runner != parent; runner = dominators.get(runner)) {
                    frontiers.get(runner).add(block);
                }
            }
        }
    }
}
