-- Sliding window counter. One hash per key: w (window index), c (current count), p (previous window's count).
-- The estimate weights the previous window by how much of it still overlaps the sliding window.
-- KEYS[1] counter key
-- ARGV[1] limit, ARGV[2] window length (ms), ARGV[3] permits requested
-- Returns { allowed (0/1), remaining, retry_after_ms, reset_after_ms }
local limit = tonumber(ARGV[1])
local size = tonumber(ARGV[2])
local permits = tonumber(ARGV[3])
local eps = 1e-9

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local index = math.floor(now / size)

local state = redis.call('HMGET', KEYS[1], 'w', 'c', 'p')
local w = tonumber(state[1])
local current = 0
local previous = 0
if w == index then
  current = tonumber(state[2]) or 0
  previous = tonumber(state[3]) or 0
elseif w == index - 1 then
  previous = tonumber(state[2]) or 0
end

local elapsed = now - index * size
local estimate = previous * ((size - elapsed) / size) + current

local allowed = 0
local retry = 0
if estimate + permits <= limit + eps then
  current = current + permits
  estimate = estimate + permits
  redis.call('HSET', KEYS[1], 'w', string.format('%d', index), 'c', current, 'p', previous)
  redis.call('PEXPIRE', KEYS[1], (index + 2) * size - now)
  allowed = 1
else
  local available = limit - current - permits
  local wait
  if available >= 0 and previous > 0 then
    wait = (size - elapsed) - available * size / previous
  else
    wait = (size - elapsed) + math.max(0, size - (limit - permits) * size / current)
  end
  retry = math.max(1, math.ceil(wait))
end

local reset = 0
if current > 0 then
  reset = (size - elapsed) + size
elseif previous > 0 then
  reset = size - elapsed
end
return { allowed, math.floor(limit - estimate + eps), retry, reset }
