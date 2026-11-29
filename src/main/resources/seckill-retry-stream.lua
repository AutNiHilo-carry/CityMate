-- KEYS: Stream, request hash. ARGV: order ID, user ID, voucher ID.
local tracked
if redis.call('TYPE', KEYS[2]).ok == 'hash'
    and redis.call('HGET', KEYS[2], 'orderId') == ARGV[1] then
    tracked = redis.call('HGET', KEYS[2], 'streamIds')
end

local id = redis.call('XADD', KEYS[1], '*', 'id', ARGV[1], 'userId', ARGV[2], 'voucherId', ARGV[3])
if tracked and tracked ~= 'unknown' then
    local ids = tracked .. ',' .. id
    -- Keep the history bounded. A legacy or oversized history requires a group-wide check.
    redis.call('HSET', KEYS[2], 'streamIds', #ids <= 1024 and ids or 'unknown')
end
return 1
