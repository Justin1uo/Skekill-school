package com.luohaoyu.course.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * Agent 只读查询（M2）。只包含 SELECT，且全部参数化绑定——工具层永远拿不到拼接 SQL 的能力。
 *
 * ★ 为什么不复用 SelectionMapper/CourseMapper 的写相关方法：
 *   工具层只读纪律最好在"能看到的方法集合"上就隔离：本 Mapper 里没有一条写语句，
 *   预检/盘点无论怎么调都不可能产生写副作用。
 */
@Mapper
public interface AgentQueryMapper {

    @Select("SELECT COUNT(*) FROM selection WHERE student_id = #{studentId} AND course_id = #{courseId} AND status = 1")
    int countActiveSelection(@Param("studentId") long studentId, @Param("courseId") long courseId);

    @Select("SELECT COUNT(*) FROM student_credit_progress "
            + "WHERE student_id = #{studentId} AND course_id = #{courseId} AND pass_status = 1")
    int countPassedCourse(@Param("studentId") long studentId, @Param("courseId") long courseId);

    /**
     * 已选课程的时段（附带课程信息，用于预检冲突证据）：
     * 与写链路 selectOccupiedSlots 一样排除目标课程自身，避免把"重复选课"误报成时间冲突。
     */
    @Select("SELECT s.course_id AS courseId, c.name AS courseName, "
            + "sc.day_of_week AS dayOfWeek, sc.start_period AS startPeriod, sc.end_period AS endPeriod "
            + "FROM selection s "
            + "JOIN course c ON c.id = s.course_id "
            + "JOIN course_schedule sc ON sc.course_id = s.course_id "
            + "WHERE s.student_id = #{studentId} AND s.status = 1 AND s.course_id <> #{courseId}")
    List<Map<String, Object>> selectOccupiedSlotsWithCourse(@Param("studentId") long studentId,
                                                            @Param("courseId") long courseId);

    /**
     * 课程名/编号解析：LOCATE 做参数化子串匹配，避免 LIKE 通配符注入（%/_）语义；
     * 精确命中优先、id 升序兜底 → 同输入同顺序。
     */
    @Select("SELECT c.id AS courseId, c.course_code AS courseCode, c.name AS name, "
            + "c.teacher AS teacher, c.credit AS credit, cc.category_code AS categoryCode "
            + "FROM course c LEFT JOIN course_category cc ON cc.course_id = c.id "
            + "WHERE c.status = 1 "
            + "AND (LOCATE(#{q}, c.name) > 0 OR LOCATE(#{q}, c.course_code) > 0) "
            + "ORDER BY CASE WHEN c.name = #{q} OR c.course_code = #{q} THEN 0 ELSE 1 END, c.id "
            + "LIMIT 5")
    List<Map<String, Object>> searchCourses(@Param("q") String q);
}
