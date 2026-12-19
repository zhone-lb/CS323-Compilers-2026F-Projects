package impl.optimization;

import impl.ir.IRBasicBlock;
import impl.ir.IRFunction;
import impl.ir.IRInstruction;
import impl.ir.IRInstruction.Compare;
import impl.ir.IRInstruction.Opcode;
import impl.ir.IRInstruction.Predicate;
import impl.ir.IRModule;
import impl.ir.IRType;
import impl.ir.IRValue;

import java.util.ArrayList;
import java.util.List;

public final class ArithmeticOptimization implements OptimizationPass {

    @Override
    public boolean run(IRModule module) {
        boolean changedAny = false;
        boolean changed;
        do {
            changed = false;
            for (IRFunction fn : module.functions()) {
                if (fn.isDeclaration())
                    continue;
                for (IRBasicBlock block : fn.blocks()) {
                    if (optimizeBlock(fn, block, module))
                        changed = true;
                }
            }
            changedAny |= changed;
        } while (changed);
        return changedAny;
    }

    private boolean optimizeBlock(IRFunction fn, IRBasicBlock block, IRModule module) {
        boolean changed = false;
        for (IRInstruction ins : List.copyOf(block.instructions())) {
            if (ins.parent() != block)
                continue; // 本轮已被前面改写删除
            if (!isCandidate(ins))
                continue;

            if (applySingle(fn, block, ins, module)) {
                changed = true;
                continue;
            }
            if (applyMultiUnion(fn, block, ins))
                changed = true;
        }
        return changed;
    }

    private boolean isCandidate(IRInstruction ins) {
        if (ins.result() == null)
            return false;
        return switch (ins.opcode()) {
            case ADD, SUB, MUL, SDIV, SREM, ICMP -> true;
            default -> false;
        };
    }

    // ------------------------------------------------------------------
    // 单条指令的常量折叠 / 代数化简 / 强度削弱
    // ------------------------------------------------------------------

    private boolean applySingle(IRFunction fn, IRBasicBlock block,
            IRInstruction ins, IRModule module) {
        if (ins.result() == null || ins.operands().size() != 2)
            return false;
        IRValue lhs = ins.operands().get(0);
        IRValue rhs = ins.operands().get(1);
        Integer lc = intConst(lhs);
        Integer rc = intConst(rhs);

        switch (ins.opcode()) {
            case ADD -> {
                if (lc != null && rc != null)
                    return replaceByConstant(fn, block, ins, lc + rc);
                if (lc != null && lc == 0)
                    return replaceByValue(fn, block, ins, rhs);
                if (rc != null && rc == 0)
                    return replaceByValue(fn, block, ins, lhs);
            }
            case SUB -> {
                if (lc != null && rc != null)
                    return replaceByConstant(fn, block, ins, lc - rc);
                if (rc != null && rc == 0)
                    return replaceByValue(fn, block, ins, lhs);
            }
            case MUL -> {
                if (lc != null && rc != null)
                    return replaceByConstant(fn, block, ins, lc * rc);
                if ((lc != null && lc == 0) || (rc != null && rc == 0))
                    return replaceByConstant(fn, block, ins, 0);
                if (lc != null && lc == 1)
                    return replaceByValue(fn, block, ins, rhs);
                if (rc != null && rc == 1)
                    return replaceByValue(fn, block, ins, lhs);
                if (lc != null)
                    return foldMulByConstant(fn, block, ins, rhs, lc, module);
                if (rc != null)
                    return foldMulByConstant(fn, block, ins, lhs, rc, module);
            }
            case SDIV -> {
                if (lc != null && rc != null) {
                    if (rc == 0 || (lc == Integer.MIN_VALUE && rc == -1))
                        return false;
                    return replaceByConstant(fn, block, ins, lc / rc);
                }
                if (lc != null && lc == 0)
                    return replaceByConstant(fn, block, ins, 0);
                if (rc == null)
                    return false;
                if (rc == 1)
                    return replaceByValue(fn, block, ins, lhs);
                return foldDivByConstant(fn, block, ins, lhs, rc, module);
            }
            case SREM -> {
                if (lc != null && rc != null) {
                    if (rc == 0 || (lc == Integer.MIN_VALUE && rc == -1))
                        return false;
                    return replaceByConstant(fn, block, ins, lc % rc);
                }
                if (rc != null)
                    return foldRemByConstant(fn, block, ins, lhs, rc, module);
            }
            case ICMP -> {
                if (lc != null && rc != null) {
                    boolean result = evalPredicate(((Compare) ins).predicate(), lc, rc);
                    return replaceByValue(fn, block, ins, IRValue.Constant.i1(result));
                }
            }
            default -> {
            }
        }
        return false;
    }

