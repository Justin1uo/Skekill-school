package com.luohaoyu.course.agent.solver;

/**
 * 单个上课时段区间：周几 + 起始节次 + 结束节次（1-12 节）。
 *
 * ★ 只表示"一段连续节次"，不做合并/校验业务规则；非法输入由数据侧保证（schema TINYINT + 生成器约束）。
 */
public record TimeSlot(int dayOfWeek, int startPeriod, int endPeriod) {

    public TimeSlot {
        if (dayOfWeek < 1 || dayOfWeek > 7) {
            throw new IllegalArgumentException("dayOfWeek must be 1..7: " + dayOfWeek);
        }
        if (startPeriod < 1 || endPeriod > 12 || startPeriod > endPeriod) {
            throw new IllegalArgumentException("invalid period range: " + startPeriod + "-" + endPeriod);
        }
    }

    /** 两段时间是否有重叠（仅同一天才可能冲突） */
    public boolean overlaps(TimeSlot other) {
        return dayOfWeek == other.dayOfWeek
                && startPeriod <= other.endPeriod
                && endPeriod >= other.startPeriod;
    }

    public boolean contains(int period) {
        return period >= startPeriod && period <= endPeriod;
    }
}
