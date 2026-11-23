package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillRequest;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.TraceContext;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRedisService;
import com.hmdp.seckill.SeckillRequestService;
import com.hmdp.seckill.SeckillRequestStatus;
import com.hmdp.seckill.SeckillStockService;
import com.hmdp.seckill.SeckillSubmitResult;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 秒杀接单（M2-03/04）：
 * 限流 → 时间窗 → 复用已有 requestId → Lua 预扣 → 落请求记录 → 500ms 同步发送。
 *
 * 落单不在本类完成：消费者负责 MySQL 事务、库存扣减与订单插入。
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder>
        implements IVoucherOrderService {

    private static final long SEND_TIMEOUT_MS = 500L;

    @Resource
    private SeckillRedisService redisService;

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillStockService stockService;

    @Resource
    private MessageProducer producer;

    @Resource
    private SeckillMetrics metrics;

    @Override
    public SeckillSubmitResult seckillVoucher(Long voucherId, String ip) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return SeckillSubmitResult.rejected(401, "请先登录");
        }
        return seckillVoucher(voucherId, ip, user.getId());
    }

    @Override
    public SeckillSubmitResult seckillVoucher(Long voucherId, String ip, Long userId) {
        // 1) 限流放在最前面：未登录脚本也会消耗令牌
        if (!redisService.acquireRate(ip)) {
            metrics.recordAccept("RATE_LIMITED");
            return SeckillSubmitResult.rejected(429, "请求过于频繁，请稍后再试");
        }
        if (userId == null) {
            return SeckillSubmitResult.rejected(401, "缺少用户身份");
        }

        // 2) 时间窗
        SeckillVoucher seckillVoucher = seckillVoucherService.getById(voucherId);
        if (seckillVoucher == null) {
            return SeckillSubmitResult.rejected(404, "秒杀券不存在");
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(seckillVoucher.getBeginTime())) {
            return SeckillSubmitResult.rejected(200, "秒杀尚未开始");
        }
        if (now.isAfter(seckillVoucher.getEndTime())) {
            return SeckillSubmitResult.rejected(200, "秒杀已结束");
        }

        // 3) 重复点击复用：Redis reqmap → DB 活跃请求（Redis 丢失时兜底）
        SeckillSubmitResult existing = resolveExisting(userId, voucherId);
        if (existing != null) {
            metrics.recordAccept("REUSE");
            return existing;
        }

        // 4) 预扣（Redis 库存缺失时按 MySQL 懒加载重建）
        if (stockService.ensureStock(voucherId) == null) {
            return SeckillSubmitResult.rejected(404, "秒杀券不存在");
        }
        String requestId = Ulid.next();
        int result = redisService.preDeduct(voucherId, userId);
        if (result == -1) {
            // 极端情况下 key 在 ensure 之后被删除，重建后重试一次
            if (stockService.ensureStock(voucherId) != null) {
                result = redisService.preDeduct(voucherId, userId);
            }
        }
        if (result != 0) {
            if (result == -3) {
                // 并发重复：另一个线程刚刚写入 reqmap 或 DB
                SeckillSubmitResult raced = resolveExisting(userId, voucherId);
                if (raced != null) {
                    return raced;
                }
                return SeckillSubmitResult.rejected(200, "不能重复下单");
            }
            if (result == -1) {
                return SeckillSubmitResult.rejected(200, "库存未初始化");
            }
            if (result == -2) {
                return SeckillSubmitResult.rejected(200, "库存不足");
            }
            return SeckillSubmitResult.rejected(200, "下单失败");
        }

        // 5) 落请求记录（事实来源），再写缓存
        try {
            requestService.createQueued(requestId, userId, voucherId);
        } catch (RuntimeException e) {
            cacheService.compensateOnce("request:" + requestId, voucherId, userId);
            log.error("写入秒杀请求失败 requestId={} userId={} voucherId={}", requestId, userId, voucherId, e);
            return SeckillSubmitResult.rejected(503, "系统繁忙，请稍后重试");
        }
        try {
            cacheService.saveQueued(requestId, userId, voucherId);
            cacheService.bindRequest(userId, voucherId, requestId);
        } catch (RuntimeException e) {
            // Redis 失败不影响 DB 事实，结果查询会回源
            log.warn("写入秒杀缓存失败 requestId={}", requestId, e);
        }

        // 6) 同步发送，超时 500ms
        SeckillOrderRequestedEvent payload = new SeckillOrderRequestedEvent(requestId, userId, voucherId, ip);
        EventEnvelope<SeckillOrderRequestedEvent> event = EventEnvelope.of(
                EventType.SECKILL_ORDER_REQUESTED, "hmdp-order-service", userId, payload, TraceContext.currentTraceId());
        // eventId 复用 requestId：既唯一，又让管理端重投可以精确命中消费幂等键
        event.setEventId(requestId);
        SendOutcome outcome = producer.send(MqConstants.Topics.SECKILL_ORDER, MqConstants.Tags.CREATE,
                userId + ":" + voucherId, event, SEND_TIMEOUT_MS);

        if (outcome.isOk()) {
            metrics.recordAccept("QUEUED");
            return SeckillSubmitResult.accepted(requestId, SeckillRequestStatus.QUEUED);
        }
        if (outcome.getStatus() == SendOutcome.Status.SEND_UNKNOWN) {
            requestService.markSendingUnknown(requestId);
            cacheService.markSendingUnknown(requestId);
            metrics.recordAccept("SENDING_UNKNOWN");
            return SeckillSubmitResult.accepted(requestId, SeckillRequestStatus.SENDING_UNKNOWN);
        }

        // 明确失败：可以安全回补（消息确定未入队）
        try {
            requestService.markFailed(requestId, "SEND_FAILED");
            cacheService.markFailed(requestId, "SEND_FAILED");
        } finally {
            cacheService.unbindRequest(userId, voucherId);
            cacheService.compensateOnce("request:" + requestId, voucherId, userId);
        }
        metrics.recordAccept("SEND_FAILED");
        return SeckillSubmitResult.rejected(503, "系统繁忙，请稍后重试");
    }

    private SeckillSubmitResult resolveExisting(Long userId, Long voucherId) {
        String bound = cacheService.getBoundRequestId(userId, voucherId);
        if (bound != null) {
            Map<String, String> cache = cacheService.getRequest(bound);
            SeckillRequestStatus status = cache.isEmpty()
                    ? null : SeckillRequestStatus.fromName(cache.get("status"));
            if (status == SeckillRequestStatus.CREATED) {
                return SeckillSubmitResult.accepted(bound, status);
            }
            if (status != null && !status.isTerminal()) {
                return SeckillSubmitResult.accepted(bound, status);
            }
            if (status == SeckillRequestStatus.FAILED || status == SeckillRequestStatus.CANCELLED) {
                cacheService.unbindRequest(userId, voucherId);
            }
        }

        // Redis 丢失时用 DB 兜底
        SeckillRequest active = requestService.findLatestActive(userId, voucherId);
        if (active != null) {
            SeckillRequestStatus status = SeckillRequestStatus.fromDb(active.getStatus());
            cacheService.backfill(active);
            cacheService.bindRequest(userId, voucherId, active.getRequestId());
            return SeckillSubmitResult.accepted(active.getRequestId(), status);
        }
        return null;
    }
}
