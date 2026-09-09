package com.hmdp.service.impl;

import cn.hutool.core.io.resource.ResourceUtil;
import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;

import static com.hmdp.utils.RedisConstants.SECKILL_RATE_LIMIT_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_USER_KEY;

/**
 * 秒杀下单服务：
 * 1) 令牌桶限流（每 IP 每秒 2 令牌）；
 * 2) Lua 脚本原子扣减 Redis 库存 + 一人一单去重，防止超卖；
 * 3) Redis 与 MySQL 库存双写；
 * 4) 超时未支付由 SeckillOrderTimeoutTask 自动回补库存并异步补偿。
 */
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private ISeckillVoucherService seckillVoucherService;

    /** 秒杀原子脚本：扣库存 + 一人一单去重 */
    private static final RedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>(
            ResourceUtil.readUtf8Str("lua/seckill.lua"), Long.class);
    /** 令牌桶限流脚本 */
    private static final RedisScript<Long> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>(
            ResourceUtil.readUtf8Str("lua/rate_limit.lua"), Long.class);

    /** 每 IP 每秒放行令牌数 */
    private static final long RATE_LIMIT = 2L;
    private static final long RATE_CAPACITY = 2L;

    @Override
    public Result seckillVoucher(Long voucherId, String ip) {
        // 1) 令牌桶限流
        Long allowed = stringRedisTemplate.execute(
                RATE_LIMIT_SCRIPT,
                Collections.singletonList(SECKILL_RATE_LIMIT_KEY + ip),
                String.valueOf(RATE_LIMIT),
                String.valueOf(RATE_CAPACITY),
                String.valueOf(System.currentTimeMillis()));
        if (allowed == null || allowed == 0L) {
            return Result.fail("请求过于频繁，请稍后再试");
        }

        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.fail("请先登录");
        }
        Long userId = user.getId();

        // 2) 校验秒杀时间窗口
        SeckillVoucher seckillVoucher = seckillVoucherService.getById(voucherId);
        if (seckillVoucher == null) {
            return Result.fail("秒杀券不存在");
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(seckillVoucher.getBeginTime())) {
            return Result.fail("秒杀尚未开始");
        }
        if (now.isAfter(seckillVoucher.getEndTime())) {
            return Result.fail("秒杀已结束");
        }

        // 3) Lua 原子扣库存 + 去重
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Arrays.asList(SECKILL_STOCK_KEY + voucherId, SECKILL_USER_KEY + voucherId),
                String.valueOf(userId));
        if (result == null || result != 0L) {
            if (result != null) {
                if (result == -1L) {
                    return Result.fail("库存未初始化");
                }
                if (result == -2L) {
                    return Result.fail("库存不足");
                }
                if (result == -3L) {
                    return Result.fail("不能重复下单");
                }
            }
            return Result.fail("下单失败");
        }

        // 4) 创建订单（未支付）
        VoucherOrder order = new VoucherOrder();
        order.setId(IdUtil.getSnowflake().nextId());
        order.setUserId(userId);
        order.setVoucherId(voucherId);
        order.setStatus(1);
        order.setPayType(1);
        save(order);

        // 5) MySQL 库存双写
        seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherId)
                .update();

        return Result.ok(order.getId());
    }
}
