package impl;

import java.util.HashMap;
import java.util.List;

import org.antlr.v4.runtime.tree.TerminalNode;

import framework.project4.ErrorReporter;
import generated.Splc;
import generated.SplcBaseVisitor;
import impl.symbol.*;
import impl.type.*;

// Project 3 name-resolution implementation, extended with Project 4 type checking.
public final class SemanticAnalyzer extends SplcBaseVisitor<Void> {
    private final GlobalScope globalScope = new GlobalScope();
    private Scope currentScope = globalScope;
    private final ErrorReporter reporter;

    public SemanticAnalyzer(ErrorReporter reporter) { this.reporter = reporter; }
    public GlobalScope getGlobalScope() { return globalScope; }

    public void analyze(Splc.ProgramContext program) {
        // TODO: visit global definitions in source order.
        visit(program);
    }

    private Type resolveType(Splc.TypeContext ctx) {
        // Project 3: INT -> PrimitiveType.INT; STRUCT -> previously completed
        // canonical StructType from GlobalScope.
        if (ctx.INT() != null) return PrimitiveType.INT;
        Type type = globalScope.resolveStruct(ctx.Identifier().getText());
        if (type == null) reporter.undefinedStruct(ctx.Identifier().getSymbol());
        return type;
    }

    private Type resolveDeclaredType(Splc.VariableDeclContext ctx) {
        // Project 3: resolve the base type and wrap array dimensions right-to-left.
        Type currentType = resolveType(ctx.type());
        if (currentType == null) return null;
        for(int i = ctx.arrayDimension().size() - 1; i >= 0; i--) {
            currentType = new ArrayType(currentType, Integer.parseInt(ctx.arrayDimension(i).Number().getText()));
        }
        return currentType;
    }

    private void enterScope() { currentScope = new Scope(currentScope); }
    private void exitScope() { currentScope = currentScope.getParent(); }

    @Override
    public Void visitStructDef(Splc.StructDefContext ctx) {
        // Project 3: build members in declaration order; register only a
        // complete, internally valid StructType.
        StructType currentStructType = new StructType(ctx.Identifier().getText());
        boolean valid = true;
        for (Splc.FieldDefContext field : ctx.fieldDef()) {
            String name = field.variableDecl().Identifier().getText();
            Type type = resolveDeclaredType(field.variableDecl());
            VariableSymbol variableSymbol = new VariableSymbol(name, type);
            if (type == null) { valid = false; continue; }
            if (!currentStructType.defineMember(variableSymbol)) {
                reporter.duplicateMember(field.variableDecl().Identifier().getSymbol());
                valid = false;
            }
        }
        if (valid && !globalScope.defineStruct(currentStructType)) 
            reporter.redefinedStruct(ctx.Identifier().getSymbol());
        return null;
    }

    @Override
    public Void visitGlobalVarDef(Splc.GlobalVarDefContext ctx) {
        // Project 3: resolve the declared type and define the global variable.
        String name = ctx.variableDecl().Identifier().getText();
        Type type = resolveDeclaredType(ctx.variableDecl());
        if (type == null) return null;
        if (!globalScope.define(new VariableSymbol(name, type)))
            reporter.redefinedSymbol(ctx.variableDecl().Identifier().getSymbol());
        return null;
    }

    @Override
    public Void visitFunctionDef(Splc.FunctionDefContext ctx) {
        // Project 3: register the function before its body (direct recursion).
        // Use FunctionSymbol as the function scope; the outermost body shares it.
        String func_name = ctx.Identifier().getText();
        Type func_type = resolveType(ctx.type());
        if (func_type == null) return null;
        FunctionSymbol functionSymbol = new FunctionSymbol(func_name, func_type, globalScope);
        if (ctx.parameterList() != null) {
            for (Splc.ParameterContext parameterContext : ctx.parameterList().parameter()) {
                String name = parameterContext.variableDecl().Identifier().getText();
                Type type = resolveDeclaredType(parameterContext.variableDecl());
                if (type == null) continue;
                if (!functionSymbol.addParameter(new VariableSymbol(name, type)))
                    reporter.redefinedSymbol(parameterContext.variableDecl().Identifier().getSymbol());
            }
        }
        if (!globalScope.define(functionSymbol))
            reporter.redefinedSymbol(ctx.Identifier().getSymbol());
        else {
            currentScope = functionSymbol;
            for (Splc.StatementContext statementContext : ctx.block().statement()) {
                visitStatement(statementContext);
            }
            currentScope = globalScope;
        }
        return null;
    }

