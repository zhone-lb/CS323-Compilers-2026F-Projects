package impl;

import generated.Splc;
import impl.codegen.Address;
import impl.codegen.Value;
import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRInstruction.Opcode;
import impl.ir.IRInstruction.Predicate;
import impl.ir.IRValue;
import impl.symbol.FunctionSymbol;
import impl.symbol.Symbol;
import impl.symbol.VariableSymbol;
import impl.type.ArrayType;
import impl.type.PrimitiveType;
import impl.type.StructType;
import impl.type.Type;
import java.util.ArrayList;
import java.util.List;

import static impl.ir.IRType.Primitive.I1;
import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/**
 * Expression code generation for SPL.
 *
 * <p>Separated from {@link IRGenerator} so that statement/declaration handling and
 * expression translation stay readable. This class only emits instructions through
 * the owning generator and never touches module-level declarations.</p>
 */
final class ExpressionGenerator {
    private final IRGenerator gen;

    ExpressionGenerator(IRGenerator gen) {
        this.gen = gen;
    }

    // ------------------------------------------------------------------
    // Lvalues and rvalues
    // ------------------------------------------------------------------

    /**
     * Returns the address of an lvalue expression (an assignable/addressable object):
     * variable x, parenthesized (x), array element a[i], struct member p.x,
     * and nested combinations such as a[b.x[2]].
     */
    Address emitAddress(Splc.ExpressionContext ctx) {
        if (ctx instanceof Splc.VarExprContext variable) {
            // Variable x: use its alloca, global symbol, or array-parameter pointer directly.
            Symbol symbol = gen.currentScope().resolve(variable.Identifier().getText());
            if (symbol instanceof VariableSymbol var && var.getLlvmStorage() != null) {
                return new Address(var.getType(), var.getLlvmStorage());
            }
            throw new IllegalStateException("unknown variable: " + variable.getText());
        }
        if (ctx instanceof Splc.ParenExprContext paren) {
            // Parenthesized (lvalue): the address is unchanged.
            return emitAddress(paren.expression());
        }
        if (ctx instanceof Splc.ArrayAccessExprContext access) {
            // Array element a[i] / a[i][j]: compute the base address, then GEP to the element.
            Address base = emitAddress(access.expression(0));
            if (!(base.type instanceof ArrayType array)) {
                throw new IllegalStateException("indexing a non-array: " + ctx.getText());
            }
            Value index = emitValue(access.expression(1));
            IRValue.Local elementPtr = gen.newTemp(PTR);
            gen.emitInstr(new IRInstruction.Gep(elementPtr, gen.irType(array), base.pointer,
                    List.of(IRValue.Constant.i32(0), index.operand)));
            return new Address(array.getElementType(), elementPtr);
        }
        if (ctx instanceof Splc.MemberExprContext member) {
            // Struct member p.x: compute the struct address, then GEP by field index.
            return emitMemberAddress(member, emitAddress(member.expression()));
        }
        throw new IllegalStateException("expression is not an lvalue: " + ctx.getText());
    }

    /** GEPs from a struct address to one of its fields. */
    private Address emitMemberAddress(Splc.MemberExprContext member, Address base) {
        if (!(base.type instanceof StructType struct)) {
            throw new IllegalStateException("member access on non-struct: " + member.getText());
        }
        String memberName = member.Identifier().getText();
        VariableSymbol field = struct.resolveMember(memberName);
        int index = struct.indexOfMember(memberName);
        IRValue.Local fieldPtr = gen.newTemp(PTR);
        gen.emitInstr(new IRInstruction.Gep(fieldPtr, gen.irType(struct), base.pointer,
                List.of(IRValue.Constant.i32(0), IRValue.Constant.i32(index))));
        return new Address(field.getType(), fieldPtr);
    }

