package com.hmdp.internal.audit;

import com.hmdp.entity.AgentToolAudit;
import com.hmdp.mapper.AgentToolAuditMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.AgentAuditEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.support.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;

/**
 * 工具审计（M3-07）：每次调用先落库，再异步发 AGENT_AUDIT 事件。
 *
 * 落库失败只记错误日志，不影响业务响应；MQ 失败也只记录，
 * 因为表已经是事实来源，事件用于后续观测/画像，不是唯一证据。
 */
@Slf4j
@Service
public class AgentAuditService {

    @Resource
    private AgentToolAuditMapper auditMapper;

    @Resource
    private MessageProducer producer;

    public void record(AgentToolAudit audit) {
        audit.setCreatedAt(LocalDateTime.now());
        try {
            auditMapper.insert(audit);
        } catch (RuntimeException e) {
            log.error("工具审计落库失败 traceId={} tool={}", audit.getTraceId(), audit.getTool(), e);
        }
        publish(audit);
    }

    private void publish(AgentToolAudit audit) {
        try {
            AgentAuditEvent payload = new AgentAuditEvent(
                    audit.getTraceId(), audit.getUserId(), audit.getSessionId(), audit.getTool(),
                    audit.getHttpMethod(), audit.getPath(), audit.getArgsSummary(),
                    audit.getResultCode(), audit.getHttpStatus(), audit.getLatencyMs(), audit.getActionId());
            EventEnvelope<AgentAuditEvent> event = EventEnvelope.of(
                    EventType.AGENT_AUDIT, "hmdp-internal-api", audit.getUserId(), payload,
                    audit.getTraceId() == null ? TraceContext.currentTraceId() : audit.getTraceId());
            producer.sendAsync(MqConstants.Topics.AGENT_AUDIT, MqConstants.Tags.TOOL_CALL,
                    audit.getTraceId() + ":" + audit.getTool(), event)
                    .exceptionally(error -> {
                        log.warn("AGENT_AUDIT 事件发送失败 traceId={} tool={}",
                                audit.getTraceId(), audit.getTool(), error);
                        return null;
                    });
        } catch (RuntimeException e) {
            log.warn("AGENT_AUDIT 事件提交失败 traceId={} tool={}", audit.getTraceId(), audit.getTool(), e);
        }
    }
}