    @Override
    public Void visitBlock(Splc.BlockContext ctx) {
        // Project 3: nested blocks create a child scope and restore it on exit.
        currentScope = new Scope(currentScope);
        for (Splc.StatementContext statementContext : ctx.statement()) {
            visitStatement(statementContext);
        }
        currentScope = currentScope.getParent();
        return null;
    }

    @Override
    public Void visitLocalVarDef(Splc.LocalVarDefContext ctx) {
        // Project 3: define the variable before visiting its initializer.
        // Project 4: check initializer compatibility; array initialization is not supported.
        String name = ctx.variableDecl().Identifier().getText();
        Type type = resolveDeclaredType(ctx.variableDecl());
        if (type != null && !currentScope.define(new VariableSymbol(name, type)))
            reporter.redefinedSymbol(ctx.variableDecl().Identifier().getSymbol());
        if (type != null && ctx.ASSIGN() != null) {
            Type type2 = resolveExpressionType(ctx.expression());
            if (type2 == null) ;
            else if (type instanceof ArrayType)
                reporter.arrayInitializerNotSupported(ctx.variableDecl().Identifier().getSymbol());
            else if (!type.equals(type2)) 
                reporter.typeMismatch(ctx.ASSIGN().getSymbol());
        }
        return null;
    }

    @Override
    public Void visitReturnStatement(Splc.ReturnStatementContext ctx) {
        // TODO: check the expression against the current function return type.
        Scope funcScope = currentScope;
        while (!(funcScope instanceof FunctionSymbol)) funcScope = funcScope.getParent();
        if (funcScope != null && funcScope instanceof FunctionSymbol functionSymbol) {
            Type type = resolveExpressionType(ctx.expression());
            if (functionSymbol.getType() != null && type != null && !functionSymbol.getType().equals(type)) 
                reporter.typeMismatch(ctx.RETURN().getSymbol());
        }
        return null;
    }

    @Override
    public Void visitIfStatement(Splc.IfStatementContext ctx) {
        // TODO: check the condition type; visit both blocks.
        Type type = resolveExpressionType(ctx.expression());
        if (type != null && !type.equals(PrimitiveType.INT)) 
            reporter.badConditionType(ctx.IF().getSymbol());
        for (Splc.BlockContext blockContext : ctx.block())
            visitBlock(blockContext);
        return null;
    }

    @Override
    public Void visitWhileStatement(Splc.WhileStatementContext ctx) {
        // TODO: check the condition type; visit the loop block.
        Type type = resolveExpressionType(ctx.expression());
        if (type != null && !type.equals(PrimitiveType.INT)) 
            reporter.badConditionType(ctx.WHILE().getSymbol());
        visitBlock(ctx.block());
        return null;
    }

    public boolean isValidLeftValue(Splc.ExpressionContext ctx) {
        if (ctx.expression().size() == 1 && ctx.LPAREN() != null)   // (exp)
            return isValidLeftValue(ctx.expression(0));
        if (ctx.Identifier() != null && ctx.DOT() == null && ctx.LPAREN() == null) return true;     // x or p
        if (ctx.LBRACK() != null && isValidLeftValue(ctx.expression(0))) return true;            // exp[exp], check exp0
        if (ctx.DOT() != null && isValidLeftValue(ctx.expression(0))) return true;               // exp.id, check exp0
        return false;
    }

    public int ArrayTypeDepth(ArrayType arrayType) {
        return (arrayType.getElementType() instanceof ArrayType arrayType2) ? ArrayTypeDepth(arrayType2) : 0;
    }

