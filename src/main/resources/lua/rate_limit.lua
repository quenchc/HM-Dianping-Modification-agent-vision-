-- 简易令牌桶限流：每单位时间(1s)放 limit 个令牌，桶容量 capacity
-- KEYS[1] = 限流 key（按 IP）
-- ARGV[1] = limit      每秒许可令牌数
-- ARGV[2] = capacity   桶容量
-- ARGV[3] = now_ms     当前毫秒时间戳
-- 返回值: 1 放行；0 拒绝
local key = KEYS[1]
local limit = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local now = tonumber(ARGV[3])

local bucket = redis.call('HMGET', key, 'tokens', 'ts')
local tokens = tonumber(bucket[1]) or capacity
local lastTs = tonumber(bucket[2]) or now

-- 按流逝时间补充令牌
local elapsed = now - lastTs
local refill = math.floor(elapsed / 1000) * limit
tokens = math.min(capacity, tokens + refill)

local allowed = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
end

redis.call('HMSET', key, 'tokens', tokens, 'ts', now)
redis.call('PEXPIRE', key, 10000)

return allowed
