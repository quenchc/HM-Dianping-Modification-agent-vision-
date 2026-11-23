package com.hmdp.seckill;

import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.SeckillVoucherMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillStockServiceTest {

    @Mock
    private SeckillVoucherMapper seckillVoucherMapper;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private SeckillStockService service;

    @Test
    void existingKeyIsReturnedWithoutDb() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("seckill:stock:1")).thenReturn("5");

        assertEquals(5, service.ensureStock(1L));
        verify(seckillVoucherMapper, never()).selectById(1L);
    }

    @Test
    void missingKeyIsRebuiltFromMysql() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("seckill:stock:2")).thenReturn(null);
        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(2L);
        voucher.setStock(7);
        when(seckillVoucherMapper.selectById(2L)).thenReturn(voucher);
        when(valueOperations.setIfAbsent("seckill:stock:2", "7", 2, TimeUnit.DAYS)).thenReturn(true);

        assertEquals(7, service.ensureStock(2L));
    }

    @Test
    void unknownVoucherReturnsNull() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("seckill:stock:3")).thenReturn(null);
        when(seckillVoucherMapper.selectById(3L)).thenReturn(null);

        assertNull(service.ensureStock(3L));
    }
}