    public Type resolveExpressionType(Splc.ExpressionContext ctx) {
        HashMap<Splc.ExpressionContext, Type> map = new HashMap<>();
        for (Splc.ExpressionContext expressionContext : ctx.expression()) {
            map.put(expressionContext, resolveExpressionType(expressionContext));
        }

        if (ctx.Number() != null) return PrimitiveType.INT;
        else if (ctx.Identifier() != null) {     
            if (ctx.LPAREN() != null) {     // function
                Symbol symbol = currentScope.resolve(ctx.Identifier().getText());
                if (symbol == null) 
                    reporter.undeclaredIdentifier(ctx.Identifier().getSymbol());
                else if (symbol instanceof FunctionSymbol functionSymbol) {
                    if (ctx.argumentList() == null) {
                        if (functionSymbol.getParameters().size() != 0) 
                            reporter.badArgumentCount(ctx.Identifier().getSymbol());
                        else return functionSymbol.getType();
                    }
                    else {
                        for (Splc.ExpressionContext expressionContext : ctx.argumentList().expression()) {
                            map.put(expressionContext, resolveExpressionType(expressionContext));
                        }
                        List<VariableSymbol> list = functionSymbol.getParameters();
                        if (list.size() == ctx.argumentList().expression().size()) {
                            boolean valid = true;
                            for (int i = 0; i < list.size(); i++) {
                                if (list.get(i).getType() == null || map.get(ctx.argumentList().expression(i)) == null) {
                                    valid = false;
                                }
                                else if (!list.get(i).getType().equals(map.get(ctx.argumentList().expression(i)))) {
                                    reporter.badArgumentType(ctx.argumentList().expression(i).getStart());
                                    valid = false;
                                }
                            }
                            if (valid == true) return functionSymbol.getType();
                        }
                        else reporter.badArgumentCount(ctx.Identifier().getSymbol());
                    }
                }
                else reporter.notFunction(ctx.Identifier().getSymbol());
            }
            else if (ctx.DOT() != null) {   // struct member
                Type type = map.get(ctx.expression(0));
                if (type == null) return null;
                if (type instanceof StructType structType) {
                    VariableSymbol vs = structType.resolveMember(ctx.Identifier().getText());
                    if (vs == null) reporter.unknownMember(ctx.Identifier().getSymbol());
                    else return vs.getType();
                }
                else reporter.expectedStruct(ctx.DOT().getSymbol());
            }
            else {                                  // identifier
                Symbol symbol = currentScope.resolve(ctx.Identifier().getText());
                if (symbol == null) {
                    reporter.undeclaredIdentifier(ctx.Identifier().getSymbol());
                    return null;
                }
                else if (symbol instanceof FunctionSymbol functionSymbol) 
                    reporter.notVariable(ctx.Identifier().getSymbol());
                else return symbol.getType();
            }
        }
        else {
            if (ctx.expression().size() == 1) {     // unary operator
                Type type = map.get(ctx.expression(0));
                if (ctx.LPAREN() != null) return type;  
                else if (type != null && type != PrimitiveType.INT) 
                    reporter.badUnaryOperand(ctx.getStart());
                else return type;
            }
            else {
                if (ctx.LBRACK() != null) {         // array
                    Type type1 = map.get(ctx.expression(0)), type2 = map.get(ctx.expression(1));
                    if (type1 != null && type2 != null) {
                        if (type1 instanceof ArrayType arrayType) {
                            if (!type2.equals(PrimitiveType.INT)) reporter.badIndexType(ctx.LBRACK().getSymbol());
                            else return arrayType.getElementType();
                        }
                        else reporter.expectedArray(ctx.LBRACK().getSymbol());
                    }
                            
                }
                else if (ctx.ASSIGN() != null) {    // assign
                    Type type1 = map.get(ctx.expression(0)), type2 = map.get(ctx.expression(1));
                    if (type1 == null || type2 == null) ;
                    else if (!isValidLeftValue(ctx.expression(0)) || type1 instanceof ArrayType) reporter.invalidAssignmentTarget(ctx.ASSIGN().getSymbol());
                    else if (!type1.equals(type2)) reporter.typeMismatch(ctx.ASSIGN().getSymbol());
                    else return type1;
                }
                else {                              //binary operator
                    Type type1 = map.get(ctx.expression(0)), type2 = map.get(ctx.expression(1));
                    if (type1 == null || type2 == null) ;
                    else if (type1.equals(PrimitiveType.INT) && type2.equals(PrimitiveType.INT)) return type1;
                    else reporter.badBinaryOperand(ctx.getChild(TerminalNode.class, 0).getSymbol());
                }
            }
        }
        return null; // TODO: return the type of the expression, or null if it cannot be determined.
    }

    @Override
    public Void visitExpression(Splc.ExpressionContext ctx) {
        // TODO: retain Project 3 name resolution and add Project 4 type checking.
        // You may choose any suitable internal implementation.
        resolveExpressionType(ctx);
        return null;
    }
}
