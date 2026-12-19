package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRValue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static impl.ir.IRInstruction.Opcode.ADD;
import static impl.ir.IRInstruction.Opcode.SUB;
import static impl.ir.IRInstruction.Opcode.ZEXT;
import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.I64;

/**
 * Partial unrolling of straight-line, unit-stride SSA counted loops. A widened
 * guard selects a group of iterations; the original loop handles the remainder.
 */
public final class LoopUnrollingPass implements OptimizationPass {
    private static final int UNROLL_FACTOR = 4;
    private static final int MAX_BODY_INSTRUCTIONS = 40;

    private record CountedLoop(LoopAnalysis.Loop loop, IRBasicBlock body,
                               IRInstruction.Phi indexPhi, IRValue bound,
                               IRInstruction.Predicate predicate, int step,
                               List<IRInstruction.Phi> phis) {}

    @Override
    public boolean run(IRModule module) {
        boolean changed = false;
        for (IRFunction function : module.functions()) {
            if (function.isDeclaration()) continue;
            Map<IRValue.Local, IRInstruction> definitions = LoopAnalysis.definitions(function);
            for (LoopAnalysis.Loop loop : LoopAnalysis.findLoops(function)) {
                CountedLoop counted = match(loop, definitions);
                if (counted == null) continue;
                int factor = unrollFactor(counted);
                if (factor < 2) continue;
                unroll(module, function, counted, factor);
                changed = true;
            }
        }
        return changed;
    }

    private static CountedLoop match(LoopAnalysis.Loop loop,
                                     Map<IRValue.Local, IRInstruction> definitions) {
        IRBasicBlock header = loop.header();
        if (loop.blocks().size() != 2 || !loop.preheader().successors().equals(List.of(header))
                || !(header.terminator() instanceof IRInstruction.Branch branch)
                || branch.targets().size() != 2) {
            return null;
        }
        IRBasicBlock body = branch.targets().get(0);
        if (body == header || !loop.blocks().contains(body) || loop.blocks().contains(branch.targets().get(1))
                || !body.successors().equals(List.of(header)) || !body.predecessors().equals(List.of(header))
                || body.instructions().size() - 1 > MAX_BODY_INSTRUCTIONS) {
            return null;
        }

        List<IRInstruction.Phi> phis = new ArrayList<>();
        for (IRInstruction instruction : header.instructions()) {
            if (!(instruction instanceof IRInstruction.Phi phi)) break;
            if (phi.incoming().size() != 2 || incomingValue(phi, loop.preheader()) == null
                    || incomingValue(phi, body) == null) {
                return null;
            }
            phis.add(phi);
        }
        for (IRInstruction instruction : body.instructions()) {
            if (!instruction.isTerminator() && !instruction.canCopy()) return null;
        }

        IRInstruction.Compare comparison = conditionComparison(branch.operands().get(0), header, definitions);
        if (comparison == null) return null;
        // Accept both i < bound and bound > i (and their descending/inclusive forms).
        IRValue left = comparison.operands().get(0);
        IRValue right = comparison.operands().get(1);
        CountedLoop counted = matchIndex(loop, body, phis, left, right, comparison.predicate(),
                definitions);
        return counted != null ? counted : matchIndex(loop, body, phis, right, left,
                reversed(comparison.predicate()), definitions);
    }

    /** Also recognize the generator's icmp -> zext -> icmp ne 0 condition wrapper. */
    private static IRInstruction.Compare conditionComparison(IRValue condition, IRBasicBlock header,
                                                               Map<IRValue.Local, IRInstruction> definitions) {
        if (!(definitions.get(condition) instanceof IRInstruction.Compare compare)
                || compare.parent() != header) return null;
        if (compare.predicate() == IRInstruction.Predicate.NE
                && Integer.valueOf(0).equals(LoopAnalysis.literalI32(compare.operands().get(1)))) {
            IRInstruction conversion = definitions.get(compare.operands().get(0));
            if (conversion != null && conversion.opcode() == ZEXT && conversion.parent() == header
                    && definitions.get(conversion.operands().get(0)) instanceof IRInstruction.Compare inner
                    && inner.parent() == header) {
                return inner;
            }
        }
        return compare;
    }

    private static IRInstruction.Predicate reversed(IRInstruction.Predicate predicate) {
        return switch (predicate) {
            case SLT -> IRInstruction.Predicate.SGT;
            case SLE -> IRInstruction.Predicate.SGE;
            case SGT -> IRInstruction.Predicate.SLT;
            case SGE -> IRInstruction.Predicate.SLE;
            default -> predicate;
        };
    }

