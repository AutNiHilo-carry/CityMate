-- KEYS: Stream, request hash. ARGV: group name, order ID.
-- 0 = no work for this order, 1 = unread or pending, -1 = tracking unavailable.
local function greater(a, b)
    return #a > #b or (#a == #b and a > b)
end

if redis.call('TYPE', KEYS[2]).ok ~= 'hash'
    or redis.call('HGET', KEYS[2], 'orderId') ~= ARGV[2] then
    return -1
end
local ids = redis.call('HGET', KEYS[2], 'streamIds')
if not ids or ids == 'unknown' or #ids == 0 or #ids > 1024 then return -1 end
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end

local delivered
for _, group in ipairs(redis.call('XINFO', 'GROUPS', KEYS[1])) do
    local name, last
    for i = 1, #group, 2 do
        if group[i] == 'name' then name = group[i + 1] end
        if group[i] == 'last-delivered-id' then last = group[i + 1] end
    end
    if name == ARGV[1] then delivered = last end
end
if not delivered then return -1 end
local lastTime, lastSequence = string.match(delivered, '^(%d+)%-(%d+)$')
if not lastTime then return -1 end

for id in string.gmatch(ids .. ',', '([^,]*),') do
    local idTime, idSequence = string.match(id, '^(%d+)%-(%d+)$')
    if not idTime then return -1 end
    -- A deleted entry can still be held by a worker while its PEL entry exists.
    if #redis.call('XPENDING', KEYS[1], ARGV[1], id, id, 1) > 0 then return 1 end
    local unread = greater(idTime, lastTime)
        or (idTime == lastTime and greater(idSequence, lastSequence))
    if unread and #redis.call('XRANGE', KEYS[1], id, id, 'COUNT', 1) > 0 then return 1 end
end
return 0
