package com.hmdp.internal.audit;

import com.hmdp.dto.Result;
import com.hmdp.mapper.AgentToolAuditMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 按 traceId 查工具审计（M3-07）。
 * 走现有 /admin/** 的 AdminAuthInterceptor，仅本地管理端可用。
 */
@RestController
@RequestMapping("/admin/agent-audit")
public class AdminAgentAuditController {

    @Resource
    private AgentToolAuditMapper auditMapper;

    @GetMapping
    public Result byTrace(@RequestParam("traceId") String traceId,
                          @RequestParam(value = "limit", defaultValue = "50") int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return Result.ok(auditMapper.findByTraceId(traceId, safeLimit));
    }
}
