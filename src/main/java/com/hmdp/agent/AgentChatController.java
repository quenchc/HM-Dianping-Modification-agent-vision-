package com.hmdp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.bff.AgentBffService;
import com.hmdp.agent.bff.AgentCallException;
import com.hmdp.agent.bff.AgentStreamEvent;
import com.hmdp.agent.dto.AgentChatRequest;
import com.hmdp.agent.dto.AgentMessageVO;
import com.hmdp.agent.dto.AgentPythonChatRequest;
import com.hmdp.agent.dto.AgentSessionVO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.AgentSession;
import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.support.TraceContext;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import javax.annotation.Resource;
import javax.validation.Valid;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Agent BFF 对话接口（M4-13/14）。
 *
 * 职责：JWT 用户上下文、会话归属、用户级限流、委托令牌签发、SSE 原样转发、
 * 结束后落库。不解析模型内容，不改写 Python 事件。
 */
@Slf4j
@RestController
@RequestMapping("/agent")
public class AgentChatController {

    private static final int RATE_LIMIT_PER_MINUTE = 20;
    private static final long SSE_TIMEOUT_MS = 5 * 60 * 1000L;
    private static final long DEDUPE_TTL_SECONDS = 300L;

    @Resource
    private AgentSessionService sessionService;

    @Resource
    private AgentBffService agentBffService;

