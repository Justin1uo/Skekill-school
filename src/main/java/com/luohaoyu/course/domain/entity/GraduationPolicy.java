package com.luohaoyu.course.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 毕业要求规则（M1 数据底座）。
 *
 * 匹配键 = policy_version + grade + major，grade/major 允许 'ALL' 通配。
 * ★ 版本隔离：policy_version 不同一律不认（新方案不追溯老生），
 *   匹配不到由 PolicyMatcher 显式抛错，绝不拿"默认 150 分"之类的兜底值猜。
 *
 * category_code = TOTAL 时表示总学分要求；其余对应 course_category.category_code。
 */
@Data
@TableName("graduation_policy")
public class GraduationPolicy {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String policyVersion;

    /** 对齐 student.grade；ALL = 通用 */
    private String grade;

    /** 对齐 student.major；ALL = 通用 */
    private String major;

    /** 类别；TOTAL = 总学分伪类别 */
    private String categoryCode;

    private Integer requiredCredits;

    /** 规则来源说明；Demo 规则必须在此标注，回答引用时一并带出 */
    private String sourceNote;
}
