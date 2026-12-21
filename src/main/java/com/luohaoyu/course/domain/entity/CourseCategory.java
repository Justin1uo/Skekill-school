package com.luohaoyu.course.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 课程类别（M1 数据底座）。
 *
 * 主键就是 course_id（一门课一个主类别），所以用 IdType.INPUT 手动赋值，
 * 不走 assign_id 雪花——否则 MyBatis-Plus 会生成一个与 course.id 无关的新主键。
 */
@Data
@TableName("course_category")
public class CourseCategory {

    @TableId(type = IdType.INPUT)
    private Long courseId;

    /** MAJOR_REQUIRED / MAJOR_ELECTIVE / GENERAL / PUBLIC_ELECTIVE */
    private String categoryCode;

    private String categoryName;
}