    @Resource
    private DelegationTokenService delegationTokenService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Resource(name = "agentSseExecutor")
    private Executor agentSseExecutor;

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@Valid @RequestBody AgentChatRequest body) throws IOException {
        UserDTO user = requireUser();
        Long userId = user.getId();
        enforceRateLimit(userId);
        if (!agentBffService.isHealthy()) {
            throw new AgentUnavailableException("Agent 服务不可用，请稍后重试");
        }

        AgentSession session = sessionService.ensureSession(userId, body.getSessionId(), body.getMessage());
        String sessionId = session.getSessionId();
        String traceId = TraceContext.currentTraceId();
        String messageId = "m-" + Ulid.next();

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        DedupeHit duplicate = reserveClientMessage(userId, body.getClientMessageId(), messageId, sessionId);
        if (duplicate != null) {
            sendEvent(emitter, "meta", meta(traceId, duplicate.sessionId, duplicate.messageId));
            sendEvent(emitter, "done", done(duplicate.messageId, null, "duplicate"));
            emitter.complete();
            return emitter;
        }

        sessionService.saveMessage(sessionId, userId, "user", body.getMessage(), null, null, null);
        DelegationTokenService.IssuedToken issued = delegationTokenService.issue(
                userId, sessionId, Collections.singletonList(DelegationTokenService.SCOPE_READ));

        AgentPythonChatRequest request = new AgentPythonChatRequest();
        request.setUserId(userId);
        request.setSessionId(sessionId);
        request.setMessage(body.getMessage());
        request.setTraceId(traceId);
        request.setLocation(body.getLocation());
        request.setClientMessageId(body.getClientMessageId());
        request.setDelegationToken(issued.getToken());

        sendEvent(emitter, "meta", meta(traceId, sessionId, messageId));

        StringBuilder answer = new StringBuilder();
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicReference<Disposable> upstream = new AtomicReference<>();
        AtomicReference<JsonNode> usageRef = new AtomicReference<>();

        Runnable completeSuccess = () -> {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            disposeUpstream(upstream);
            String content = answer.toString();
            JsonNode usage = usageRef.get();
            agentSseExecutor.execute(() -> {
                try {
                    if (!content.isEmpty()) {
                        Integer tokenIn = usage != null && usage.has("input") ? usage.get("input").asInt() : null;
                        Integer tokenOut = usage != null && usage.has("output") ? usage.get("output").asInt() : null;
                        sessionService.saveAssistantMessage(
                                messageId, sessionId, userId, content, tokenIn, tokenOut);
                    }
                    sendEvent(emitter, "done", done(messageId, usage, "stop"));
                    emitter.complete();
                } catch (IOException e) {
                    emitter.completeWithError(e);
                } catch (RuntimeException e) {
                    log.error("保存助手消息失败 sessionId={} messageId={}", sessionId, messageId, e);
                    emitter.completeWithError(e);
                }
            });
        };

        Runnable completeFailure = () -> {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            disposeUpstream(upstream);
            String content = answer.toString();
            agentSseExecutor.execute(() -> {
                try {
                    if (!content.isEmpty()) {
                        sessionService.saveAssistantMessage(messageId, sessionId, userId, content, null, null);
                    }
                    emitter.complete();
                } catch (RuntimeException e) {
                    log.warn("保存部分回答失败 sessionId={}", sessionId, e);
                    emitter.completeWithError(e);
                }
            });
        };

        Disposable subscription = agentBffService
                .streamChat(userId, sessionId, issued, traceId, request)
                .subscribe(
                        event -> handleUpstream(event, emitter, answer, usageRef, completeSuccess, completeFailure),
                        error -> {
                            AgentCallException mapped = error instanceof AgentCallException
                                    ? (AgentCallException) error
                                    : new AgentCallException("AGENT_UNAVAILABLE", 503, true,
                                    "Agent 调用失败：" + error.getMessage(), error);
                            try {
                                sendEvent(emitter, "error", errorBody(
                                        mapped.getCode(), mapped.getMessage(), mapped.isRetryable()));
                            } catch (IOException ignored) {
                                // 客户端已断开
                            }
                            completeFailure.run();
                        },
                        completeSuccess);
        upstream.set(subscription);

        emitter.onCompletion(() -> disposeUpstream(upstream));
        emitter.onTimeout(() -> {
            disposeUpstream(upstream);
            emitter.complete();
        });
        emitter.onError(error -> disposeUpstream(upstream));
        return emitter;
    }

    @GetMapping("/sessions")
    public Result listSessions() {
        UserDTO user = requireUser();
        List<AgentSessionVO> items = sessionService.listSessions(user.getId()).stream()
                .map(AgentSessionVO::from).collect(Collectors.toList());
        return Result.ok(items);
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public Result history(@PathVariable("sessionId") String sessionId,
                          @RequestParam(value = "limit", defaultValue = "100") int limit) {
        UserDTO user = requireUser();
        List<AgentMessageVO> items = sessionService.history(user.getId(), sessionId, limit).stream()
                .map(AgentMessageVO::from).collect(Collectors.toList());
        return Result.ok(items);
    }

    @PostMapping("/chat/resume")
    public ResponseEntity<Result> resume() {
        // M6-07 实现 interrupt() 恢复；M4 明确返回未实现，避免前端误判写操作成功。
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
                .body(Result.fail("确认恢复链路在 M6 接入"));
    }

    private void handleUpstream(AgentStreamEvent event, SseEmitter emitter, StringBuilder answer,
                                AtomicReference<JsonNode> usageRef,
                                Runnable completeSuccess, Runnable completeFailure) {
        if (event.getEvent() == null || event.getData() == null) {
            return;
        }
        try {
            if ("meta".equals(event.getEvent())) {
                // BFF 已先发 meta，避免重复
                return;
            }
            if ("done".equals(event.getEvent())) {
                JsonNode data = objectMapper.readTree(event.getData());
                usageRef.set(data.get("usage"));
                completeSuccess.run();
                return;
            }
            if ("error".equals(event.getEvent())) {
                sendEvent(emitter, "error", event.getData());
                completeFailure.run();
                return;
            }
            if ("delta".equals(event.getEvent())) {
                JsonNode data = objectMapper.readTree(event.getData());
                answer.append(data.path("text").asText(""));
            }
            sendEvent(emitter, event.getEvent(), event.getData());
        } catch (IOException e) {
            completeFailure.run();
            emitter.completeWithError(e);
        }
    }

    private void enforceRateLimit(Long userId) {
        long minute = System.currentTimeMillis() / 60_000L;
        String key = "agent:chat:rate:" + userId + ":" + minute;
        try {
            Long count = stringRedisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                stringRedisTemplate.expire(key, 70, TimeUnit.SECONDS);
            }
            if (count != null && count > RATE_LIMIT_PER_MINUTE) {
                throw new AgentRateLimitException();
            }
        } catch (AgentRateLimitException e) {
            throw e;
        } catch (RuntimeException e) {
            // Redis 故障不阻断对话；M6-08 会改为 fail-closed 的配额组件
            log.warn("对话限流不可用，放行本次请求 userId={}", userId, e);
        }
    }

    private DedupeHit reserveClientMessage(Long userId, String clientMessageId,
                                           String messageId, String sessionId) {
        if (clientMessageId == null || clientMessageId.trim().isEmpty()) {
            return null;
        }
        String key = "agent:chat:dedupe:" + userId + ":" + clientMessageId.trim();
        String value = messageId + "|" + sessionId;
        try {
            Boolean first = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, value, DEDUPE_TTL_SECONDS, TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(first)) {
                return null;
            }
            String existing = stringRedisTemplate.opsForValue().get(key);
            if (existing == null) {
                return new DedupeHit(messageId, sessionId);
            }
            String[] parts = existing.split("\\|", 2);
            return new DedupeHit(parts[0], parts.length > 1 ? parts[1] : sessionId);
        } catch (RuntimeException e) {
            log.warn("对话去重不可用 userId={}", userId, e);
            return null;
        }
    }

    private UserDTO requireUser() {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            throw new IllegalStateException("未登录");
        }
        return user;
    }

    private String meta(String traceId, String sessionId, String messageId) throws IOException {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("traceId", traceId);
        meta.put("sessionId", sessionId);
        meta.put("messageId", messageId);
        return objectMapper.writeValueAsString(meta);
    }

    private String done(String messageId, Object usage, String finishReason) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("messageId", messageId);
        if (usage != null) {
            data.put("usage", usage);
        }
        data.put("finishReason", finishReason);
        return objectMapper.writeValueAsString(data);
    }

    private String errorBody(String code, String message, boolean retryable) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        data.put("message", message);
        data.put("retryable", retryable);
        return objectMapper.writeValueAsString(data);
    }

    private void sendEvent(SseEmitter emitter, String name, String data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data));
    }

    private void disposeUpstream(AtomicReference<Disposable> upstream) {
        Disposable disposable = upstream.get();
        if (disposable != null && !disposable.isDisposed()) {
            disposable.dispose();
        }
    }

    private static final class DedupeHit {
        private final String messageId;
        private final String sessionId;

        private DedupeHit(String messageId, String sessionId) {
            this.messageId = messageId;
            this.sessionId = sessionId;
        }
    }
}
