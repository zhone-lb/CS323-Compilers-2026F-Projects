package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import impl.symbol.FunctionSymbol;
import impl.symbol.GlobalScope;
import impl.symbol.Scope;
import impl.symbol.VariableSymbol;
import impl.type.ArrayType;
import impl.type.PrimitiveType;
import impl.type.StructType;
import impl.type.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * SPL -> LLVM IR generator.
 *
 * <p>Handles module-level declarations, scopes, function definitions, and entry-block
 * storage. Expression translation lives in {@link ExpressionGenerator}; statement and
 * control-flow translation lives in {@link StatementGenerator}.</p>
 */
public class IRGenerator extends SplcBaseVisitor<Void> {
    /** Whole LLVM module text. */
    private final StringBuilder ir = new StringBuilder();
    /** Global symbols: globals, functions, struct types. */
    private GlobalScope globalScope = new GlobalScope();
    /** Innermost lexical scope currently being translated. */
    private Scope currentScope = globalScope;
    /** Stateless expression translator; shares this generator's emit state. */
    final ExpressionGenerator expressions = new ExpressionGenerator(this);
    /** Statement/control-flow translator. */
    private final StatementGenerator statements = new StatementGenerator(this);

    /** Instructions of the function currently being generated (after entry allocas). */
    private StringBuilder currentBody;
    /** Entry-block allocas collected while translating the current function. */
    private StringBuilder currentAllocas;
    /** Whether the current block already ended in br/ret. */
    private boolean llvmBlockTerminated;
    /** Label of the block currently being emitted. */
    private String llvmBlockLabel = "entry";
    /** Monotonic SSA temporary counter. */
    private int tempId;
    /** Monotonic control-flow label counter. */
    private int labelId;

    protected void emit(String line) {
        ir.append(line).append('\n');
    }

    String newTemp() {
        return "%t" + tempId++;
    }

    void emitAlloca(String line) {
        if (currentAllocas == null) {
            throw new IllegalStateException("alloca emitted outside a function");
        }
        currentAllocas.append("  ").append(line).append('\n');
    }

    void emitInstr(String line) {
        if (currentBody == null) {
            throw new IllegalStateException("instruction emitted outside a function");
        }
        if (llvmBlockTerminated) {
            throw new IllegalStateException("instruction after terminator: " + line);
        }
        currentBody.append("  ").append(line).append('\n');
    }

    void terminateLlvmBlock(String line) {
        emitInstr(line);
        llvmBlockTerminated = true;
    }

    String newLlvmLabel(String prefix) {
        return prefix + "." + labelId++;
    }

    String currentLlvmBlockLabel() {
        return llvmBlockLabel;
    }

    boolean isLlvmBlockTerminated() {
        return llvmBlockTerminated;
    }

    void startLlvmBlock(String label) {
        currentBody.append(label).append(":\n");
        llvmBlockLabel = label;
        llvmBlockTerminated = false;
    }

    /** The ONLY required interface for the fixed framework. */
    public String generate(Splc.ProgramContext tree) {
        ir.setLength(0);
        globalScope = new GlobalScope();
        currentScope = globalScope;
        currentBody = null;
        currentAllocas = null;
        llvmBlockTerminated = false;
        llvmBlockLabel = "entry";
        tempId = 0;
        labelId = 0;

        // Fixed runtime implemented in runtime/runtime.c.
        emit("declare i32 @read()");
        emit("declare i32 @write(i32)");
        emit("declare i32 @__spl_pow(i32, i32)");

        visit(tree);
        return ir.toString();
    }

    public GlobalScope getGlobalScope() {
        return globalScope;
    }

    protected Scope currentScope() {
        return currentScope;
    }

    private void enterScope() {
        currentScope = new Scope(currentScope);
    }

    private void exitScope() {
        currentScope = currentScope.getParent();
    }

    @Override
    public Void visitProgram(Splc.ProgramContext ctx) {
        // Visit global definitions in source order: structs and globals must be
        // registered before later declarations can refer to them.
        for (Splc.GlobalDefContext def : ctx.globalDef()) {
            visit(def);
        }
        return null;
    }

