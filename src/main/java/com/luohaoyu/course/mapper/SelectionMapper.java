package com.luohaoyu.course.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.luohaoyu.course.domain.entity.Course;
import com.luohaoyu.course.domain.entity.Selection;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

@Mapper
public interface SelectionMapper extends BaseMapper<Selection> {

    /** 我的课表：selection 联 course（/api/selection/mine 用，Stage 1） */
    @Select("SELECT c.* FROM selection s JOIN course c ON c.id = s.course_id "
            + "WHERE s.student_id = #{studentId} AND s.status = 1")
    List<Course> selectMyCourses(@Param("studentId") Long studentId);

    /**
     * /api/courses 用：一次 group by 统计每门课的真实在读人数（避免逐课 count 的 N+1）。
     * ★ selected_count 列由 MQ 消费端异步累加；本查询走 selection 表是对账口径，不用于名额判定。
     */
    @Select("SELECT course_id AS courseId, COUNT(*) AS cnt FROM selection WHERE status = 1 GROUP BY course_id")
    List<Map<String, Object>> countSelectedGroupByCourse();

    /** 预热用（Stage 2）：全部有效选课行 */
    @Select("SELECT student_id AS studentId, course_id AS courseId FROM selection WHERE status = 1")
    List<Map<String, Object>> selectActiveSelections();

    /**
     * 预热用（Stage 2）：选课行 × 时段行，一次取回"学生已占哪些离散点位"。
     */
    @Select("SELECT s.student_id AS studentId, sc.day_of_week AS dayOfWeek, "
            + "sc.start_period AS startPeriod, sc.end_period AS endPeriod, c.credit AS credit "
            + "FROM selection s "
            + "JOIN course_schedule sc ON sc.course_id = s.course_id "
            + "JOIN course c ON c.id = s.course_id WHERE s.status = 1")
    List<Map<String, Object>> selectSelectionScheduleRows();

    // ==================== Stage 3：冲突检测 / 学分校验 / 幂等落库 ====================

    /**
     * ★ 冲突检测数据源选 DB 而不是 Redis student:sched：
     *   蓝图 Day 4 明确裁决——方案 B 主实现的时段数据以 DB 为准，
     *   Redis 的 student:sched 是方案 A（全原子 Lua）专用，周六对比实验才用。
     *   混用两套数据源会让"主实现"和"实验组"失去对照意义。
     *
     * 三表联查（selection → course_schedule）：只返回该生已选课程的时段区间，
     * 在 Java 侧展开成离散点位与目标课程求交，避免用 SQL 做区间重叠判断（复杂且难索引）。
     */
    /**
     * ★ 为什么排除 course_id = #{courseId}（易错点，2026-12-15 实测踩到）：
     *   同一门课重复提交时，该生已选的这条记录会把自己的时段算成"冲突"→ 误报 1004，
     *   而正确语义是 1003 重复选课（由 Lua SISMEMBER 判重）。
     *   冲突检测的职责是"与其他课程时段冲突"，判重是 Lua 的职责，两者不能混。
     */
    @Select("SELECT sc.day_of_week AS dayOfWeek, sc.start_period AS startPeriod, sc.end_period AS endPeriod "
            + "FROM selection s JOIN course_schedule sc ON sc.course_id = s.course_id "
            + "WHERE s.student_id = #{studentId} AND s.status = 1 AND s.course_id != #{courseId}")
    List<Map<String, Object>> selectOccupiedSlots(@Param("studentId") Long studentId,
                                                   @Param("courseId") Long courseId);

    /** 目标课程时段（在锁内读，与写入同事务快照） */
    @Select("SELECT day_of_week AS dayOfWeek, start_period AS startPeriod, end_period AS endPeriod "
            + "FROM course_schedule WHERE course_id = #{courseId}")
    List<Map<String, Object>> selectCourseSlots(@Param("courseId") Long courseId);

    /**
     * 该生当前已选学分：SUM(course.credit)。
     * ★ 为什么不用 course.selected_count 之类的缓存列：学分是学生维度，
     *   必须按 student_id 聚合，缓存粒度不匹配；且这个值只在学生锁内读，DB 走 idx_student。
     */
    @Select("SELECT COALESCE(SUM(c.credit), 0) FROM selection s JOIN course c ON c.id = s.course_id "
            + "WHERE s.student_id = #{studentId} AND s.status = 1")
    Integer sumCredits(@Param("studentId") Long studentId);

    @Select("SELECT max_credit FROM student WHERE id = #{studentId}")
    Integer selectMaxCredit(@Param("studentId") Long studentId);

    /**
     * ★ MQ 消费端幂等落库（蓝图 7.5）：
     *   INSERT ... ON DUPLICATE KEY UPDATE status=1 —— 靠 uk_student_course 唯一索引，
     *   重复投递同一条消息不会产生第二行（UPDATE 命中已有行，status 保持 1）。
     *   ★ 为什么不用 MyBatis-Plus 的 insert：它遇到重复键直接抛 DuplicateKeyException，
     *     在 MQ 消费端会被当成"消费失败"→ 无限重试 → 死信，而实际上这是正常的重复消息。
     *   ★ 为什么 ID 由消息带入：消费端先拿到 ID 再插入，不依赖数据库自增回写；
     *     且同一条消息重投时 ID 不变，upsert 语义稳定。
     */
    @Update("INSERT INTO selection (id, student_id, course_id, status, created_at) "
            + "VALUES (#{selectionId}, #{studentId}, #{courseId}, 1, NOW()) "
            + "ON DUPLICATE KEY UPDATE status = 1")
    int upsertSelection(@Param("selectionId") Long selectionId,
                        @Param("studentId") Long studentId,
                        @Param("courseId") Long courseId);

    /** 对账用：统计某课有效选课数（压测核对超卖） */
    @Select("SELECT COUNT(*) FROM selection WHERE course_id = #{courseId} AND status = 1")
    Long countByCourse(@Param("courseId") Long courseId);
}
