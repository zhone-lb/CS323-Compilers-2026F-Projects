package impl.ir;

import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

/** Serializes an IR module to LLVM's textual syntax. */
public final class IRPrinter {
    private IRPrinter() {
    }

    public static String print(IRModule module) {
        StringBuilder out = new StringBuilder();
        for (IRModule.Item item : module.items()) {
            if (item instanceof IRModule.StructDefinition struct) {
                StringJoiner fields = new StringJoiner(", ", "{ ", " }");
                for (IRType field : struct.fields()) {
                    fields.add(type(field));
                }
                out.append(type(struct.type())).append(" = type ").append(fields).append('\n');
            } else if (item instanceof IRModule.GlobalVariable global) {
                out.append(operand(global.address())).append(" = global ")
                        .append(typedOperand(global.initializer())).append('\n');
            } else if (item instanceof IRFunction function) {
                printFunction(out, function);
            } else {
                throw new IllegalArgumentException("unknown module item: " + item);
            }
        }
        return out.toString();
    }

    private static void printFunction(StringBuilder out, IRFunction function) {
        out.append(function.isDeclaration() ? "declare " : "define ")
                .append(type(function.returnType())).append(" @").append(function.name())
                .append('(');
        StringJoiner parameters = new StringJoiner(", ");
        for (IRValue.Local parameter : function.parameters()) {
            parameters.add(function.isDeclaration() ? type(parameter.type())
                    : typedOperand(parameter));
        }
        out.append(parameters).append(')');
        if (function.isDeclaration()) {
            out.append('\n');
            return;
        }

        out.append(" {\n");
        for (IRBasicBlock block : function.blocks()) {
            out.append(block.name()).append(":\n");
            for (IRInstruction instruction : block.instructions()) {
                out.append("  ");
                printInstruction(out, instruction);
                out.append('\n');
            }
        }
        out.append("}\n");
    }

    private static void printInstruction(StringBuilder out, IRInstruction instruction) {
        IRValue.Local result = instruction.result();
        List<IRValue> operands = instruction.operands();
        if (result != null) {
            out.append(operand(result)).append(" = ");
        }

        switch (instruction.opcode()) {
            case ALLOCA -> out.append("alloca ")
                    .append(type(((IRInstruction.Alloca) instruction).allocatedType()));
            case LOAD -> out.append("load ").append(type(result.type())).append(", ")
                    .append(typedOperand(operands.get(0)));
            case STORE -> out.append("store ").append(typedOperand(operands.get(0)))
                    .append(", ").append(typedOperand(operands.get(1)));
            case GEP -> {
                IRInstruction.Gep gep = (IRInstruction.Gep) instruction;
                out.append("getelementptr ").append(type(gep.sourceType())).append(", ")
                        .append(typedOperand(gep.base()));
                for (IRValue index : gep.indices()) {
                    out.append(", ").append(typedOperand(index));
                }
            }
            case ADD, SUB, MUL, SDIV, SREM -> out.append(mnemonic(instruction.opcode()))
                    .append(' ').append(typedOperand(operands.get(0))).append(", ")
                    .append(operand(operands.get(1)));
            case ICMP -> {
                IRInstruction.Compare compare = (IRInstruction.Compare) instruction;
                out.append("icmp ").append(mnemonic(compare.predicate())).append(' ')
                        .append(typedOperand(operands.get(0))).append(", ")
                        .append(operand(operands.get(1)));
            }
            case ZEXT -> out.append("zext ").append(typedOperand(operands.get(0)))
                    .append(" to ").append(type(result.type()));
            case CALL -> {
                IRInstruction.Call call = (IRInstruction.Call) instruction;
                StringJoiner arguments = new StringJoiner(", ");
                for (IRValue argument : operands) {
                    arguments.add(typedOperand(argument));
                }
                out.append("call ").append(type(call.callee().returnType())).append(" @")
                        .append(call.callee().name()).append('(').append(arguments).append(')');
            }
            case PHI -> {
                IRInstruction.Phi phi = (IRInstruction.Phi) instruction;
                StringJoiner incoming = new StringJoiner(", ");
                for (IRInstruction.Phi.Incoming input : phi.incoming()) {
                    incoming.add("[ " + operand(input.value()) + ", %" + input.block().name() + " ]");
                }
                out.append("phi ").append(type(result.type())).append(' ').append(incoming);
            }
            case BR -> {
                IRInstruction.Branch branch = (IRInstruction.Branch) instruction;
                List<IRBasicBlock> targets = branch.targets();
                out.append("br ");
                if (!operands.isEmpty()) {
                    out.append(typedOperand(operands.get(0))).append(", ");
                }
                out.append("label %").append(targets.get(0).name());
                if (targets.size() > 1) {
                    out.append(", label %").append(targets.get(1).name());
                }
            }
            case RET -> out.append("ret ").append(typedOperand(operands.get(0)));
            case SHL -> out.append("shl ").append(typedOperand(operands.get(0))).append(", ")
                    .append(operand(operands.get(1)));
            case LSHR -> out.append("lshr ").append(typedOperand(operands.get(0))).append(", ")
                    .append(operand(operands.get(1)));
            case ASHR -> out.append("ashr ").append(typedOperand(operands.get(0))).append(", ")
                    .append(operand(operands.get(1)));
            case AND -> out.append("and ").append(typedOperand(operands.get(0))).append(", ")
                    .append(operand(operands.get(1)));
            case XOR -> out.append("xor ").append(typedOperand(operands.get(0))).append(", ")
                    .append(operand(operands.get(1)));
            case TRUNC -> out.append("trunc ")
                    .append(typedOperand(operands.get(0)))
                    .append(" to ").append(type(result.type()));
        }
    }

    private static String type(IRType type) {
        if (type instanceof IRType.Primitive primitive)
            return mnemonic(primitive);
        if (type instanceof IRType.Struct struct)
            return "%struct." + struct.name();
        if (type instanceof IRType.Array array) {
            return "[" + array.length() + " x " + type(array.elementType()) + "]";
        }
        throw new IllegalArgumentException("unsupported IR type: " + type);
    }

    private static String typedOperand(IRValue value) {
        return type(value.type()) + " " + operand(value);
    }

    private static String operand(IRValue value) {
        if (value instanceof IRValue.Local local)
            return "%" + local.name();
        if (value instanceof IRValue.Global global)
            return "@" + global.name();
        if (value instanceof IRValue.Constant constant)
            return constant.literal();
        throw new IllegalArgumentException("unsupported operand: " + value);
    }

    private static String mnemonic(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
