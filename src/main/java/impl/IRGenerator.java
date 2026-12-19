package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRPrinter;
import impl.ir.IRType;
import impl.ir.IRValue;
import impl.optimization.ArithmeticOptimization;
import impl.optimization.CommonSubexpressionEliminationPass;
import impl.optimization.LoopInvariantCodeMotionPass;
import impl.optimization.LoopUnrollingPass;
import impl.optimization.Mem2RegPass;
import impl.optimization.MemoryOptimization;
import impl.optimization.OptimizationPass;
import impl.optimization.RedundancyControlFlowPass;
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

import static impl.ir.IRType.Primitive.I32;
import static impl.ir.IRType.Primitive.PTR;

/**
 * SPL -> LLVM IR generator.
 *
 * <p>Handles module-level declarations, scopes, function definitions, and entry-block
 * storage. Expression translation lives in {@link ExpressionGenerator}; statement and
 * control-flow translation lives in {@link StatementGenerator}.</p>
 */
public class IRGenerator extends SplcBaseVisitor<Void> {
    /** Whole module under construction. */
    private IRModule module;
    /** Global symbols: globals, functions, struct types. */
    private GlobalScope globalScope = new GlobalScope();
    /** Innermost lexical scope currently being translated. */
    private Scope currentScope = globalScope;
    /** Stateless expression translator; shares this generator's emit state. */
    final ExpressionGenerator expressions = new ExpressionGenerator(this);
    /** Statement/control-flow translator. */
    private final StatementGenerator statements = new StatementGenerator(this);

    private IRFunction currentFunction;
    private IRBasicBlock currentBlock;
    /** Entry storage and parameter stores precede the ordinary function body. */
    private int entryPrefixSize;

    IRValue.Local newTemp(IRType type) {
        return module.newTemp(type);
    }

    IRValue.Local emitAlloca(IRType type) {
        IRValue.Local slot = newTemp(PTR);
        emitEntryInstr(new IRInstruction.Alloca(slot, type));
        return slot;
    }

    private void emitEntryInstr(IRInstruction instruction) {
        if (currentFunction == null) {
            throw new IllegalStateException("entry instruction emitted outside a function");
        }
        currentFunction.entry().insert(entryPrefixSize, instruction);
        entryPrefixSize++;
    }

    void emitInstr(IRInstruction instruction) {
        if (currentBlock == null) {
            throw new IllegalStateException("instruction emitted outside a function");
        }
        currentBlock.append(instruction);
    }

    IRBasicBlock newLlvmBlock(String prefix) {
        return module.newBlock(prefix);
    }

    IRBasicBlock currentLlvmBlock() {
        return currentBlock;
    }

    boolean isLlvmBlockTerminated() {
        return currentBlock != null && currentBlock.terminator() != null;
    }

    void startLlvmBlock(IRBasicBlock block) {
        if (currentBlock != null && !isLlvmBlockTerminated()) {
            throw new IllegalStateException("previous basic block has no terminator");
        }
        currentFunction.addBlock(block);
        currentBlock = block;
    }

    IRFunction irFunction(String name) {
        return module.function(name);
    }

    /** The required interface for the fixed framework. */
    public String generate(Splc.ProgramContext tree) {
        IRModule ir = generateModel(tree);
        new Mem2RegPass().run(ir);
        MemoryOptimization memory = new MemoryOptimization();
        ArithmeticOptimization arithmetic = new ArithmeticOptimization();
        memory.run(ir);
        arithmetic.run(ir);
        new LoopInvariantCodeMotionPass().run(ir);
        new LoopUnrollingPass().run(ir);
        List<OptimizationPass> passes = List.of(
                memory,
                arithmetic,
                new CommonSubexpressionEliminationPass(),
                new RedundancyControlFlowPass());
        boolean changed;
        do {
            changed = false;
            for (OptimizationPass pass : passes) {
                changed |= pass.run(ir);
            }
        } while (changed);
        return IRPrinter.print(ir);
    }

