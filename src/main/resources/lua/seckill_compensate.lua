-- 秒杀补偿：回补 Redis 库存 + 移除一人一单去重
-- KEYS[1] = seckill:stock:{voucherId}
-- KEYS[2] = seckill:user:{voucherId}
-- ARGV[1] = userId
-- 调用方必须先抢占 seckill:compensated:* 标记，保证同一请求只回补一次。
redis.call('incr', KEYS[1])
redis.call('srem', KEYS[2], ARGV[1])
return 1
