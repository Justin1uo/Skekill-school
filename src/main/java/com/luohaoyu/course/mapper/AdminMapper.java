package com.luohaoyu.course.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;

/**
 * 压测数据管理专用 Mapper（只有 /api/admin/* 用，业务代码禁止引用）。
 * 用 DELETE 而不是 TRUNCATE：TRUNCATE 是 DDL 会隐式提交，包不进 gen-data 的事务，
 * 中途失败会留下"清了半张表"的脏状态；DELETE 是 DML，可回滚。5000 行量级无性能问题。
 */
@Mapper
public interface AdminMapper {

    // M1 新增四张表：gen-data 重置时一并清空，否则残留旧政策/旧成绩会让固定种子"两次生成一致"失真
    @Delete("DELETE FROM student_credit_progress")
    int clearCreditProgress();

    @Delete("DELETE FROM course_category")
    int clearCourseCategory();

    @Delete("DELETE FROM graduation_policy")
    int clearGraduationPolicy();

    @Delete("DELETE FROM agent_audit_log")
    int clearAgentAuditLog();

    @Delete("DELETE FROM selection")
    int clearSelection();

    @Delete("DELETE FROM course_schedule")
    int clearCourseSchedule();

    @Delete("DELETE FROM course")
    int clearCourse();

    @Delete("DELETE FROM student")
    int clearStudent();
}
