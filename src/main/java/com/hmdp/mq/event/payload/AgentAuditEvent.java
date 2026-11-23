package com.hmdp.mq.event.payload;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Agent 工具调用审计事件（M3-07）；落库是事实来源，事件用于异步观测。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentAuditEvent {

    private String traceId;
    private Long userId;
    private String sessionId;
    private String tool;
    private String httpMethod;
    private String path;
    private String argsSummary;
    private String resultCode;
    private Integer httpStatus;
    private Integer latencyMs;
    private String actionId;
}