    /**
     * Read-side address computation. Supports the same forms as emitAddress plus
     * struct-valued rvalues such as f().x or f().arr[0], which are first copied
     * into a temporary slot. Assignment targets still use emitAddress and must be
     * real lvalues.
     */
    private Address emitReadableAddress(Splc.ExpressionContext ctx) {
        if (ctx instanceof Splc.ParenExprContext paren) {
            return emitReadableAddress(paren.expression());
        }
        if (ctx instanceof Splc.VarExprContext) {
            return emitAddress(ctx);
        }
        if (ctx instanceof Splc.ArrayAccessExprContext access) {
            Address base = emitReadableAddress(access.expression(0));
            if (!(base.type instanceof ArrayType array)) {
                throw new IllegalStateException("indexing a non-array: " + ctx.getText());
            }
            Value index = emitValue(access.expression(1));
            IRValue.Local elementPtr = gen.newTemp(PTR);
            gen.emitInstr(new IRInstruction.Gep(elementPtr, gen.irType(array), base.pointer,
                    List.of(IRValue.Constant.i32(0), index.operand)));
            return new Address(array.getElementType(), elementPtr);
        }
        if (ctx instanceof Splc.MemberExprContext member) {
            return emitMemberAddress(member, emitReadableAddress(member.expression()));
        }
        return materialize(ctx);
    }

    /** Copies a struct rvalue into an entry-block slot and returns its address. */
    private Address materialize(Splc.ExpressionContext ctx) {
        Value value = emitValue(ctx);
        if (!(value.type instanceof StructType)) {
            throw new IllegalStateException("expected a struct value: " + ctx.getText());
        }
        IRValue.Local slot = gen.emitAlloca(gen.irType(value.type));
        gen.emitInstr(IRInstruction.store(value.operand, slot));
        return new Address(value.type, slot);
    }

    /** Emits a load from an lvalue address to get the value of a variable/element/member. */
    private Value emitLoad(Address address) {
        if (address.type instanceof ArrayType) {
            throw new IllegalStateException("cannot load an array as a value");
        }
        IRValue.Local temp = gen.newTemp(gen.irType(address.type));
        gen.emitInstr(IRInstruction.load(temp, address.pointer));
        return new Value(address.type, temp);
    }

    /**
     * Computes the rvalue of an expression: literals, variables/elements/members,
     * parentheses, assignment, calls, unary operators, power, mul/div/mod, add/sub,
     * relational, equality, and short-circuit && / ||.
     */
    Value emitValue(Splc.ExpressionContext ctx) {
        if (ctx instanceof Splc.NumberExprContext number) {
            // Integer literal: use it directly as a constant operand.
            return new Value(PrimitiveType.INT, IRValue.Constant.i32(number.Number().getText()));
        }
        if (ctx instanceof Splc.VarExprContext
                || ctx instanceof Splc.ArrayAccessExprContext
                || ctx instanceof Splc.MemberExprContext) {
            // Variable, a[i], p.x, including members of struct rvalues.
            return emitLoad(emitReadableAddress(ctx));
        }
        if (ctx instanceof Splc.ParenExprContext paren) {
            // (expr): parentheses only affect syntax, not the value.
            return emitValue(paren.expression());
        }
        if (ctx instanceof Splc.AssignExprContext assign) {
            // Assignment a = b: store the value and yield the stored value.
            return emitAssign(assign);
        }
        if (ctx instanceof Splc.CallExprContext call) {
            // Function call f(...).
            return emitCall(call);
        }
        if (ctx instanceof Splc.UnaryExprContext unary) {
            // Unary +x / -x / !x.
            return emitUnary(unary);
        }
        if (ctx instanceof Splc.PowExprContext pow) {
            // a ^ b (right-associative), via runtime __spl_pow.
            Value left = emitValue(pow.expression(0));
            Value right = emitValue(pow.expression(1));
            IRValue.Local temp = gen.newTemp(I32);
            gen.emitInstr(new IRInstruction.Call(temp, gen.irFunction("__spl_pow"),
                    List.of(left.operand, right.operand)));
            return new Value(PrimitiveType.INT, temp);
        }
        if (ctx instanceof Splc.MulDivModExprContext mulDivMod) {
            // Multiply *, divide /, modulo %.
            Opcode op = mulDivMod.MUL() != null ? Opcode.MUL
                    : mulDivMod.DIV() != null ? Opcode.SDIV : Opcode.SREM;
            return emitBinaryInt(mulDivMod.expression(0), mulDivMod.expression(1), op);
        }
        if (ctx instanceof Splc.AddSubExprContext addSub) {
            // Add + / subtract -.
            Opcode op = addSub.PLUS() != null ? Opcode.ADD : Opcode.SUB;
            return emitBinaryInt(addSub.expression(0), addSub.expression(1), op);
        }
        if (ctx instanceof Splc.RelExprContext rel) {
            // Relational < <= > >=; zext the i1 result to i32 0/1.
            Predicate op = rel.LT() != null ? Predicate.SLT
                    : rel.LE() != null ? Predicate.SLE
                    : rel.GT() != null ? Predicate.SGT : Predicate.SGE;
            return emitCompare(rel.expression(0), rel.expression(1), op);
        }
        if (ctx instanceof Splc.EqExprContext eq) {
            // Equality == / inequality !=; zext the i1 result to i32 0/1.
            return emitCompare(eq.expression(0), eq.expression(1),
                    eq.EQ() != null ? Predicate.EQ : Predicate.NE);
        }
        if (ctx instanceof Splc.AndExprContext and) {
            // Logical AND &&: short-circuit evaluation.
            return emitShortCircuit(and.expression(0), and.expression(1), true);
        }
        if (ctx instanceof Splc.OrExprContext or) {
            // Logical OR ||: short-circuit evaluation.
            return emitShortCircuit(or.expression(0), or.expression(1), false);
        }
        throw new IllegalStateException("unsupported expression: " + ctx.getText());
    }

