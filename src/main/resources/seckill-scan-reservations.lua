-- One HSCAN page from the activity ownership hash. Return cursor, then user/order/tracking.
local page = redis.call('HSCAN', KEYS[1], ARGV[1], 'COUNT', 100)
local clock = redis.call('TIME')
local cutoff = tonumber(clock[1]) * 1000 - tonumber(ARGV[2])
local result = {page[1]}
for i = 1, #page[2], 2 do
  local user, order = page[2][i], page[2][i + 1]
  if string.match(user, '^%d+$') and string.match(order, '^%d+$') then
    local key = 'seckill:request:' .. order
    local kind = redis.call('TYPE', key).ok
    local tracking
    if kind == 'none' then
      tracking = 'missing'
    elseif kind == 'hash' then
      local request = redis.call('HMGET', key, 'state', 'orderId', 'userId', 'voucherId', 'streamIds')
      local firstId = request[5] and string.match(request[5], '^(%d+)%-')
      if request[1] == 'PROCESSING' and request[2] == order and request[3] == user
          and request[4] == ARGV[3] and firstId and tonumber(firstId) <= cutoff then
        tracking = 'tracked'
      end
    end
    if tracking then
      result[#result + 1] = user
      result[#result + 1] = order
      result[#result + 1] = tracking
    end
  end
end
return result