    private static CountedLoop matchIndex(LoopAnalysis.Loop loop, IRBasicBlock body,
                                          List<IRInstruction.Phi> phis, IRValue index, IRValue bound,
                                          IRInstruction.Predicate predicate,
                                          Map<IRValue.Local, IRInstruction> definitions) {
        if (index.type() != I32 || bound.type() != I32) return null;
        int step = switch (predicate) {
            case SLT, SLE -> 1;
            case SGT, SGE -> -1;
            default -> 0;
        };
        if (step == 0) return null;
        IRInstruction boundDefinition = definitions.get(bound);
        if (boundDefinition != null && loop.blocks().contains(boundDefinition.parent())) return null;
        if (bound instanceof IRValue.Constant && LoopAnalysis.literalI32(bound) == null) return null;

        if (!(definitions.get(index) instanceof IRInstruction.Phi indexPhi)
                || indexPhi.parent() != loop.header()) {
            return null;
        }
        if (!isUnitUpdate(incomingValue(indexPhi, body), index, step, body, definitions)) return null;

        // The unrolled path skips the original per-iteration condition. Permit
        // only its Phis and pure comparisons/conversions.
        for (IRInstruction instruction : loop.header().instructions()) {
            if (instruction instanceof IRInstruction.Phi || instruction.isTerminator()) continue;
            if (instruction.opcode() != IRInstruction.Opcode.ICMP && instruction.opcode() != ZEXT) {
                return null;
            }
        }
        // Every value entering a cloned body must be available from outside the
        // loop, a carried Phi, or an earlier body instruction.
        for (IRInstruction instruction : body.instructions()) {
            for (IRValue operand : instruction.operands()) {
                if (!availableInClone(operand, loop.header(), definitions)) return null;
            }
        }
        for (IRInstruction.Phi phi : phis) {
            if (!availableInClone(incomingValue(phi, body), loop.header(), definitions)) return null;
        }

        return new CountedLoop(loop, body, indexPhi, bound, predicate, step, List.copyOf(phis));
    }

    private static boolean availableInClone(IRValue value, IRBasicBlock header,
                                            Map<IRValue.Local, IRInstruction> definitions) {
        IRInstruction definition = definitions.get(value);
        return definition == null || definition.parent() != header
                || definition instanceof IRInstruction.Phi;
    }

    private static boolean isUnitUpdate(IRValue update, IRValue index, int step,
                                        IRBasicBlock body, Map<IRValue.Local, IRInstruction> definitions) {
        IRInstruction instruction = definitions.get(update);
        if (instruction == null || instruction.parent() != body) return false;
        if (instruction.opcode() != ADD && instruction.opcode() != SUB) return false;
        IRValue left = instruction.operands().get(0);
        IRValue right = instruction.operands().get(1);
        if (instruction.opcode() == SUB) {
            return left == index
                    && isStepConstant(right, -step, definitions);
        }
        return (left == index && isStepConstant(right, step, definitions))
                || (right == index && isStepConstant(left, step, definitions));
    }

    private static boolean isStepConstant(IRValue value, int step,
                                          Map<IRValue.Local, IRInstruction> definitions) {
        if (Integer.valueOf(step).equals(LoopAnalysis.literalI32(value))) return true;
        // SPL's negative literal -1 is initially emitted as sub i32 0, 1.
        IRInstruction definition = definitions.get(value);
        return definition != null && definition.opcode() == SUB
                && Integer.valueOf(0).equals(LoopAnalysis.literalI32(definition.operands().get(0)))
                && Integer.valueOf(-step).equals(LoopAnalysis.literalI32(definition.operands().get(1)));
    }

    private static IRValue incomingValue(IRInstruction.Phi phi, IRBasicBlock predecessor) {
        for (IRInstruction.Phi.Incoming incoming : phi.incoming()) {
            if (incoming.block() == predecessor) return incoming.value();
        }
        return null;
    }

    private static int unrollFactor(CountedLoop counted) {
        Integer bound = LoopAnalysis.literalI32(counted.bound());
        if (bound == null) return UNROLL_FACTOR;
        Integer initial = LoopAnalysis.literalI32(
                incomingValue(counted.indexPhi(), counted.loop().preheader()));
        if (initial == null) return UNROLL_FACTOR;
        long distance = counted.step() > 0 ? (long) bound - initial : (long) initial - bound;
        boolean inclusive = counted.predicate() == IRInstruction.Predicate.SLE
                || counted.predicate() == IRInstruction.Predicate.SGE;
        return (int) Math.max(0, Math.min(UNROLL_FACTOR, distance + (inclusive ? 1 : 0)));
    }

