package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRValue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static impl.ir.IRInstruction.Opcode.LOAD;
import static impl.ir.IRInstruction.Opcode.STORE;
import static impl.ir.IRType.Primitive.I32;

/** Promote non-escaping int stack slots to pruned SSA using dominance frontiers. */
public final class Mem2RegPass implements OptimizationPass {
    private static final IRValue.Constant UNDEFINED = new IRValue.Constant(I32, "undef");

    private static final class Slot {
        final IRInstruction.Alloca alloca;
        final Set<IRBasicBlock> definitions = new LinkedHashSet<>();
        final Set<IRBasicBlock> upwardUses = new LinkedHashSet<>();
        final Deque<IRValue> values = new ArrayDeque<>();

        Slot(IRInstruction.Alloca alloca) {
            this.alloca = alloca;
            values.push(UNDEFINED);
        }
    }

    /** A null push log denotes entry; a populated log restores state on exit. */
    private record RenameFrame(IRBasicBlock block, List<Slot> pushed) {}

    @Override
    public boolean run(IRModule module) {
        boolean changed = false;
        for (IRFunction function : module.functions()) {
            if (!function.isDeclaration()) {
                changed |= promote(module, function);
            }
        }
        return changed;
    }

    private static boolean promote(IRModule module, IRFunction function) {
        Set<IRValue> eligible = StackSlotAnalysis.nonEscapingIntSlots(function);
        if (eligible.isEmpty()) return false;

        Map<IRValue, Slot> slots = new LinkedHashMap<>();
        for (IRInstruction instruction : function.entry().instructions()) {
            if (eligible.contains(instruction.result()) && instruction instanceof IRInstruction.Alloca alloca) {
                slots.put(alloca.result(), new Slot(alloca));
            }
        }

        DominatorTree tree = new DominatorTree(function);
        collectDefinitionsAndUses(tree, slots);
        Map<IRBasicBlock, Map<Slot, IRInstruction.Phi>> phis = new HashMap<>();
        for (Slot slot : slots.values()) {
            insertPhis(module, tree, slot, phis);
        }

        Map<IRValue.Local, IRValue> replacements = new HashMap<>();
        rename(function, tree, slots, phis, replacements);
        handleUnreachable(function, tree, slots, phis, replacements);

        // Include existing Phis and uses in blocks appearing earlier in layout
        // than the removed definition (for example, loop backedge operands).
        for (IRBasicBlock block : function.blocks()) {
            for (IRInstruction instruction : block.instructions()) {
                List<IRValue> operands = instruction.operands();
                for (int i = 0; i < operands.size(); i++) {
                    IRValue oldValue = operands.get(i);
                    IRValue newValue = resolve(oldValue, replacements);
                    if (oldValue != newValue) {
                        instruction.setOperand(i, newValue);
                    }
                }
            }
        }
        for (Slot slot : slots.values()) {
            function.entry().remove(slot.alloca);
        }
        return true;
    }

    private static void collectDefinitionsAndUses(DominatorTree tree, Map<IRValue, Slot> slots) {
        for (IRBasicBlock block : tree.reversePostorder()) {
            for (IRInstruction instruction : block.instructions()) {
                Slot slot = accessedSlot(instruction, slots);
                if (slot == null) continue;
                if (instruction.opcode() == STORE) {
                    slot.definitions.add(block);
                } else if (!slot.definitions.contains(block)) {
                    // A pre-store load makes the incoming value live.
                    slot.upwardUses.add(block);
                }
            }
        }
    }

    private static Slot accessedSlot(IRInstruction instruction, Map<IRValue, Slot> slots) {
        return switch (instruction.opcode()) {
            case LOAD -> slots.get(instruction.operands().get(0));
            case STORE -> slots.get(instruction.operands().get(1));
            default -> null;
        };
    }

    /** Propagate upward-exposed loads backwards until a local store kills liveness. */
    private static Set<IRBasicBlock> liveIn(DominatorTree tree, Slot slot) {
        Set<IRBasicBlock> live = new HashSet<>(slot.upwardUses);
        Deque<IRBasicBlock> worklist = new ArrayDeque<>(slot.upwardUses);
        while (!worklist.isEmpty()) {
            for (IRBasicBlock predecessor : tree.predecessors(worklist.removeFirst())) {
                if (!slot.definitions.contains(predecessor) && live.add(predecessor)) {
                    worklist.addLast(predecessor);
                }
            }
        }
        return live;
    }

