-- Read the activity and stock together so publication cannot change between checks.
local activityType = redis.call('TYPE', KEYS[2]).ok
if activityType == 'none' then return {'activity_missing'} end
if activityType ~= 'hash' then return {'activity_invalid'} end
local state = redis.call('HGET', KEYS[2], 'state')
if state == 'PREPARING' or state == 'INITIAL_PREPARING' or state == 'PAUSED' then
  return {'inactive'}
end
if state ~= 'ACTIVE' then return {'activity_invalid'} end
local stockType = redis.call('TYPE', KEYS[1]).ok
if stockType == 'none' then return {'stock_missing'} end
if stockType ~= 'string' then return {'stock_invalid'} end
local stock = redis.call('GET', KEYS[1])
if not string.match(stock, '^%d+$') then return {'stock_invalid', stock} end
return {'valid', stock}
