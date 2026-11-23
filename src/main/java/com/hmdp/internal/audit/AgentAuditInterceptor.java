package com.hmdp.internal.audit;

import com.hmdp.entity.AgentToolAudit;
import com.hmdp.internal.auth.InternalPrincipal;
import com.hmdp.mq.support.TraceContext;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * 工具审计拦截器（M3-07）。
 *
 * 顺序在 scope 校验之前注册，确保“被 scope 拒绝的调用”也会落审计。
 */
public class AgentAuditInterceptor implements HandlerInterceptor {

    private static final String START_ATTR = AgentAuditInterceptor.class.getName() + ".start";

    private final AgentAuditService auditService;
    private final AuditArgsSummarizer summarizer;
    private final ToolNameResolver toolNameResolver;

    public AgentAuditInterceptor(AgentAuditService auditService,
                                 AuditArgsSummarizer summarizer,
                                 ToolNameResolver toolNameResolver) {
        this.auditService = auditService;
        this.summarizer = summarizer;
        this.toolNameResolver = toolNameResolver;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.setAttribute(START_ATTR, System.currentTimeMillis());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        InternalPrincipal principal = InternalPrincipal.from(request);
        if (principal == null) {
            // 鉴权在 filter 阶段失败的请求不会进入这里；能到这里说明身份可用
            return;
        }
        Object start = request.getAttribute(START_ATTR);
        long latency = start instanceof Long ? System.currentTimeMillis() - (Long) start : -1;
        String resultCode = request.getAttribute(AuditAttributes.RESULT_CODE) instanceof String
                ? (String) request.getAttribute(AuditAttributes.RESULT_CODE) : null;
        if (resultCode == null) {
            resultCode = response.getStatus() < 400 ? "OK" : "HTTP_" + response.getStatus();
        }

        AgentToolAudit audit = new AgentToolAudit()
                .setTraceId(TraceContext.currentTraceId())
                .setUserId(principal.getUserId())
                .setSessionId(principal.getSessionId())
                .setTool(toolNameResolver.resolve(request.getRequestURI(), request.getMethod()))
                .setHttpMethod(request.getMethod())
                .setPath(request.getRequestURI())
                .setArgsSummary(summarizer.summarize(request))
                .setResultCode(resultCode)
                .setHttpStatus(response.getStatus())
                .setLatencyMs((int) Math.max(0, latency))
                .setActionId(request.getAttribute(AuditAttributes.ACTION_ID) instanceof String
                        ? (String) request.getAttribute(AuditAttributes.ACTION_ID) : null);
        auditService.record(audit);
    }
}