    /** 乘法常量 c = odd * 2^shift 的强度削弱。 */
    private boolean foldMulByConstant(IRFunction fn, IRBasicBlock block,
            IRInstruction ins, IRValue other, int c,
            IRModule module) {
        if (c == 0)
            return false; // 调用方已处理
        int[] f = kTimesPowerOfTwo(c);
        int shift = f[0];
        int odd = f[1];
        if (shift < 0)
            return false;

        if (shift == 0) {
            if (odd == -1) { // x * -1 -> 0 - x
                return replaceByInstructions(fn, block, ins, List.of(
                        IRInstruction.binary(Opcode.SUB, ins.result(),
                                IRValue.Constant.i32(0), other)));
            }
            return false; // 奇数倍且非 -1，暂不改
        }
        if (odd == 1) { // x * 2^shift -> x << shift
            return replaceByInstructions(fn, block, ins, List.of(
                    IRInstruction.binary(Opcode.SHL, ins.result(), other,
                            IRValue.Constant.i32(shift))));
        }
        // x * (odd * 2^shift) -> (x * odd) << shift
        IRValue.Local prod = module.newTemp(IRType.Primitive.I32);
        return replaceByInstructions(fn, block, ins, List.of(
                IRInstruction.binary(Opcode.MUL, prod, other, IRValue.Constant.i32(odd)),
                IRInstruction.binary(Opcode.SHL, ins.result(), prod,
                        IRValue.Constant.i32(shift))));
    }

    /** 除法常量 c = ±d：d==1、2 的幂、以及魔法数三条路径。 */
    private boolean foldDivByConstant(IRFunction fn, IRBasicBlock block,
            IRInstruction ins, IRValue lhs, int c,
            IRModule module) {
        if (c == 0 || c == Integer.MIN_VALUE)
            return false;
        boolean negative = c < 0;
        int d = Math.abs(c);
        if (d == 1) { // c == -1；c==1 已被调用方处理
            if (!negative)
                return false;
            return replaceByInstructions(fn, block, ins, List.of(
                    IRInstruction.binary(Opcode.SUB, ins.result(),
                            IRValue.Constant.i32(0), lhs)));
        }

        List<IRInstruction> news = new ArrayList<>();
        IRValue.Local q = negative ? module.newTemp(IRType.Primitive.I32)
                : ins.result();

        if ((d & (d - 1)) == 0) { // 2 的幂
            emitSignedDivPow2(news, q, lhs,
                    Integer.numberOfTrailingZeros(d), module);
        } else {
            if (d > (1 << 30))
                return false; // 保证 (1L << (32+l)) 不溢出
            emitSignedDivMagic(news, q, lhs, d, module);
        }

        if (negative) { // x / -d = -(x / d)
            news.add(IRInstruction.binary(Opcode.SUB, ins.result(),
                    IRValue.Constant.i32(0), q));
        }
        return replaceByInstructions(fn, block, ins, news);
    }

