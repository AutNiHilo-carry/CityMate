-- KEYS: Stream. ARGV: group, processed entry ID.
local acknowledged = redis.call('XACK', KEYS[1], ARGV[1], ARGV[2])
-- Deletion affects every group. Only this application's single group can opt in.
if acknowledged == 1 and #redis.call('XINFO', 'GROUPS', KEYS[1]) == 1 then
    redis.call('XDEL', KEYS[1], ARGV[2])
end
return acknowledged
