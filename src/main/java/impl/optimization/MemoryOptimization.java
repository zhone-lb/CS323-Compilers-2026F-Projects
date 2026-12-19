// src/main/java/impl/optimization/MemoryOptimization.java
package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRModule;
import impl.ir.IRValue;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class MemoryOptimization implements OptimizationPass {

    @Override
    public boolean run(IRModule module) {
        boolean changed = false;
        for (IRFunction f : module.functions()) {
            if (f.isDeclaration())
                continue;
            Set<IRValue> allocas = localAllocas(f);
            for (IRBasicBlock block : f.blocks()) {
                if (forwardBlock(f, block, allocas))
                    changed = true;
                if (deadStoreElimination(f, block, allocas))
                    changed = true;
            }
        }
        return changed;
    }

    private boolean deadStoreElimination(IRFunction f, IRBasicBlock block, Set<IRValue> allocas) {
        Map<IRValue, IRInstruction> available = new IdentityHashMap<>();
        boolean changed = false;

        for (IRInstruction ins : List.copyOf(block.instructions())) {
            switch (ins.opcode()) {
                case STORE -> {
                    IRValue address = ins.operands().get(1);
                    if (available.containsKey(address)) {
                        block.remove(available.get(address));
                        changed = true;
                    }
                    available.put(address, ins);

                }
                case LOAD -> {
                    IRValue address = ins.operands().get(0);
                    available.keySet().removeIf(k -> mayAlias(k, address, allocas));
                }
                case CALL -> {
                    available.keySet().removeIf(addr -> !allocas.contains(addr));
                }

                default -> {
                }
            }
        }

        return changed;
    }

    private boolean forwardBlock(IRFunction f, IRBasicBlock block, Set<IRValue> allocas) {
        // 地址 -> 该地址最近写入的值。只认对象身份，Local/Global 都适用。
        Map<IRValue, IRValue> available = new IdentityHashMap<>();
        boolean changed = false;

        // 先快照，遍历期间会 remove 指令
        for (IRInstruction ins : List.copyOf(block.instructions())) {
            switch (ins.opcode()) {
                case STORE -> {
                    IRValue value = ins.operands().get(0);
                    IRValue address = ins.operands().get(1);
                    invalidateAliases(available, address, allocas);
                    available.put(address, value);
                }
                case LOAD -> {
                    IRValue address = ins.operands().get(0);
                    IRValue los = available.get(address);
                    if (los != null
                            && los.type().equals(ins.result().type())) {
                        f.replaceUses(ins.result(), los);
                        block.remove(ins);
                        changed = true;
                    } else {
                        available.put(address, ins.result()); // load 过的地址记下来
                    }
                }
                case CALL -> {
                    // 调用可能改全局/数组；局部标量 alloca 的地址无法传给调用（SPL 无取地址），
                    // 所以可保留 alloca 对应的缓存项，其余保守清掉。
                    available.keySet().removeIf(addr -> !allocas.contains(addr));
                }
                default -> {
                    /* 纯计算及其它指令不影响 available */ }
            }
        }
        return changed;
    }

    /** 写 address 后，清掉所有可能与它别名的缓存项。 */
    private static void invalidateAliases(Map<IRValue, IRValue> available,
            IRValue address, Set<IRValue> allocas) {
        Iterator<Map.Entry<IRValue, IRValue>> it = available.entrySet().iterator();
        while (it.hasNext()) {
            IRValue key = it.next().getKey();
            if (mayAlias(key, address, allocas))
                it.remove();
        }
    }

    private static boolean mayAlias(IRValue a, IRValue b, Set<IRValue> allocas) {
        if (a == b)
            return true;
        if (a instanceof IRValue.Global ga && b instanceof IRValue.Global gb)
            return ga.name().equals(gb.name());
        boolean aAlloca = allocas.contains(a);
        boolean bAlloca = allocas.contains(b);
        if (aAlloca && bAlloca)
            return false; // 两个不同的 alloca
        if ((aAlloca && b instanceof IRValue.Global)
                || (bAlloca && a instanceof IRValue.Global))
            return false;
        return true; // GEP、参数指针等保守视为可能别名
    }

    private static Set<IRValue> localAllocas(IRFunction f) {
        Set<IRValue> set = Collections.newSetFromMap(new IdentityHashMap<>());
        for (IRBasicBlock b : f.blocks()) {
            for (IRInstruction i : b.instructions()) {
                if (i instanceof IRInstruction.Alloca)
                    set.add(i.result());
            }
        }
        return set;
    }
}