    // ------------------------------------------------------------------
    // SPL type resolution
    // ------------------------------------------------------------------

    private Type resolveType(Splc.TypeContext ctx) {
        if (ctx.INT() != null) return PrimitiveType.INT;
        return globalScope.resolveStruct(ctx.Identifier().getText());
    }

    /** Resolves a variable declaration, wrapping array dimensions right-to-left. */
    Type resolveDeclaredType(Splc.VariableDeclContext ctx) {
        Type type = resolveType(ctx.type());
        if (type == null) return null;
        for (int i = ctx.arrayDimension().size() - 1; i >= 0; i--) {
            int length = Integer.parseInt(ctx.arrayDimension(i).Number().getText());
            type = new ArrayType(type, length);
        }
        return type;
    }

    /** Maps an SPL type to its LLVM IR spelling. */
    String llvmType(Type type) {
        if (type instanceof PrimitiveType) return "i32";
        if (type instanceof StructType struct) return "%struct." + struct.getName();
        if (type instanceof ArrayType array) {
            return "[" + array.getLength() + " x " + llvmType(array.getElementType()) + "]";
        }
        throw new IllegalArgumentException("unsupported SPL type: " + type);
    }

    /** Parameter type: SPL arrays are passed by address, everything else by value. */
    String llvmParamType(Type type) {
        return type instanceof ArrayType ? "ptr" : llvmType(type);
    }

    // ------------------------------------------------------------------
    // Statements / lexical scopes
    // ------------------------------------------------------------------

    /**
     * Every SPL block ({ ... }) introduces a new lexical scope. The function body's
     * outermost block is handled separately by visitFunctionDef so parameters and
     * top-level locals share the function scope.
     */
    @Override
    public Void visitBlock(Splc.BlockContext ctx) {
        enterScope();
        try {
            for (Splc.StatementContext statement : ctx.statement()) {
                if (llvmBlockTerminated) break; // unreachable after return / terminating if
                visit(statement);
            }
        } finally {
            exitScope();
        }
        return null;
    }

    @Override
    public Void visitLocalVarStmt(Splc.LocalVarStmtContext ctx) {
        statements.emitLocalVarStmt(ctx);
        return null;
    }

    @Override
    public Void visitExprStmt(Splc.ExprStmtContext ctx) {
        statements.emitExprStmt(ctx);
        return null;
    }

    @Override
    public Void visitIfStmt(Splc.IfStmtContext ctx) {
        statements.emitIfStmt(ctx);
        return null;
    }

    @Override
    public Void visitWhileStmt(Splc.WhileStmtContext ctx) {
        statements.emitWhileStmt(ctx);
        return null;
    }

    @Override
    public Void visitReturnStmt(Splc.ReturnStmtContext ctx) {
        statements.emitReturnStmt(ctx);
        return null;
    }

    // ------------------------------------------------------------------
    // globalDef
    // ------------------------------------------------------------------

    @Override
    public Void visitStructDef(Splc.StructDefContext ctx) {
        String name = ctx.Identifier().getText();
        StructType struct = new StructType(name);
        StringBuilder fields = new StringBuilder();
        boolean valid = true;

        for (Splc.FieldDefContext field : ctx.fieldDef()) {
            Splc.VariableDeclContext decl = field.variableDecl();
            String fieldName = decl.Identifier().getText();
            Type fieldType = resolveDeclaredType(decl);
            if (fieldType == null) {
                valid = false;
                continue;
            }
            struct.defineMember(new VariableSymbol(fieldName, fieldType));
            if (fields.length() > 0) fields.append(", ");
            fields.append(llvmType(fieldType));
        }

        if (!valid || !globalScope.defineStruct(struct)) return null;

        emit("%struct." + name + " = type { " + fields + " }");
        return null;
    }

