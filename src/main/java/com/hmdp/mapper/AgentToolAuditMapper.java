package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.AgentToolAudit;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface AgentToolAuditMapper extends BaseMapper<AgentToolAudit> {

    @Select("SELECT * FROM tb_agent_tool_audit WHERE trace_id = #{traceId} "
            + "ORDER BY created_at ASC LIMIT #{limit}")
    List<AgentToolAudit> findByTraceId(@Param("traceId") String traceId, @Param("limit") int limit);
}
