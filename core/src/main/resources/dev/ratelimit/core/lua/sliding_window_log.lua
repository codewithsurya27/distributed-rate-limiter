-- Sliding window log. One sorted set per key: one member per permit, scored by its time (ms).
-- KEYS[1] log key
-- ARGV[1] limit, ARGV[2] window length (ms), ARGV[3] permits requested
-- Returns { allowed (0/1), remaining, retry_after_ms, reset_after_ms }
local limit = tonumber(ARGV[1])
local size = tonumber(ARGV[2])
local permits = tonumber(ARGV[3])

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - size)
local count = redis.call('ZCARD', KEYS[1])

local allowed = 0
local retry = 0
if count + permits <= limit then
  -- Members must be unique. Within one millisecond the count only grows, so "now:position" never repeats.
  for i = 1, permits do
    redis.call('ZADD', KEYS[1], now, string.format('%d', now) .. ':' .. (count + i))
  end
  count = count + permits
  redis.call('PEXPIRE', KEYS[1], size)
  allowed = 1
else
  -- The oldest (count + permits - limit) entries have to age out first.
  local index = count + permits - limit - 1
  local entry = redis.call('ZRANGE', KEYS[1], index, index, 'WITHSCORES')
  retry = tonumber(entry[2]) + size - now
end

local reset = 0
local newest = redis.call('ZRANGE', KEYS[1], -1, -1, 'WITHSCORES')
if newest[2] ~= nil then
  reset = tonumber(newest[2]) + size - now
end
return { allowed, limit - count, retry, reset }
