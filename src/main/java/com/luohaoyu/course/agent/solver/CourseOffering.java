package com.luohaoyu.course.agent.solver;

import java.util.List;

/**
 * 可参与规划/校验的课程供给视图（只读快照，一次请求内不变）。
 *
 * ★ remaining 来自 Redis course:cap:* 的权威余量：
 *   - null  = 未预热（不可判定，候选过滤/校验按 1007 处理）；
 *   - <= 0  = 已满（1002）。
 * ★ description/tags 只是给 LLM 的语义线索，不参与任何硬约束计算。
 */
public record CourseOffering(
        long courseId,
        String courseCode,
        String name,
        String teacher,
        String categoryCode,
        String categoryName,
        int credit,
        int capacity,
        int status,
        String description,
        String tags,
        List<TimeSlot> schedules,
        Integer remaining,
        SlotMask slotMask) {

    public CourseOffering {
        schedules = schedules == null ? List.of() : List.copyOf(schedules);
        slotMask = slotMask == null ? SlotMask.EMPTY : slotMask;
        categoryCode = categoryCode == null ? "UNKNOWN" : categoryCode;
    }

    public boolean open() {
        return status == 1;
    }
}
