-- Consume a ticket only for its original user, voucher and order path.
local ticket = redis.call('GET',KEYS[1])
if not ticket or string.sub(ticket, 1, #ARGV[1]) ~= ARGV[1] then return 0 end
if ticket ~= ARGV[1] .. ARGV[2] then return 2 end
redis.call('DEL',KEYS[1])
return 1
