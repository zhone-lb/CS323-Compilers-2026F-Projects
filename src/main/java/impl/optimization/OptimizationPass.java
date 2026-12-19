package impl.optimization;

import impl.ir.IRModule;

/** A module transformation that reports whether it changed the IR. */
public interface OptimizationPass {
    boolean run(IRModule module);
}