    private static void unroll(IRModule module, IRFunction function, CountedLoop counted, int factor) {
        IRBasicBlock header = counted.loop().header();
        IRBasicBlock preheader = counted.loop().preheader();
        IRBasicBlock group = module.newBlock("unroll.cond");
        IRBasicBlock expanded = module.newBlock("unroll.body");
        int position = function.blocks().indexOf(header);
        function.insertBlock(position, group);
        function.insertBlock(position + 1, expanded);

        Map<IRValue, IRValue> carried = new HashMap<>();
        Map<IRInstruction.Phi, IRInstruction.Phi> groupPhis = new HashMap<>();
        for (IRInstruction.Phi original : counted.phis()) {
            IRValue.Local result = module.newTemp(original.result().type());
            IRInstruction.Phi phi = new IRInstruction.Phi(result, List.of(
                    new IRInstruction.Phi.Incoming(incomingValue(original, preheader), preheader)));
            group.append(phi);
            groupPhis.put(original, phi);
            carried.put(original.result(), result);
        }
        // Widen before adding the offset so signed i32 boundary cases cannot
        // incorrectly enter the fast path.
        IRValue boundWide;
        Integer literalBound = LoopAnalysis.literalI32(counted.bound());
        if (literalBound != null) {
            boundWide = new IRValue.Constant(I64, literalBound.toString());
        } else {
            IRValue.Local wide = module.newTemp(I64);
            preheader.insert(preheader.instructions().size() - 1, IRInstruction.sext(wide, counted.bound()));
            boundWide = wide;
        }
        IRValue.Local wideIndex = module.newTemp(I64);
        group.append(IRInstruction.sext(wideIndex, carried.get(counted.indexPhi().result())));
        IRValue.Local lastIndex = module.newTemp(I64);
        group.append(IRInstruction.binary(ADD, lastIndex, wideIndex,
                new IRValue.Constant(I64, Integer.toString(counted.step() * (factor - 1)))));
        IRValue.Local enough = module.newTemp(I1);
        group.append(new IRInstruction.Compare(enough, counted.predicate(), lastIndex, boundWide));
        group.append(new IRInstruction.Branch(enough, expanded, header));

        for (int i = 0; i < factor; i++) {
            Map<IRValue, IRValue> values = new HashMap<>(carried);
            for (IRInstruction instruction : counted.body().instructions()) {
                if (instruction.isTerminator()) break;
                IRInstruction clone = cloneInstruction(module, instruction, values);
                expanded.append(clone);
                if (instruction.result() != null) {
                    values.put(instruction.result(), clone.result());
                }
            }

            // Phi updates are simultaneous; use the mappings from the just
            // completed copy before preparing the next iteration.
            Map<IRValue, IRValue> next = new HashMap<>();
            for (IRInstruction.Phi phi : counted.phis()) {
                next.put(phi.result(), remap(values, incomingValue(phi, counted.body())));
            }
            carried = next;
        }
        expanded.append(new IRInstruction.Branch(group));

        for (IRInstruction.Phi original : counted.phis()) {
            IRInstruction.Phi phi = groupPhis.get(original);
            phi.addIncoming(carried.get(original.result()), expanded);
            List<IRInstruction.Phi.Incoming> incoming = original.incoming();
            for (int i = 0; i < incoming.size(); i++) {
                if (incoming.get(i).block() == preheader) {
                    original.setIncomingBlock(i, group);
                    original.setOperand(i, phi.result());
                    break;
                }
            }
        }
        ((IRInstruction.Branch) preheader.terminator()).setTarget(0, group);
    }

    private static IRValue remap(Map<IRValue, IRValue> values, IRValue value) {
        return values.getOrDefault(value, value);
    }

    private static IRInstruction cloneInstruction(IRModule module, IRInstruction instruction,
                                                  Map<IRValue, IRValue> values) {
        List<IRValue> operands = instruction.operands().stream().map(value -> remap(values, value)).toList();
        IRValue.Local result = instruction.result() == null ? null : module.newTemp(instruction.result().type());
        return instruction.copy(result, operands);
    }
}
