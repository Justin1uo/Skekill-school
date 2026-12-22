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
            + "c.teacher AS teacher, c.credit AS credit, cc.category_code AS categoryCode, "
            + "c.description AS description, c.tags AS tags "
            + "FROM course c LEFT JOIN course_category cc ON cc.course_id = c.id "
            + "WHERE c.status = 1 "
            + "AND (LOCATE(#{q}, c.name) > 0 OR LOCATE(#{q}, c.course_code) > 0) "
            + "ORDER BY CASE WHEN c.name = #{q} OR c.course_code = #{q} THEN 0 ELSE 1 END, c.id "
            + "LIMIT 5")
    List<Map<String, Object>> searchCourses(@Param("q") String q);

    // ==================== M3 规划/校验只读查询（仍只有 SELECT） ====================

    /**
     * 课程全量目录（含关闭课程，由调用方按 status 过滤/展示）+ 类别 + 语义信息。
     * ★ 为什么不像搜索那样只查 status=1：退选影响/对比需要展示历史上已选但现已关闭的课程；
     *   候选/求解器则在同一份目录上过滤 status=1，口径统一。
     */
    @Select("SELECT c.id AS courseId, c.course_code AS courseCode, c.name AS name, c.teacher AS teacher, "
            + "c.credit AS credit, c.capacity AS capacity, c.status AS status, "
            + "c.description AS description, c.tags AS tags, "
            + "cc.category_code AS categoryCode, cc.category_name AS categoryName "
            + "FROM course c LEFT JOIN course_category cc ON cc.course_id = c.id "
            + "ORDER BY c.id")
    List<Map<String, Object>> selectCourseCatalog();

    /** 全部课程时段（一次取回，按课程分组；50 门课规模无需分页） */
    @Select("SELECT course_id AS courseId, day_of_week AS dayOfWeek, start_period AS startPeriod, "
            + "end_period AS endPeriod FROM course_schedule "
            + "ORDER BY course_id, day_of_week, start_period, end_period")
    List<Map<String, Object>> selectAllCourseSchedules();

    /** 该生已修通过的课程 ID（去重）——语义同 CreditProgressCalculator：pass_status=1 */
    @Select("SELECT DISTINCT course_id FROM student_credit_progress "
            + "WHERE student_id = #{studentId} AND pass_status = 1 ORDER BY course_id")
    List<Long> selectPassedCourseIds(@Param("studentId") long studentId);

    /** 该生本学期已选（status=1）课程 ID */
    @Select("SELECT course_id FROM selection WHERE student_id = #{studentId} AND status = 1 ORDER BY course_id")
    List<Long> selectActiveCourseIds(@Param("studentId") long studentId);

    /** 本学期已选学分按类别汇总（退选影响分析用；与 sumCredits 总额口径一致） */
    @Select("SELECT COALESCE(cc.category_code, 'UNKNOWN') AS categoryCode, COALESCE(SUM(c.credit), 0) AS credits "
            + "FROM selection s JOIN course c ON c.id = s.course_id "
            + "LEFT JOIN course_category cc ON cc.course_id = s.course_id "
            + "WHERE s.student_id = #{studentId} AND s.status = 1 "
            + "GROUP BY cc.category_code")
    List<Map<String, Object>> selectSelectedCreditsByCategory(@Param("studentId") long studentId);

    /** 本学期已选课程的时段（带 courseId/名称，供对比/替代/退选影响计算冲突与释放） */
    @Select("SELECT s.course_id AS courseId, c.name AS courseName, "
            + "sc.day_of_week AS dayOfWeek, sc.start_period AS startPeriod, sc.end_period AS endPeriod "
            + "FROM selection s JOIN course c ON c.id = s.course_id "
            + "JOIN course_schedule sc ON sc.course_id = s.course_id "
            + "WHERE s.student_id = #{studentId} AND s.status = 1")
    List<Map<String, Object>> selectStudentOccupiedSlotRows(@Param("studentId") long studentId);
}