    /** srem 常量 c：r = x - trunc(x / |c|) * |c|（余数符号跟随被除数）。 */
    private boolean foldRemByConstant(IRFunction fn, IRBasicBlock block,
            IRInstruction ins, IRValue lhs, int c,
            IRModule module) {
        if (c == 0 || c == Integer.MIN_VALUE)
            return false;
        int d = Math.abs(c);
        if (d == 1)
            return replaceByConstant(fn, block, ins, 0);

        List<IRInstruction> news = new ArrayList<>();
        IRValue.Local q = module.newTemp(IRType.Primitive.I32);
        if ((d & (d - 1)) == 0) {
            emitSignedDivPow2(news, q, lhs,
                    Integer.numberOfTrailingZeros(d), module);
        } else {
            if (d > (1 << 30))
                return false;
            emitSignedDivMagic(news, q, lhs, d, module);
        }
        IRValue.Local qd = module.newTemp(IRType.Primitive.I32);
        news.add(IRInstruction.binary(Opcode.MUL, qd, q, IRValue.Constant.i32(d)));
        news.add(IRInstruction.binary(Opcode.SUB, ins.result(), lhs, qd));
        return replaceByInstructions(fn, block, ins, news);
    }

    /** 生成 trunc(x / 2^k)，最后一条结果写入 target。 */
    private void emitSignedDivPow2(List<IRInstruction> out, IRValue.Local target,
            IRValue x, int k, IRModule module) {
        IRValue.Local sign = module.newTemp(IRType.Primitive.I32);
        IRValue.Local bias = module.newTemp(IRType.Primitive.I32);
        IRValue.Local fixed = module.newTemp(IRType.Primitive.I32);
        out.add(IRInstruction.binary(Opcode.ASHR, sign, x, IRValue.Constant.i32(31)));
        out.add(IRInstruction.binary(Opcode.AND, bias, sign,
                IRValue.Constant.i32((1 << k) - 1)));
        out.add(IRInstruction.binary(Opcode.ADD, fixed, x, bias));
        out.add(IRInstruction.binary(Opcode.ASHR, target, fixed, IRValue.Constant.i32(k)));
    }

    /** 用魔法数生成 x / d（d>1、非 2 的幂、d≤2^30），最后一条写入 target。 */
    private void emitSignedDivMagic(List<IRInstruction> out, IRValue.Local target,
            IRValue x, int d, IRModule module) {
        int l = 32 - Integer.numberOfLeadingZeros(d - 1); // ceil(log2 d)
        long m = ((1L << (32 + l)) / d) + 1 - (1L << 32); // 0 <= m < 2^32

        IRValue.Local sign = module.newTemp(IRType.Primitive.I32);
        out.add(IRInstruction.binary(Opcode.ASHR, sign, x, IRValue.Constant.i32(31)));

        IRValue.Local xored = module.newTemp(IRType.Primitive.I32);
        out.add(IRInstruction.binary(Opcode.XOR, xored, x, sign));

        IRValue.Local abs = module.newTemp(IRType.Primitive.I32);
        out.add(IRInstruction.binary(Opcode.SUB, abs, xored, sign));

        IRValue.Local n64 = module.newTemp(IRType.Primitive.I64);
        out.add(IRInstruction.zext(n64, abs));

        IRValue.Local prod = module.newTemp(IRType.Primitive.I64);
        out.add(IRInstruction.binary(Opcode.MUL, prod, n64, i64(m)));

        IRValue.Local hi = module.newTemp(IRType.Primitive.I64);
        out.add(IRInstruction.binary(Opcode.LSHR, hi, prod, i64(32)));

        IRValue.Local sum = module.newTemp(IRType.Primitive.I64);
        out.add(IRInstruction.binary(Opcode.ADD, sum, n64, hi));

        IRValue.Local q64 = module.newTemp(IRType.Primitive.I64);
        out.add(IRInstruction.binary(Opcode.LSHR, q64, sum, i64(l)));

        IRValue.Local qabs = module.newTemp(IRType.Primitive.I32);
        out.add(IRInstruction.trunc(qabs, q64));

        IRValue.Local q1 = module.newTemp(IRType.Primitive.I32);
        out.add(IRInstruction.binary(Opcode.XOR, q1, qabs, sign));

        out.add(IRInstruction.binary(Opcode.SUB, target, q1, sign));
    }