    private Value emitBinaryInt(Splc.ExpressionContext leftCtx,
                                Splc.ExpressionContext rightCtx, Opcode op) {
        Value left = emitValue(leftCtx);
        Value right = emitValue(rightCtx);
        IRValue.Local temp = gen.newTemp(I32);
        gen.emitInstr(IRInstruction.binary(op, temp, left.operand, right.operand));
        return new Value(PrimitiveType.INT, temp);
    }

    private Value emitCompare(Splc.ExpressionContext leftCtx,
                              Splc.ExpressionContext rightCtx, Predicate op) {
        Value left = emitValue(leftCtx);
        Value right = emitValue(rightCtx);
        IRValue.Local cmp = gen.newTemp(I1);
        gen.emitInstr(new IRInstruction.Compare(cmp, op, left.operand, right.operand));
        IRValue.Local result = gen.newTemp(I32);
        gen.emitInstr(IRInstruction.zext(result, cmp));
        return new Value(PrimitiveType.INT, result);
    }

    private Value emitUnary(Splc.UnaryExprContext ctx) {
        Value operand = emitValue(ctx.expression());
        if (ctx.PLUS() != null) return operand;
        if (ctx.MINUS() != null) {
            IRValue.Local temp = gen.newTemp(I32);
            gen.emitInstr(IRInstruction.binary(Opcode.SUB, temp,
                    IRValue.Constant.i32(0), operand.operand));
            return new Value(PrimitiveType.INT, temp);
        }
        // Logical NOT: 0/1 result.
        IRValue.Local cmp = gen.newTemp(I1);
        gen.emitInstr(new IRInstruction.Compare(cmp, Predicate.EQ,
                operand.operand, IRValue.Constant.i32(0)));
        IRValue.Local result = gen.newTemp(I32);
        gen.emitInstr(IRInstruction.zext(result, cmp));
        return new Value(PrimitiveType.INT, result);
    }

    private Value emitAssign(Splc.AssignExprContext ctx) {
        Address target = emitAddress(ctx.expression(0));
        if (target.type instanceof ArrayType) {
            throw new IllegalStateException("array assignment is not allowed");
        }
        Value value = emitValue(ctx.expression(1));
        gen.emitInstr(IRInstruction.store(value.operand, target.pointer));
        // The assignment expression evaluates to the stored value (a = b = c).
        return new Value(target.type, value.operand);
    }

