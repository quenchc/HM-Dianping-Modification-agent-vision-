package com.hmdp.seckill;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.ReconcileLog;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.ReconcileLogMapper;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.support.RedisMutex;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.Duration;
import java.util.List;

import static com.hmdp.utils.RedisConstants.LOCK_RECONCILE_STOCK;

/**
 * 库存对账（M2-10）。
 *
 * Redis < MySQL：Redis 过于保守，不会超卖，可以自动 INCR 到 MySQL；
 * Redis > MySQL：可能超卖，只告警不自动扣减；
 * 订单数 > 初始库存：超卖，告警转人工。
 */
@Slf4j
@Service
public class SeckillReconcileService {

    @Value("${hmdp.seckill.reconcile-batch:500}")
    private int batchSize;

    @Resource
    private SeckillVoucherMapper seckillVoucherMapper;

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private ReconcileLogMapper reconcileLogMapper;

    @Resource
    private SeckillCacheService cacheService;

    @Resource
    private SeckillMetrics metrics;

    @Resource
    private RedisMutex redisMutex;

    @Resource
    private SeckillStockService stockService;

    @Scheduled(fixedDelayString = "${hmdp.seckill.reconcile-interval-ms:600000}",
            initialDelayString = "${hmdp.seckill.reconcile-initial-delay-ms:120000}")
    public void reconcile() {
        String token = redisMutex.tryLock(LOCK_RECONCILE_STOCK, Duration.ofSeconds(180));
        if (token == null) {
            return;
        }
        try {
            List<SeckillVoucher> vouchers = seckillVoucherMapper.selectList(
                    new QueryWrapper<SeckillVoucher>().last("LIMIT " + batchSize));
            for (SeckillVoucher voucher : vouchers) {
                try {
                    reconcileOne(voucher);
                } catch (Exception e) {
                    log.error("对账失败 voucherId={}", voucher.getVoucherId(), e);
                }
            }
        } finally {
            redisMutex.unlock(LOCK_RECONCILE_STOCK, token);
        }
    }

    public ReconcileDiffType reconcileOne(SeckillVoucher voucher) {
        Long voucherId = voucher.getVoucherId();
        Integer redisStock = cacheService.getStock(voucherId);
        if (redisStock == null) {
            // key 缺失不是 OK：先按 MySQL 重建，再记录 MISSING
            Integer rebuilt = stockService.ensureStock(voucherId);
            int mysql = voucher.getStock() == null ? 0 : voucher.getStock();
            String action = rebuilt == null ? "ALERT" : "REBUILT";
            ReconcileLog missingLog = new ReconcileLog();
            missingLog.setVoucherId(voucherId);
            missingLog.setRedisStock(rebuilt == null ? 0 : rebuilt);
            missingLog.setMysqlStock(mysql);
            missingLog.setOrderCount(voucherOrderMapper.countActiveByVoucher(voucherId));
            missingLog.setDiffType(ReconcileDiffType.MISSING.name());
            missingLog.setAction(action);
            reconcileLogMapper.insert(missingLog);
            metrics.recordReconcile(ReconcileDiffType.MISSING.name(), action);
            if (rebuilt == null) {
                log.error("对账发现库存 key 缺失且活动不存在 voucherId={}", voucherId);
            } else {
                log.warn("对账发现库存 key 缺失，已按 MySQL 重建 voucherId={} stock={}", voucherId, rebuilt);
            }
            return ReconcileDiffType.MISSING;
        }
        int mysqlStock = voucher.getStock() == null ? 0 : voucher.getStock();
        int initialStock = voucher.getInitialStock() == null ? mysqlStock : voucher.getInitialStock();
        int orderCount = voucherOrderMapper.countActiveByVoucher(voucherId);

        ReconcileDiffType type = classify(redisStock, mysqlStock, initialStock, orderCount);
        String action = "NONE";
        if (type == ReconcileDiffType.REDIS_LOW && mysqlStock <= initialStock && mysqlStock > redisStock) {
            // 安全方向：把 Redis 补到 MySQL，不会导致超卖
            cacheService.incrStock(voucherId, mysqlStock - redisStock);
            action = "AUTO_INCR";
            log.warn("对账自动回补 Redis 库存 voucherId={} redis={} mysql={} orders={}",
                    voucherId, redisStock, mysqlStock, orderCount);
        } else if (type != ReconcileDiffType.OK) {
            action = "ALERT";
            log.error("库存对账异常 voucherId={} type={} redis={} mysql={} initial={} orders={}",
                    voucherId, type, redisStock, mysqlStock, initialStock, orderCount);
        }

        ReconcileLog record = new ReconcileLog();
        record.setVoucherId(voucherId);
        record.setRedisStock(redisStock);
        record.setMysqlStock(mysqlStock);
        record.setOrderCount(orderCount);
        record.setDiffType(type.name());
        record.setAction(action);
        reconcileLogMapper.insert(record);
        metrics.recordReconcile(type.name(), action);
        return type;
    }

    /**
     * 纯函数，便于单测覆盖四种差异。
     */
    public static ReconcileDiffType classify(int redisStock, int mysqlStock, int initialStock, int orderCount) {
        if (orderCount > initialStock) {
            return ReconcileDiffType.OVER_SOLD;
        }
        if (redisStock < mysqlStock) {
            return ReconcileDiffType.REDIS_LOW;
        }
        if (redisStock > mysqlStock) {
            return ReconcileDiffType.REDIS_HIGH;
        }
        if (mysqlStock != initialStock - orderCount) {
            return ReconcileDiffType.MYSQL_MISMATCH;
        }
        return ReconcileDiffType.OK;
    }
}
