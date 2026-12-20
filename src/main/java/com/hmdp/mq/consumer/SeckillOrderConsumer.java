package com.hmdp.mq.consumer;

import cn.hutool.core.util.IdUtil;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.payload.OrderTimeoutCheckEvent;
import com.hmdp.mq.event.payload.SeckillOrderRequestedEvent;
import com.hmdp.profile.UserBehaviorPublisher;
import com.hmdp.seckill.AfterCommit;
import com.hmdp.seckill.OrderTimeoutSender;
import com.hmdp.seckill.SeckillCacheService;
import com.hmdp.seckill.SeckillMetrics;
import com.hmdp.seckill.SeckillRequestService;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀订单消费者（M2-05 / M7-07 线程与延迟观测调优）。
 *
 * 事务内：消费日志幂等 → 活跃订单检查 → 扣 MySQL 库存 → 插订单 → 回写请求状态。
 * 事务提交后：回写 Redis、发送 5 分钟延迟消息。
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = MqConstants.Topics.SECKILL_ORDER,
        consumerGroup = MqConstants.Groups.ORDER,
        selectorExpression = MqConstants.Tags.CREATE,
        consumeThreadNumber = 32,
        maxReconsumeTimes = MqConstants.MAX_RECONSUME_TIMES)
public class SeckillOrderConsumer extends AbstractEventConsumer<SeckillOrderRequestedEvent> {

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private SeckillVoucherMapper seckillVoucherMapper;

    @Resource
    private SeckillRequestService requestService;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private OrderTimeoutSender timeoutSender;

    @Resource
    private SeckillMetrics metrics;

    @Resource
    private UserBehaviorPublisher userBehaviorPublisher;

    public SeckillOrderConsumer() {
        super(SeckillOrderRequestedEvent.class, MqConstants.Groups.ORDER);
    }

    @Override
    protected void handle(EventEnvelope<SeckillOrderRequestedEvent> event, ConsumeContext context) {
        long startNanos = System.nanoTime();
        try {
            handleInternal(event);
        } finally {
            if (metrics != null) {
                metrics.recordConsumeDuration(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
            }
        }
    }

    private void handleInternal(EventEnvelope<SeckillOrderRequestedEvent> event) {
        SeckillOrderRequestedEvent payload = event.getPayload();
        if (payload == null || payload.getRequestId() == null
                || payload.getUserId() == null || payload.getVoucherId() == null) {
            throw new IllegalArgumentException("秒杀事件缺少必要字段");
        }
        final String requestId = payload.getRequestId();
        final Long userId = payload.getUserId();
        final Long voucherId = payload.getVoucherId();

        // 1) 已存在活跃订单：直接回写状态，避免唯一键异常打断消费
        VoucherOrder existing = voucherOrderMapper.findActive(userId, voucherId);
        if (existing != null) {
            markCreated(requestId, existing.getId());
            return;
        }

        // 2) 先扣 MySQL 库存，stock > 0 是第一道闸门
        int affected = seckillVoucherMapper.deductStock(voucherId);
        if (affected == 0) {
            boolean changed = requestService.markFailed(requestId, "STOCK_NOT_ENOUGH");
            metrics.recordOrder("STOCK_NOT_ENOUGH");
            AfterCommit.run(() -> {
                if (changed) {
                    cacheService.markFailed(requestId, "STOCK_NOT_ENOUGH");
                    cacheService.compensateOnce("request:" + requestId, voucherId, userId);
                    cacheService.unbindRequest(userId, voucherId);
                }
            });
            return;
        }

        // 3) 插入订单；request_id 唯一索引兜底防重
        VoucherOrder order = new VoucherOrder();
        order.setId(IdUtil.getSnowflake().nextId());
        order.setUserId(userId);
        order.setVoucherId(voucherId);
        order.setRequestId(requestId);
        order.setStatus(1);
        order.setPayType(1);
        order.setCreateTime(LocalDateTime.now());
        try {
            voucherOrderMapper.insert(order);
        } catch (DuplicateKeyException e) {
            VoucherOrder duplicate = voucherOrderMapper.findActive(userId, voucherId);
            if (duplicate == null) {
                duplicate = voucherOrderMapper.findByRequestId(requestId);
            }
            if (duplicate == null) {
                throw e;
            }
            seckillVoucherMapper.addStock(voucherId);
            markCreated(requestId, duplicate.getId());
            AfterCommit.run(() -> cacheService.compensateOnce(
                    "request:" + requestId, voucherId, userId));
            return;
        }

        requestService.markCreated(requestId, order.getId());
        metrics.recordOrder("CREATED");
        final Long orderId = order.getId();
        AfterCommit.run(() -> {
            cacheService.markCreated(requestId, orderId);
            timeoutSender.send(new OrderTimeoutCheckEvent(orderId, requestId, userId, voucherId), userId);
            if (userBehaviorPublisher != null) {
                userBehaviorPublisher.orderCreated(userId, orderId, voucherId);
            }
        });
    }

    private void markCreated(String requestId, Long orderId) {
        if (requestService.markCreated(requestId, orderId)) {
            AfterCommit.run(() -> cacheService.markCreated(requestId, orderId));
            metrics.recordOrder("CREATED_EXISTING");
        }
    }

    @Override
    protected void onExhausted(EventEnvelope<SeckillOrderRequestedEvent> event,
                               ConsumeContext context, Exception error) {
        if (event == null || event.getPayload() == null) {
            return;
        }
        SeckillOrderRequestedEvent payload = event.getPayload();
        boolean changed = requestService.markFailed(payload.getRequestId(), "CONSUME_EXHAUSTED");
        if (changed) {
            cacheService.markFailed(payload.getRequestId(), "CONSUME_EXHAUSTED");
            cacheService.compensateOnce("request:" + payload.getRequestId(),
                    payload.getVoucherId(), payload.getUserId());
            cacheService.unbindRequest(payload.getUserId(), payload.getVoucherId());
        }
        metrics.recordOrder("FAILED_EXHAUSTED");
        log.error("秒杀订单消费重试耗尽 requestId={} voucherId={} userId={}",
                payload.getRequestId(), payload.getVoucherId(), payload.getUserId(), error);
    }

    @Override
    protected int maxAttempts() {
        return MqConstants.MAX_RECONSUME_TIMES;
    }
}