    private Value emitCall(Splc.CallExprContext ctx) {
        String name = ctx.Identifier().getText();
        Symbol symbol = gen.currentScope().resolve(name);
        if (symbol instanceof FunctionSymbol function) {
            List<Splc.ExpressionContext> args = ctx.argumentList() == null
                    ? List.of() : ctx.argumentList().expression();
            List<IRValue> callArgs = new ArrayList<>();
            List<VariableSymbol> parameters = function.getParameters();
            for (int i = 0; i < args.size(); i++) {
                Type parameterType = parameters.get(i).getType();
                if (parameterType instanceof ArrayType) {
                    Address address = emitReadableAddress(args.get(i));
                    callArgs.add(address.pointer);
                } else {
                    Value value = emitValue(args.get(i));
                    callArgs.add(value.operand);
                }
            }
            IRFunction callee = gen.irFunction(name);
            IRValue.Local temp = gen.newTemp(callee.returnType());
            gen.emitInstr(new IRInstruction.Call(temp, callee, callArgs));
            return new Value(function.getType(), temp);
        }
        return emitRuntimeCall(ctx, name);
    }

    private Value emitRuntimeCall(Splc.CallExprContext ctx, String name) {
        List<Splc.ExpressionContext> args = ctx.argumentList() == null
                ? List.of() : ctx.argumentList().expression();
        List<IRValue> callArgs = new ArrayList<>();
        int expected = switch (name) {
            case "read" -> 0;
            case "write" -> 1;
            case "__spl_pow" -> 2;
            default -> throw new IllegalStateException("unknown function: " + name);
        };
        for (int i = 0; i < expected; i++) {
            Value value = emitValue(args.get(i));
            callArgs.add(value.operand);
        }
        IRValue.Local temp = gen.newTemp(I32);
        gen.emitInstr(new IRInstruction.Call(temp, gen.irFunction(name), callArgs));
        return new Value(PrimitiveType.INT, temp);
    }

    /**
     * Short-circuit && and ||. The right operand is evaluated in its own block,
     * only reached when the left operand does not decide the result.
     */
    private Value emitShortCircuit(Splc.ExpressionContext leftCtx,
                                   Splc.ExpressionContext rightCtx, boolean isAnd) {
        Value left = emitValue(leftCtx);
        IRBasicBlock leftBlock = gen.currentLlvmBlock();

        IRValue.Local cond = toI1(left);

        IRBasicBlock rhsBlock = gen.newLlvmBlock(isAnd ? "and.rhs" : "or.rhs");
        IRBasicBlock endBlock = gen.newLlvmBlock(isAnd ? "and.end" : "or.end");
        if (isAnd) {
            gen.emitInstr(new IRInstruction.Branch(cond, rhsBlock, endBlock));
        } else {
            gen.emitInstr(new IRInstruction.Branch(cond, endBlock, rhsBlock));
        }

        gen.startLlvmBlock(rhsBlock);
        Value right = emitValue(rightCtx);
        IRBasicBlock rightBlock = gen.currentLlvmBlock();
        IRValue.Local rightBool = toBool(right);
        gen.emitInstr(new IRInstruction.Branch(endBlock));

        gen.startLlvmBlock(endBlock);
        IRValue.Local result = gen.newTemp(I32);
        IRValue.Constant shortValue = IRValue.Constant.i32(isAnd ? 0 : 1);
        gen.emitInstr(new IRInstruction.Phi(result, List.of(
                new IRInstruction.Phi.Incoming(shortValue, leftBlock),
                new IRInstruction.Phi.Incoming(rightBool, rightBlock))));
        return new Value(PrimitiveType.INT, result);
    }

    /** Converts an SPL i32 value into an LLVM i1 condition. */
    IRValue.Local toI1(Value value) {
        IRValue.Local cmp = gen.newTemp(I1);
        gen.emitInstr(new IRInstruction.Compare(cmp, Predicate.NE,
                value.operand, IRValue.Constant.i32(0)));
        return cmp;
    }

    private IRValue.Local toBool(Value value) {
        IRValue.Local cmp = toI1(value);
        IRValue.Local result = gen.newTemp(I32);
        gen.emitInstr(IRInstruction.zext(result, cmp));
        return result;
    }
}