    /** Build the module consumed by subsequent optimization passes. */
    public IRModule generateModel(Splc.ProgramContext tree) {
        module = new IRModule();
        globalScope = new GlobalScope();
        currentScope = globalScope;
        currentFunction = null;
        currentBlock = null;
        entryPrefixSize = 0;

        // Fixed runtime implemented in runtime/runtime.c.
        declareRuntime("read");
        declareRuntime("write", I32);
        declareRuntime("__spl_pow", I32, I32);

        visit(tree);
        return module;
    }

    private void declareRuntime(String name, IRType... parameterTypes) {
        List<IRValue.Local> parameters = new ArrayList<>();
        for (int i = 0; i < parameterTypes.length; i++) {
            parameters.add(new IRValue.Local(parameterTypes[i], "p" + i));
        }
        module.add(new IRFunction(name, I32, parameters, true));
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

    /** Maps source-language types into the IR type system. */
    IRType irType(Type type) {
        if (type instanceof PrimitiveType) return I32;
        if (type instanceof StructType struct) return new IRType.Struct(struct.getName());
        if (type instanceof ArrayType array) {
            return new IRType.Array(array.getLength(), irType(array.getElementType()));
        }
        throw new IllegalArgumentException("unsupported SPL type: " + type);
    }

    /** Parameter type: SPL arrays are passed by address, everything else by value. */
    IRType irParamType(Type type) {
        return type instanceof ArrayType ? PTR : irType(type);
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
                if (isLlvmBlockTerminated()) break; // unreachable after return / terminating if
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
        List<IRType> fields = new ArrayList<>();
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
            fields.add(irType(fieldType));
        }

        if (!valid || !globalScope.defineStruct(struct)) return null;

        module.add(new IRModule.StructDefinition(new IRType.Struct(name), fields));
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
        IRValue.Global address = new IRValue.Global(name);
        symbol.setLlvmStorage(address);

        module.add(new IRModule.GlobalVariable(address,
                new IRValue.Constant(irType(type), "zeroinitializer")));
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

        // Register the IR function before translating its body, including
        // direct recursion. Entry allocas can be inserted as locals are found.
        List<IRValue.Local> parameterValues = new ArrayList<>();
        List<VariableSymbol> parameters = function.getParameters();
        for (int i = 0; i < parameters.size(); i++) {
            parameterValues.add(new IRValue.Local(irParamType(parameters.get(i).getType()),
                    "p" + i));
        }
        IRFunction irFunction = new IRFunction(name, irType(returnType), parameterValues, false);
        module.add(irFunction);

        Scope savedScope = currentScope;
        currentFunction = irFunction;
        currentBlock = null;
        entryPrefixSize = 0;
        startLlvmBlock(new IRBasicBlock("entry"));
        currentScope = function;
        try {
            // Make non-array parameters addressable and mutable by copying them
            // into entry-block stack slots. Array parameters already hold an
            // address, so their storage is the incoming pointer.
            for (int i = 0; i < parameters.size(); i++) {
                VariableSymbol parameter = parameters.get(i);
                IRValue.Local value = parameterValues.get(i);
                if (parameter.getType() instanceof ArrayType) {
                    parameter.setLlvmStorage(value);
                } else {
                    IRValue.Local slot = emitAlloca(irType(parameter.getType()));
                    emitEntryInstr(IRInstruction.store(value, slot));
                    parameter.setLlvmStorage(slot);
                }
            }

            // The outermost body block shares the function scope, so parameters
            // and top-level locals live together; nested { ... } blocks get child
            // scopes through visitBlock.
            for (Splc.StatementContext statement : ctx.block().statement()) {
                if (isLlvmBlockTerminated()) break; // unreachable after return / terminating if
                visit(statement);
            }
            if (!isLlvmBlockTerminated()) {
                // Fallback for a body with no explicit return on every path.
                emitInstr(IRInstruction.ret(zeroValue(returnType)));
            }
        } finally {
            currentScope = savedScope;
            currentFunction = null;
            currentBlock = null;
            entryPrefixSize = 0;
        }
        return null;
    }

    private IRValue.Constant zeroValue(Type type) {
        return new IRValue.Constant(irType(type),
                type instanceof PrimitiveType ? "0" : "zeroinitializer");
    }
}
