package impl;

import generated.Splc;
import impl.codegen.Value;
import impl.ir.IRBasicBlock;
import impl.ir.IRInstruction;
import impl.ir.IRValue;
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
        IRValue.Local slot = gen.emitAlloca(gen.irType(type));
        symbol.setLlvmStorage(slot);

        if (def.ASSIGN() != null) {
            Value value = gen.expressions.emitValue(def.expression());
            gen.emitInstr(IRInstruction.store(value.operand, slot));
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
        IRValue.Local condition = gen.expressions.toI1(conditionValue);

        IRBasicBlock thenBlock = gen.newLlvmBlock("if.then");
        IRBasicBlock elseBlock = gen.newLlvmBlock("if.else");
        IRBasicBlock endBlock = gen.newLlvmBlock("if.end");
        boolean hasElse = stmt.block().size() > 1;
        IRBasicBlock falseBlock = hasElse ? elseBlock : endBlock;

        gen.emitInstr(new IRInstruction.Branch(condition, thenBlock, falseBlock));

        gen.startLlvmBlock(thenBlock);
        gen.visitBlock(stmt.block(0));
        boolean thenTerminated = gen.isLlvmBlockTerminated();
        if (!thenTerminated) {
            gen.emitInstr(new IRInstruction.Branch(endBlock));
        }

        boolean elseTerminated = false;
        if (hasElse) {
            gen.startLlvmBlock(elseBlock);
            gen.visitBlock(stmt.block(1));
            elseTerminated = gen.isLlvmBlockTerminated();
            if (!elseTerminated) {
                gen.emitInstr(new IRInstruction.Branch(endBlock));
            }
        }

        // When no else exists, the false edge still needs a landing block.
        // When both branches return, no continuation block is created and the
        // current block stays terminated so following statements are skipped.
        boolean needEnd = !hasElse || !thenTerminated || !elseTerminated;
        if (needEnd) {
            gen.startLlvmBlock(endBlock);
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
        IRBasicBlock condBlock = gen.newLlvmBlock("while.cond");
        IRBasicBlock bodyBlock = gen.newLlvmBlock("while.body");
        IRBasicBlock endBlock = gen.newLlvmBlock("while.end");

        gen.emitInstr(new IRInstruction.Branch(condBlock));

        gen.startLlvmBlock(condBlock);
        Value conditionValue = gen.expressions.emitValue(stmt.expression());
        IRValue.Local condition = gen.expressions.toI1(conditionValue);
        gen.emitInstr(new IRInstruction.Branch(condition, bodyBlock, endBlock));

        gen.startLlvmBlock(bodyBlock);
        gen.visitBlock(stmt.block());
        if (!gen.isLlvmBlockTerminated()) {
            gen.emitInstr(new IRInstruction.Branch(condBlock));
        }

        gen.startLlvmBlock(endBlock);
    }

    /** return expr; — terminate the current block with ret. */
    void emitReturnStmt(Splc.ReturnStmtContext ctx) {
        Splc.ReturnStatementContext stmt = ctx.returnStatement();
        Value value = gen.expressions.emitValue(stmt.expression());
        gen.emitInstr(IRInstruction.ret(value.operand));
    }
}
