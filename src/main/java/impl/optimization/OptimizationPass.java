package impl.optimization;

import impl.ir.IRModule;

public interface OptimizationPass {
    boolean run(IRModule module);
}