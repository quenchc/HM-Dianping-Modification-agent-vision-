package com.hmdp.task;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_USER_KEY;

/**
 * 秒杀超时未支付补偿任务：
 * 周期扫描超时未支付订单 -> 订单置为已取消 -> 回补 Redis 库存 -> 移除一人一单去重 -> 异步补偿 MySQL 库存。
 */
@Slf4j
@Component
public class SeckillOrderTimeoutTask {

    /** 秒杀订单支付超时时间（分钟） */
    private static final long PAY_TIMEOUT_MINUTES = 5L;

    /** 回补库存 + 移除去重的原子脚本 */
    private static final RedisScript<Long> COMPENSATE_SCRIPT = new DefaultRedisScript<>(
            "redis.call('incr', KEYS[1])\n" +
            "redis.call('srem', KEYS[2], ARGV[1])\n" +
            "return 0",
            Long.class);

    @Resource
    private IVoucherOrderService voucherOrderService;
    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Scheduled(fixedRate = 60000L)
    public void compensateTimeoutOrders() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(PAY_TIMEOUT_MINUTES);
        List<VoucherOrder> orders = voucherOrderService.query()
                .eq("status", 1)
                .lt("create_time", cutoff)
                .list();
        if (orders == null || orders.isEmpty()) {
            return;
        }
        for (VoucherOrder order : orders) {
            try {
                // 1) 订单置为已取消
                voucherOrderService.update()
                        .eq("id", order.getId())
                        .set("status", 4)
                        .set("update_time", LocalDateTime.now())
                        .update();
                // 2) 原子回补 Redis 库存并移除去重记录
                stringRedisTemplate.execute(
                        COMPENSATE_SCRIPT,
                        Arrays.asList(SECKILL_STOCK_KEY + order.getVoucherId(), SECKILL_USER_KEY + order.getVoucherId()),
                        String.valueOf(order.getUserId()));
                // 3) 异步补偿 MySQL 库存
                seckillVoucherService.update()
                        .setSql("stock = stock + 1")
                        .eq("voucher_id", order.getVoucherId())
                        .update();
                log.info("补偿超时未支付订单：orderId={}, voucherId={}", order.getId(), order.getVoucherId());
            } catch (Exception e) {
                log.error("补偿订单失败：orderId={}", order.getId(), e);
            }
        }
    }
}
