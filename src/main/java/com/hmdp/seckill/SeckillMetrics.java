package com.hmdp.seckill;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** 秒杀链路指标。 */
@Component
public class SeckillMetrics {

    private final MeterRegistry registry;

    public SeckillMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordAccept(String result) {
        registry.counter("hmdp.seckill.accept", "result", result).increment();
    }

    public void recordOrder(String result) {
        registry.counter("hmdp.seckill.order", "result", result).increment();
    }

    public void recordCancel(String result) {
        registry.counter("hmdp.seckill.cancel", "result", result).increment();
    }

    public void recordReconcile(String type, String action) {
        registry.counter("hmdp.seckill.reconcile", "type", type, "action", action).increment();
    }
}
