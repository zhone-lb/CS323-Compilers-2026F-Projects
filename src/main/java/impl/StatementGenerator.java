package impl;

import generated.Splc;
import impl.codegen.Value;
import impl.symbol.VariableSymbol;
import impl.type.Type;

/**
 * Statement and control-flow code generation for SPL.
 *
 * <p>Owns translation of local declarations, expression statements, if/else,
 * while, and return. Each construct emits proper basic blocks and terminates
 * them with br/ret; unreachable statements are skipped by the caller's block
 * loop once {@link IRGenerator#isLlvmBlockTerminated()} becomes true.</p>
 */
final class StatementGenerator {
    private final IRGenerator gen;

    StatementGenerator(IRGenerator gen) {
        this.gen = gen;
    }

    /** Local variable declaration: entry-block alloca, optional initializer store. */
    void emitLocalVarStmt(Splc.LocalVarStmtContext ctx) {
        Splc.LocalVarDefContext def = ctx.localVarDef();
        Splc.VariableDeclContext decl = def.variableDecl();
        String name = decl.Identifier().getText();
        Type type = gen.resolveDeclaredType(decl);
        if (type == null) return;

        VariableSymbol symbol = new VariableSymbol(name, type);
        if (!gen.currentScope().define(symbol)) return;

        // All locals get a stack slot in the entry block.
        String slot = gen.newTemp();
        symbol.setLlvmStorage(slot);
        gen.emitAlloca(slot + " = alloca " + gen.llvmType(type));

        if (def.ASSIGN() != null) {
            Value value = gen.expressions.emitValue(def.expression());
            gen.emitInstr("store " + gen.llvmType(value.type) + " " + value.operand
                    + ", ptr " + slot);
        }
    }

    /** Expression statement: evaluate for its side effects. */
    void emitExprStmt(Splc.ExprStmtContext ctx) {
        gen.expressions.emitValue(ctx.expressionStatement().expression());
    }

    /**
     * if (cond) then [else other]
     *
     * <pre>
     *   br cond, then, else/end
     * then: ... br end
     * else: ... br end
     * end:
     * </pre>
     */
    void emitIfStmt(Splc.IfStmtContext ctx) {
        Splc.IfStatementContext stmt = ctx.ifStatement();
        Value conditionValue = gen.expressions.emitValue(stmt.expression());
        String condition = gen.expressions.toI1(conditionValue);

        String thenLabel = gen.newLlvmLabel("if.then");
        String elseLabel = gen.newLlvmLabel("if.else");
        String endLabel = gen.newLlvmLabel("if.end");
        boolean hasElse = stmt.block().size() > 1;
        String falseLabel = hasElse ? elseLabel : endLabel;

        gen.terminateLlvmBlock("br i1 " + condition + ", label %" + thenLabel
                + ", label %" + falseLabel);

        gen.startLlvmBlock(thenLabel);
        gen.visitBlock(stmt.block(0));
        boolean thenTerminated = gen.isLlvmBlockTerminated();
        if (!thenTerminated) {
            gen.terminateLlvmBlock("br label %" + endLabel);
        }

        boolean elseTerminated = false;
        if (hasElse) {
            gen.startLlvmBlock(elseLabel);
            gen.visitBlock(stmt.block(1));
            elseTerminated = gen.isLlvmBlockTerminated();
            if (!elseTerminated) {
                gen.terminateLlvmBlock("br label %" + endLabel);
            }
        }

        // When no else exists, the false edge still needs a landing block.
        // When both branches return, no continuation block is created and the
        // current block stays terminated so following statements are skipped.
        boolean needEnd = !hasElse || !thenTerminated || !elseTerminated;
        if (needEnd) {
            gen.startLlvmBlock(endLabel);
        }
    }

    /**
     * while (cond) body
     *
     * <pre>
     *   br cond
     * cond: %c = ... ; br %c, body, end
     * body: ... ; br cond
     * end:
     * </pre>
     */
    void emitWhileStmt(Splc.WhileStmtContext ctx) {
        Splc.WhileStatementContext stmt = ctx.whileStatement();
        String condLabel = gen.newLlvmLabel("while.cond");
        String bodyLabel = gen.newLlvmLabel("while.body");
        String endLabel = gen.newLlvmLabel("while.end");

        gen.terminateLlvmBlock("br label %" + condLabel);

        gen.startLlvmBlock(condLabel);
        Value conditionValue = gen.expressions.emitValue(stmt.expression());
        String condition = gen.expressions.toI1(conditionValue);
        gen.terminateLlvmBlock("br i1 " + condition + ", label %" + bodyLabel
                + ", label %" + endLabel);

        gen.startLlvmBlock(bodyLabel);
        gen.visitBlock(stmt.block());
        if (!gen.isLlvmBlockTerminated()) {
            gen.terminateLlvmBlock("br label %" + condLabel);
        }

        gen.startLlvmBlock(endLabel);
    }

    /** return expr; — terminate the current block with ret. */
    void emitReturnStmt(Splc.ReturnStmtContext ctx) {
        Splc.ReturnStatementContext stmt = ctx.returnStatement();
        Value value = gen.expressions.emitValue(stmt.expression());
        gen.terminateLlvmBlock("ret " + gen.llvmType(value.type) + " " + value.operand);
    }
}
