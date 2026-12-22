package com.luohaoyu.course.agent.solver;

/**
 * 学生当前已选课程占用的一个时段（带课程身份，供冲突证据/退选影响使用）。
 */
public record OccupiedSlot(long courseId, String courseName, TimeSlot slot) {
}
