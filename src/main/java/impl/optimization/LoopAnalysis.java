package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRValue;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static impl.ir.IRType.Primitive.I32;

/** Natural loops in the reachable CFG, using immediate dominators and back edges. */
final class LoopAnalysis {
    private LoopAnalysis() {}

    record Loop(IRBasicBlock header, Set<IRBasicBlock> blocks, IRBasicBlock preheader) {}

    static List<Loop> findLoops(IRFunction function) {
        DominatorTree dominators = new DominatorTree(function);
        Map<IRBasicBlock, Set<IRBasicBlock>> naturalLoops = new LinkedHashMap<>();
        for (IRBasicBlock tail : dominators.reversePostorder()) {
            for (IRBasicBlock header : tail.successors()) {
                if (dominators.dominates(header, tail)) {
                    Set<IRBasicBlock> blocks = naturalLoops.computeIfAbsent(header, ignored -> {
                        Set<IRBasicBlock> loop = new HashSet<>();
                        loop.add(header);
                        return loop;
                    });
                    collectBackedge(tail, blocks, dominators);
                }
            }
        }

        List<Loop> loops = new ArrayList<>();
        for (var entry : naturalLoops.entrySet()) {
            IRBasicBlock header = entry.getKey();
            Set<IRBasicBlock> blocks = entry.getValue();
            List<IRBasicBlock> outside = header.predecessors().stream()
                    .filter(block -> !blocks.contains(block)).toList();
            // Require an existing dedicated preheader. Structured SPL loops
            // normally have one, and it executes even for a zero-trip loop.
            if (outside.size() != 1) continue;
            IRBasicBlock preheader = outside.get(0);
            if (!preheader.successors().equals(List.of(header))) continue;
            boolean additionalEntry = blocks.stream().anyMatch(block -> block != header
                    && block.predecessors().stream().anyMatch(pred -> !blocks.contains(pred)));
            if (additionalEntry) continue;
            loops.add(new Loop(header, Set.copyOf(blocks), preheader));
        }
        loops.sort(Comparator.comparingInt(loop -> loop.blocks().size()));
        return loops;
    }

    private static void collectBackedge(IRBasicBlock tail, Set<IRBasicBlock> blocks,
                                        DominatorTree dominators) {
        if (!blocks.add(tail)) return;
        Deque<IRBasicBlock> worklist = new ArrayDeque<>();
        worklist.add(tail);
        while (!worklist.isEmpty()) {
            for (IRBasicBlock predecessor : dominators.predecessors(worklist.removeFirst())) {
                if (blocks.add(predecessor)) {
                    worklist.addLast(predecessor);
                }
            }
        }
    }

    static Map<IRValue.Local, IRInstruction> definitions(IRFunction function) {
        Map<IRValue.Local, IRInstruction> definitions = new HashMap<>();
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : block.instructions()) {
                if (instruction.result() != null) {
                    definitions.put(instruction.result(), instruction);
                }
            }
        }
        return definitions;
    }

    static Integer literalI32(IRValue value) {
        if (!(value instanceof IRValue.Constant constant) || constant.type() != I32) return null;
        if (constant.literal().equals("zeroinitializer")) return 0;
        try {
            return new BigInteger(constant.literal()).intValue();
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
