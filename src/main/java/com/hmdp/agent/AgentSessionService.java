package com.hmdp.agent;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.AgentMessage;
import com.hmdp.entity.AgentSession;
import com.hmdp.mapper.AgentMessageMapper;
import com.hmdp.mapper.AgentSessionMapper;
import com.hmdp.mq.event.Ulid;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 会话归属、历史消息与落库（M4-14）。
 *
 * 所有查询都带 userId：用户只能看到自己的会话；sessionId 不存在与不属于自己
 * 统一返回 403，避免通过“404/403 差异”探测别人的会话。
 */
@Service
public class AgentSessionService {

    private static final int MAX_TITLE = 30;
    private static final int MAX_HISTORY = 200;
    private static final int MAX_SESSIONS = 50;

    @Resource
    private AgentSessionMapper sessionMapper;

    @Resource
    private AgentMessageMapper messageMapper;

    /** sessionId 为空则新建；否则校验归属。 */
    @Transactional
    public AgentSession ensureSession(Long userId, String requestedSessionId, String firstMessage) {
        if (requestedSessionId == null || requestedSessionId.trim().isEmpty()) {
            AgentSession session = new AgentSession()
                    .setSessionId("s-" + Ulid.next())
                    .setUserId(userId)
                    .setTitle(titleOf(firstMessage))
                    .setStatus(1);
            sessionMapper.insert(session);
            return session;
        }
        AgentSession session = findBySessionId(requestedSessionId.trim());
        if (session == null || !userId.equals(session.getUserId())) {
            throw new AgentForbiddenException(userId, requestedSessionId);
        }
        touch(session.getSessionId());
        return session;
    }

    public AgentSession requireOwned(Long userId, String sessionId) {
        AgentSession session = findBySessionId(sessionId);
        if (session == null || !userId.equals(session.getUserId())) {
            throw new AgentForbiddenException(userId, sessionId);
        }
        return session;
    }

    @Transactional
    public AgentMessage saveMessage(String sessionId, Long userId, String role, String content,
                                    String citations, Integer tokenIn, Integer tokenOut) {
        AgentMessage message = new AgentMessage()
                .setMessageId("m-" + Ulid.next())
                .setSessionId(sessionId)
                .setUserId(userId)
                .setRole(role)
                .setContent(content == null ? "" : content)
                .setCitations(citations)
                .setTokenIn(tokenIn)
                .setTokenOut(tokenOut);
        messageMapper.insert(message);
        touch(sessionId);
        return message;
    }

    /** 助手消息使用 BFF 已经发给前端的 messageId，保证协议与落库一致。 */
    @Transactional
    public AgentMessage saveAssistantMessage(String messageId, String sessionId, Long userId, String content,
                                             Integer tokenIn, Integer tokenOut) {
        AgentMessage message = new AgentMessage()
                .setMessageId(messageId)
                .setSessionId(sessionId)
                .setUserId(userId)
                .setRole(AgentMessage.ROLE_ASSISTANT)
                .setContent(content == null ? "" : content)
                .setTokenIn(tokenIn)
                .setTokenOut(tokenOut);
        messageMapper.insert(message);
        touch(sessionId);
        return message;
    }

    public List<AgentMessage> history(Long userId, String sessionId, int limit) {
        requireOwned(userId, sessionId);
        int safeLimit = Math.max(1, Math.min(limit, MAX_HISTORY));
        return messageMapper.listBySession(sessionId, safeLimit);
    }

    public List<AgentSession> listSessions(Long userId) {
        return sessionMapper.listByUser(userId, MAX_SESSIONS);
    }

    private AgentSession findBySessionId(String sessionId) {
        return sessionMapper.selectOne(new QueryWrapper<AgentSession>().eq("session_id", sessionId));
    }

    private void touch(String sessionId) {
        AgentSession update = new AgentSession().setSessionId(sessionId).setUpdatedAt(LocalDateTime.now());
        sessionMapper.update(update, new QueryWrapper<AgentSession>().eq("session_id", sessionId));
    }

    private String titleOf(String message) {
        if (message == null || message.trim().isEmpty()) {
            return "新的对话";
        }
        String title = message.trim().replaceAll("\\s+", " ");
        return title.length() > MAX_TITLE ? title.substring(0, MAX_TITLE) : title;
    }
}
