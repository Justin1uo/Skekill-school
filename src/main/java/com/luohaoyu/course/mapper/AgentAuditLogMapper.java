package com.luohaoyu.course.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.luohaoyu.course.domain.entity.AgentAuditLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * 审计表 Mapper。M1 只提供基础 CRUD（建表阶段不接业务），写入入口在 M2 网关层。
 */
@Mapper
public interface AgentAuditLogMapper extends BaseMapper<AgentAuditLog> {
}
