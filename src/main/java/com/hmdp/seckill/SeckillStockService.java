package com.hmdp.seckill;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.SeckillVoucherMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;

/**
 * Redis 库存自愈：
 * - 接单前缺失时按 MySQL 当前库存懒加载重建；
 * - 启动完成后预热所有未结束活动，避免 Redis 重启/淘汰后活动永久 -1；
 * - 对账遇到 key 缺失时也调用这里重建。
 */
@Slf4j
@Service
public class SeckillStockService {

    private static final long STOCK_TTL_DAYS = 2L;

    @Resource
    private SeckillVoucherMapper seckillVoucherMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 确保库存 key 存在。
     *
     * @return 当前 Redis 库存；活动不存在返回 null
     */
    public Integer ensureStock(Long voucherId) {
        String key = SECKILL_STOCK_KEY + voucherId;
        String cached = stringRedisTemplate.opsForValue().get(key);
        if (cached != null) {
            return Integer.valueOf(cached);
        }
        SeckillVoucher voucher = seckillVoucherMapper.selectById(voucherId);
        if (voucher == null) {
            return null;
        }
        int stock = Math.max(0, voucher.getStock() == null ? 0 : voucher.getStock());
        Boolean created = stringRedisTemplate.opsForValue().setIfAbsent(
                key, String.valueOf(stock), STOCK_TTL_DAYS, TimeUnit.DAYS);
        if (!Boolean.TRUE.equals(created)) {
            String current = stringRedisTemplate.opsForValue().get(key);
            return current == null ? stock : Integer.valueOf(current);
        }
        log.warn("Redis 库存缺失，已按 MySQL 重建 voucherId={} stock={}", voucherId, stock);
        return stock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        try {
            List<SeckillVoucher> vouchers = seckillVoucherMapper.selectList(
                    new QueryWrapper<SeckillVoucher>()
                            .gt("end_time", LocalDateTime.now())
                            .last("LIMIT 500"));
            int rebuilt = 0;
            for (SeckillVoucher voucher : vouchers) {
                String key = SECKILL_STOCK_KEY + voucher.getVoucherId();
                if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
                    ensureStock(voucher.getVoucherId());
                    rebuilt++;
                }
            }
            if (rebuilt > 0) {
                log.warn("启动预热：重建 {} 个活动库存 key", rebuilt);
            }
        } catch (Exception e) {
            log.warn("启动预热秒杀库存失败（不影响启动）：{}", e.getMessage());
        }
    }
}