    /** Iterated dominance frontier, restricted to blocks where the incoming value is live. */
    private static void insertPhis(IRModule module, DominatorTree tree, Slot slot,
                                   Map<IRBasicBlock, Map<Slot, IRInstruction.Phi>> phis) {
        Set<IRBasicBlock> live = liveIn(tree, slot);
        Set<IRBasicBlock> queued = new HashSet<>(slot.definitions);
        Deque<IRBasicBlock> worklist = new ArrayDeque<>(slot.definitions);
        while (!worklist.isEmpty()) {
            for (IRBasicBlock block : tree.frontier(worklist.removeFirst())) {
                if (!live.contains(block)) continue;
                Map<Slot, IRInstruction.Phi> blockPhis = phis.computeIfAbsent(block,
                        ignored -> new LinkedHashMap<>());
                if (blockPhis.containsKey(slot)) continue;
                IRInstruction.Phi phi = new IRInstruction.Phi(module.newTemp(I32), List.of());
                int position = 0;
                while (position < block.instructions().size()
                        && block.instructions().get(position) instanceof IRInstruction.Phi) {
                    position++;
                }
                block.insert(position, phi);
                blockPhis.put(slot, phi);
                if (queued.add(block)) {
                    worklist.addLast(block);
                }
            }
        }
    }

    private static void rename(IRFunction function, DominatorTree tree, Map<IRValue, Slot> slots,
                               Map<IRBasicBlock, Map<Slot, IRInstruction.Phi>> phis,
                               Map<IRValue.Local, IRValue> replacements) {
        Deque<RenameFrame> worklist = new ArrayDeque<>();
        worklist.push(new RenameFrame(function.entry(), null));
        while (!worklist.isEmpty()) {
            RenameFrame frame = worklist.pop();
            if (frame.pushed() != null) {
                for (Slot slot : frame.pushed()) slot.values.pop();
                continue;
            }

            IRBasicBlock block = frame.block();
            List<Slot> pushed = renameBlock(block, slots, phis, replacements);
            worklist.push(new RenameFrame(block, pushed));
            List<IRBasicBlock> children = tree.children(block);
            for (int i = children.size() - 1; i >= 0; i--) {
                worklist.push(new RenameFrame(children.get(i), null));
            }
        }
    }

    private static List<Slot> renameBlock(IRBasicBlock block, Map<IRValue, Slot> slots,
                                          Map<IRBasicBlock, Map<Slot, IRInstruction.Phi>> phis,
                                          Map<IRValue.Local, IRValue> replacements) {
        List<Slot> pushed = new ArrayList<>();
        for (var entry : phis.getOrDefault(block, Map.of()).entrySet()) {
            push(entry.getKey(), entry.getValue().result(), pushed);
        }
        for (IRInstruction instruction : List.copyOf(block.instructions())) {
            Slot slot = accessedSlot(instruction, slots);
            if (slot == null) continue;
            if (instruction.opcode() == STORE) {
                push(slot, resolve(instruction.operands().get(0), replacements), pushed);
            } else {
                replacements.put(instruction.result(), resolve(slot.values.peek(), replacements));
            }
            block.remove(instruction);
        }
        // Iterate actual outgoing edges, including two branches to the same
        // target. LLVM requires one incoming value for every predecessor edge.
        for (IRBasicBlock successor : block.successors()) {
            for (var entry : phis.getOrDefault(successor, Map.of()).entrySet()) {
                entry.getValue().addIncoming(entry.getKey().values.peek(), block);
            }
        }
        return pushed;
    }

    private static void push(Slot slot, IRValue value, List<Slot> pushed) {
        slot.values.push(value);
        pushed.add(slot);
    }

    private static IRValue resolve(IRValue value, Map<IRValue.Local, IRValue> replacements) {
        IRValue replacement;
        while ((replacement = replacements.get(value)) != null) {
            value = replacement;
        }
        return value;
    }

    /** Unreachable memory accesses cannot affect execution but must not reference a removed slot. */
    private static void handleUnreachable(IRFunction function, DominatorTree tree,
                                           Map<IRValue, Slot> slots,
                                           Map<IRBasicBlock, Map<Slot, IRInstruction.Phi>> phis,
                                           Map<IRValue.Local, IRValue> replacements) {
        for (IRBasicBlock block : function.blocks()) {
            if (tree.isReachable(block)) continue;
            for (IRInstruction instruction : List.copyOf(block.instructions())) {
                if (accessedSlot(instruction, slots) == null) continue;
                if (instruction.opcode() == LOAD) {
                    replacements.put(instruction.result(), UNDEFINED);
                }
                block.remove(instruction);
            }
            for (IRBasicBlock successor : block.successors()) {
                for (IRInstruction.Phi phi : phis.getOrDefault(successor, Map.of()).values()) {
                    phi.addIncoming(UNDEFINED, block);
                }
            }
        }
    }
}