    @Override
    public Void visitGlobalVarDef(Splc.GlobalVarDefContext ctx) {
        Splc.VariableDeclContext decl = ctx.variableDecl();
        String name = decl.Identifier().getText();
        Type type = resolveDeclaredType(decl);
        if (type == null) return null;
        VariableSymbol symbol = new VariableSymbol(name, type);
        if (!globalScope.define(symbol)) return null;
        symbol.setLlvmStorage("@" + name);

        emit("@" + name + " = global " + llvmType(type) + " zeroinitializer");
        return null;
    }

    @Override
    public Void visitFunctionDef(Splc.FunctionDefContext ctx) {
        String name = ctx.Identifier().getText();
        Type returnType = resolveType(ctx.type());
        if (returnType == null) return null;

        // Register the signature before the body so direct recursion and later
        // calls can resolve this function.
        FunctionSymbol function = new FunctionSymbol(name, returnType, globalScope);
        if (ctx.parameterList() != null) {
            for (Splc.ParameterContext parameter : ctx.parameterList().parameter()) {
                Splc.VariableDeclContext decl = parameter.variableDecl();
                Type parameterType = resolveDeclaredType(decl);
                if (parameterType == null) continue;
                function.addParameter(new VariableSymbol(
                        decl.Identifier().getText(), parameterType));
            }
        }
        if (!globalScope.define(function)) return null;

        // Emit the definition with an entry block. Allocas discovered while
        // visiting the body are inserted directly after "entry:".
        List<String> parameterNames = new ArrayList<>();
        emit("define " + llvmType(returnType) + " @" + name
                + "(" + parameterDecls(function, parameterNames) + ") {");
        emit("entry:");

        StringBuilder savedBody = currentBody;
        StringBuilder savedAllocas = currentAllocas;
        boolean savedTerminated = llvmBlockTerminated;
        String savedBlock = llvmBlockLabel;
        Scope savedScope = currentScope;
        currentBody = new StringBuilder();
        currentAllocas = new StringBuilder();
        llvmBlockTerminated = false;
        llvmBlockLabel = "entry";
        currentScope = function;
        try {
            // Make non-array parameters addressable and mutable by copying them
            // into entry-block stack slots. Array parameters already hold an
            // address, so their storage is the incoming pointer.
            List<VariableSymbol> parameters = function.getParameters();
            for (int i = 0; i < parameters.size(); i++) {
                VariableSymbol parameter = parameters.get(i);
                String valueName = parameterNames.get(i);
                if (parameter.getType() instanceof ArrayType) {
                    parameter.setLlvmStorage(valueName);
                } else {
                    String slot = newTemp();
                    emitAlloca(slot + " = alloca " + llvmType(parameter.getType()));
                    emitAlloca("store " + llvmType(parameter.getType()) + " "
                            + valueName + ", ptr " + slot);
                    parameter.setLlvmStorage(slot);
                }
            }

            // The outermost body block shares the function scope, so parameters
            // and top-level locals live together; nested { ... } blocks get child
            // scopes through visitBlock.
            for (Splc.StatementContext statement : ctx.block().statement()) {
                if (llvmBlockTerminated) break; // unreachable after return / terminating if
                visit(statement);
            }
            ir.append(currentAllocas);
            ir.append(currentBody);
            if (!llvmBlockTerminated) {
                // Fallback for a body with no explicit return on every path.
                ir.append("  ret ").append(llvmType(returnType)).append(' ')
                        .append(zeroValue(returnType)).append('\n');
            }
        } finally {
            currentScope = savedScope;
            currentBody = savedBody;
            currentAllocas = savedAllocas;
            llvmBlockTerminated = savedTerminated;
            llvmBlockLabel = savedBlock;
        }
        emit("}");
        return null;
    }

    private String parameterDecls(FunctionSymbol function, List<String> names) {
        StringBuilder decls = new StringBuilder();
        int index = 0;
        for (VariableSymbol parameter : function.getParameters()) {
            if (decls.length() > 0) decls.append(", ");
            String parameterName = "%p" + index++;
            names.add(parameterName);
            decls.append(llvmParamType(parameter.getType()))
                    .append(' ').append(parameterName);
        }
        return decls.toString();
    }

    private static String zeroValue(Type type) {
        return type instanceof PrimitiveType ? "0" : "zeroinitializer";
    }
}