    private static IRValue.Constant i64(long v) {
        return new IRValue.Constant(IRType.Primitive.I64, Long.toString(v));
    }
    // ------------------------------------------------------------------
    // 多指令联合模式（def-use 链式匹配）
    // ------------------------------------------------------------------

    private boolean applyMultiUnion(IRFunction fn, IRBasicBlock block,
            IRInstruction outer) {
        return foldArithmeticChain(fn, block, outer)
                || simplifiyBoolChain(fn, block, outer);
    }

    /**
     * 连续常量算术链合并：
     * (a + c1) + c2 -> a + (c1 + c2)
     * (a - c1) + c2 -> a + (c2 - c1)
     * (a + c1) - c2 -> a + (c1 - c2)
     * (a - c1) - c2 -> a - (c1 + c2)
     * (a * c1) * c2 -> a * (c1 * c2)
     */
    private boolean foldArithmeticChain(IRFunction fn, IRBasicBlock block,
            IRInstruction root) {
        if (root.result() == null || root.operands().size() != 2)
            return false;
        if (!IRType.Primitive.I32.equals(root.result().type()))
            return false;

        Opcode rop = root.opcode();
        if (rop != Opcode.ADD && rop != Opcode.SUB && rop != Opcode.MUL)
            return false;

        IRValue lhs = root.operands().get(0);
        IRValue rhs = root.operands().get(1);
        Integer lc = intConst(lhs);
        Integer rc = intConst(rhs);
        if (lc != null && rc != null)
            return false; // 双常量交给 applySingle
        if (lc == null && rc == null)
            return false; // 根没有常量侧
        if (rop == Opcode.SUB && lc != null)
            return false; // c - chain 不处理

        boolean outerConstOnRight = rc != null;
        int outerConst = outerConstOnRight ? rc : lc;
        IRValue chainValue = outerConstOnRight ? lhs : rhs;

        IRInstruction inner = defInBlock(fn, block, chainValue);
        if (inner == null || inner.result() == null || inner.operands().size() != 2)
            return false;
        Opcode iop = inner.opcode();
        if (iop != Opcode.ADD && iop != Opcode.SUB && iop != Opcode.MUL)
            return false;

        IRValue il = inner.operands().get(0);
        IRValue ir = inner.operands().get(1);
        Integer iLc = intConst(il);
        Integer iRc = intConst(ir);
        if (iLc != null && iRc != null)
            return false; // 内层双常量交给 applySingle
        if (iLc == null && iRc == null)
            return false; // 内层没有常量侧

        IRValue base;
        int innerConst;
        if (iRc != null) {
            base = il;
            innerConst = iRc;
        } else {
            if (iop == Opcode.SUB)
                return false; // c - base 无法表示成 base ± c
            base = ir;
            innerConst = iLc;
        }
        if (!base.type().equals(root.result().type()))
            return false;

        Opcode resultOp;
        int fused;
        if (rop == Opcode.MUL) {
            if (iop != Opcode.MUL)
                return false;
            resultOp = Opcode.MUL;
            fused = innerConst * outerConst; // int 回绕 = 模 2^32
        } else {
            if (iop == Opcode.MUL)
                return false;
            int innerSigned = (iop == Opcode.ADD) ? innerConst : -innerConst;
            fused = (rop == Opcode.ADD) ? innerSigned + outerConst
                    : innerSigned - outerConst;
            resultOp = Opcode.ADD;
        }

        boolean changed;
        if (resultOp == Opcode.ADD && fused == 0) {
            changed = replaceByValue(fn, block, root, base);
        } else if (resultOp == Opcode.MUL && fused == 0) {
            changed = replaceByConstant(fn, block, root, 0);
        } else if (resultOp == Opcode.MUL && fused == 1) {
            changed = replaceByValue(fn, block, root, base);
        } else {
            changed = replaceByInstructions(fn, block, root, List.of(
                    IRInstruction.binary(resultOp, root.result(), base,
                            IRValue.Constant.i32(fused))));
        }

        if (changed && fn.usersOf(inner.result()).isEmpty())
            block.remove(inner);
        return changed;
    }

