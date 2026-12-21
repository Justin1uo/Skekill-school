package com.luohaoyu.course.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 已修课程记录（M1 数据底座）。
 *
 * ★ 和 selection 严格分开：selection = 本学期已选（未结课，不代表修完），
 *   本表 = 历史成绩。回答"已修多少分/差多少分"只认本表 pass_status=1 的记录，
 *   两条口径混算就是口径事故（单测 CreditProgressCalculatorTest 钉死）。
 *
 * 字段语义：
 * - pass_status：1 通过 / 0 未通过。挂科保留可见但不计学分。
 * - credit_earned：通过时等于课程学分；未通过为 0。冗余一列是为了
 *   汇总时不用每次 JOIN course，而且成绩口径（如免修折算）以记录为准。
 * - record_type：1 正常 / 2 重修 / 3 免修。同一课程可有多条（挂科+重修、刷分重修），
 *   去重按 (student_id, course_id) 在 CreditProgressCalculator 内做。
 */
@Data
@TableName("student_credit_progress")
public class StudentCreditProgress {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long studentId;

    private Long courseId;

    /** 如 2024-2025-1 */
    private String semester;

    /** 成绩；免修可为 NULL */
    private BigDecimal score;

    /** 1 通过 / 0 未通过 */
    private Integer passStatus;

    /** 通过时等于课程学分，未通过为 0 */
    private Integer creditEarned;

    /** 1 正常 / 2 重修 / 3 免修 */
    private Integer recordType;

    private LocalDateTime createdAt;
}
