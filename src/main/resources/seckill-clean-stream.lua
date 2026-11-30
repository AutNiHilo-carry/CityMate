-- Bounded cleanup for legacy acknowledgements. KEYS: Stream. ARGV: group.
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
local groups = redis.call('XINFO', 'GROUPS', KEYS[1])
if #groups ~= 1 then return 0 end
local name, last
for i = 1, #groups[1], 2 do
    if groups[1][i] == 'name' then name = groups[1][i + 1] end
    if groups[1][i] == 'last-delivered-id' then last = groups[1][i + 1] end
end
if name ~= ARGV[1] or not last then return 0 end
local pending = redis.call('XPENDING', KEYS[1], ARGV[1])
-- Redis Stream IDs are decimal strings. Lua numbers cannot hold all possible IDs exactly.
local function greater(a, b)
    return #a > #b or (#a == #b and a > b)
end
local function atOrBefore(a, b)
    local at, as = string.match(a, '^(%d+)%-(%d+)$')
    local bt, bs = string.match(b, '^(%d+)%-(%d+)$')
    return greater(bt, at) or (at == bt and not greater(as, bs))
end
local upper = last
if pending[1] > 0 and atOrBefore(pending[2], last) then
    upper = '(' .. pending[2]
end
local ids = {}
for _, entry in ipairs(redis.call('XRANGE', KEYS[1], '-', upper, 'COUNT', 128)) do
    ids[#ids + 1] = entry[1]
end
if #ids == 0 then return 0 end
return redis.call('XDEL', KEYS[1], unpack(ids))
