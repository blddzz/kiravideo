local key = KEYS[1]
local refill_ms = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local stored = redis.call('GET', key)
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local updated_at = now
local credits = capacity
if stored then
    -- Keep the same decimal timestamp:credits format used by the Java transaction.
    local timestamp, balance = string.match(stored, '^(%d+):(%d+)$')
    local previous = tonumber(timestamp)
    local available = tonumber(balance)
    local max_exact_integer = 9007199254740991
    if not previous or not available or previous > max_exact_integer or available > max_exact_integer then
        return 0
    end

    updated_at = math.max(now, previous)
    -- Each elapsed millisecond adds one credit, up to capacity.
    local current = math.min(available, capacity)
    credits = current + math.min(updated_at - previous, capacity - current)
end

if credits < refill_ms then
    return 0
end

local value = string.format('%.0f:%.0f', updated_at, credits - refill_ms)
redis.call('SET', key, value, 'PX', ARGV[2])
return 1
