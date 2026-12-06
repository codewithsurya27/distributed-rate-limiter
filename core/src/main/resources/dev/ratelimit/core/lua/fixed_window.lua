-- Fixed window. One hash per key: w (window index) and c (count in that window).
-- KEYS[1] counter key
-- ARGV[1] limit, ARGV[2] window length (ms), ARGV[3] permits requested
-- Returns { allowed (0/1), remaining, retry_after_ms, reset_after_ms }
local limit = tonumber(ARGV[1])
local size = tonumber(ARGV[2])
local permits = tonumber(ARGV[3])

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local index = math.floor(now / size)

local state = redis.call('HMGET', KEYS[1], 'w', 'c')
local count = 0
if tonumber(state[1]) == index then
  count = tonumber(state[2]) or 0
end

local reset = (index + 1) * size - now
if count + permits <= limit then
  count = count + permits
  redis.call('HSET', KEYS[1], 'w', string.format('%d', index), 'c', count)
  redis.call('PEXPIRE', KEYS[1], reset)
  return { 1, limit - count, 0, reset }
end
return { 0, limit - count, reset, reset }
