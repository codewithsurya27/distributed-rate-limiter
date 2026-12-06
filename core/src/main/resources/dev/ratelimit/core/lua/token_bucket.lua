-- Token bucket. One hash per key: tokens (float) and ts (last refill, ms).
-- KEYS[1] bucket key
-- ARGV[1] capacity, ARGV[2] refill per millisecond, ARGV[3] permits requested
-- Returns { allowed (0/1), remaining, retry_after_ms, reset_after_ms }
-- Time comes from the Redis server, so every gateway instance shares one clock.
local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local permits = tonumber(ARGV[3])
local eps = 1e-9

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts = tonumber(state[2])
if tokens == nil or ts == nil then
  tokens = capacity
  ts = now
end
if now > ts then
  tokens = math.min(capacity, tokens + (now - ts) * rate)
  ts = now
end

local allowed = 0
local retry = 0
if tokens + eps >= permits then
  tokens = math.max(0, tokens - permits)
  allowed = 1
else
  retry = math.ceil((permits - tokens) / rate)
end

local reset = math.ceil((capacity - tokens) / rate)
redis.call('HSET', KEYS[1], 'tokens', string.format('%.12f', tokens), 'ts', string.format('%d', ts))
redis.call('PEXPIRE', KEYS[1], reset + 1000)
return { allowed, math.floor(tokens + eps), retry, reset }
