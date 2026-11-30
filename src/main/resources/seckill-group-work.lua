-- KEYS: Stream. ARGV: consumer group. 0 = idle, 1 = work remains, -1 = unknown.
if redis.call('TYPE', KEYS[1]).ok ~= 'stream' then return -1 end
for _, group in ipairs(redis.call('XINFO', 'GROUPS', KEYS[1])) do
    local name, pending, delivered
    for i = 1, #group, 2 do
        if group[i] == 'name' then name = group[i + 1] end
        if group[i] == 'pending' then pending = group[i + 1] end
        if group[i] == 'last-delivered-id' then delivered = group[i + 1] end
    end
    if name == ARGV[1] then
        if not pending or not delivered then return -1 end
        if pending > 0 then return 1 end
        -- Acknowledge-and-delete can leave retained IDs below the delivery position.
        return #redis.call('XRANGE', KEYS[1], '(' .. delivered, '+', 'COUNT', 1)
    end
end
return -1