    // 布尔链简化
    private boolean simplifiyBoolChain(IRFunction fn, IRBasicBlock block,
            IRInstruction outer) {
        if (!(outer instanceof Compare cmp))
            return false;
        if (cmp.predicate() != Predicate.NE)
            return false;
        if (!(cmp.operands().get(0) instanceof IRValue.Local z))
            return false;
        Integer zero = intConst(cmp.operands().get(1));
        if (zero == null || zero != 0)
            return false;

        IRInstruction zext = fn.definitionOf(z);
        if (zext == null || zext.parent() != block
                || zext.opcode() != Opcode.ZEXT)
            return false;
        IRValue inner = zext.operands().get(0);
        if (!IRType.Primitive.I1.equals(inner.type()))
            return false;

        IRInstruction idef = (inner instanceof IRValue.Local l)
                ? fn.definitionOf(l)
                : null;
        if (idef == null || idef.parent() != block
                || idef.opcode() != Opcode.ICMP)
            return false;

        fn.replaceUses(cmp.result(), inner);
        block.remove(cmp);
        if (fn.usersOf(z).isEmpty())
            block.remove(zext);
        return true;
    }

    // ------------------------------------------------------------------
    // 改写助手
    // ------------------------------------------------------------------

    private boolean replaceByValue(IRFunction fn, IRBasicBlock block,
            IRInstruction ins, IRValue value) {
        if (!value.type().equals(ins.result().type()))
            return false;
        fn.replaceUses(ins.result(), value);
        block.remove(ins);
        return true;
    }

    private boolean replaceByConstant(IRFunction fn, IRBasicBlock block,
            IRInstruction ins, int value) {
        return replaceByValue(fn, block, ins, IRValue.Constant.i32(value));
    }

    private boolean replaceByInstructions(IRFunction fn, IRBasicBlock block,
            IRInstruction ins,
            List<IRInstruction> replacements) {
        int index = block.instructions().indexOf(ins);
        if (index < 0)
            return false;
        block.remove(ins);
        for (int i = 0; i < replacements.size(); i++) {
            block.insert(index + i, replacements.get(i));
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static IRInstruction defInBlock(IRFunction fn, IRBasicBlock block, IRValue v) {
        if (!(v instanceof IRValue.Local))
            return null;
        IRInstruction d = fn.definitionOf(v);
        return (d != null && d.parent() == block) ? d : null;
    }

    private static Integer intConst(IRValue v) {
        if (v instanceof IRValue.Constant c
                && IRType.Primitive.I32.equals(c.type())) {
            try {
                return Integer.parseInt(c.literal());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean evalPredicate(Predicate p, int a, int b) {
        return switch (p) {
            case EQ -> a == b;
            case NE -> a != b;
            case SLT -> a < b;
            case SLE -> a <= b;
            case SGT -> a > b;
            case SGE -> a >= b;
        };
    }

    /**
     * n = odd * 2^shift（32 位意义下），对负数也成立。
     * 返回 { shift, odd }；n == 0 返回 {-1, -1}。
     */
    private static int[] kTimesPowerOfTwo(int n) {
        if (n == 0)
            return new int[] { -1, -1 };
        int shift = Integer.numberOfTrailingZeros(n);
        int odd = n >> shift; // 算术右移，负数同样成立
        return new int[] { shift, odd };
    }
}