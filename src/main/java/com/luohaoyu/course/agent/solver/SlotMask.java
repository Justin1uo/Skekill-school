package com.luohaoyu.course.agent.solver;

import java.util.Collection;
import java.util.List;

/**
 * 84 位周时段位图（7 天 × 12 节）：bit(day, period) = (day-1)*12 + (period-1)。
 *
 * ★ 为什么用位图而不是 Set&lt;String&gt;/List 求交：
 *   求解器在回溯的每个节点都要做冲突判断，位图求交是两条 CPU 指令（lo/hi 各一次 &），
 *   无装箱、无哈希、无额外分配；这就是 50 门候选 × 5 万节点预算能跑得动的基础。
 *   仅 84 位，用两个 long 足够（不需要 BitSet 对象，避免可变状态传出）。
 */
public record SlotMask(long lo, long hi) {

    public static final int DAYS = 7;
    public static final int PERIODS = 12;
    public static final int TOTAL_BITS = DAYS * PERIODS;
    public static final SlotMask EMPTY = new SlotMask(0L, 0L);

    /** 单段时段 → 位图（区间内每个离散节次占一位） */
    public static SlotMask of(TimeSlot slot) {
        long lo = 0L;
        long hi = 0L;
        for (int p = slot.startPeriod(); p <= slot.endPeriod(); p++) {
            int bit = (slot.dayOfWeek() - 1) * PERIODS + (p - 1);
            if (bit < 64) {
                lo |= 1L << bit;
            } else {
                hi |= 1L << (bit - 64);
            }
        }
        return new SlotMask(lo, hi);
    }

    public static SlotMask from(Collection<TimeSlot> slots) {
        if (slots == null || slots.isEmpty()) {
            return EMPTY;
        }
        long lo = 0L;
        long hi = 0L;
        for (TimeSlot s : slots) {
            SlotMask m = of(s);
            lo |= m.lo;
            hi |= m.hi;
        }
        return new SlotMask(lo, hi);
    }

    public boolean conflicts(SlotMask other) {
        return (lo & other.lo) != 0L || (hi & other.hi) != 0L;
    }

    public SlotMask union(SlotMask other) {
        return new SlotMask(lo | other.lo, hi | other.hi);
    }

    public boolean isEmpty() {
        return lo == 0L && hi == 0L;
    }

    /** 调度/单元格索引集合（仅展示与测试用，热路径不要调用） */
    public List<Integer> bitIndexes() {
        List<Integer> out = new java.util.ArrayList<>();
        long l = lo;
        while (l != 0L) {
            int b = Long.numberOfTrailingZeros(l);
            out.add(b);
            l &= l - 1;
        }
        long h = hi;
        while (h != 0L) {
            int b = Long.numberOfTrailingZeros(h);
            out.add(64 + b);
            h &= h - 1;
        }
        return out;
    }
}
