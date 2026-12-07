-- One entry per stock/activity key pair. Each empty entry means unknown inventory.
local clock = redis.call('TIME')
local now = tonumber(clock[1])*1000 + math.floor(tonumber(clock[2])/1000)
local function read(stockKey, activityKey)
  if redis.call('TYPE', activityKey).ok ~= 'hash' then
    return {}
  end
  local state = redis.call('HGET', activityKey, 'state')
  if state == 'PREPARING' or state == 'INITIAL_PREPARING' or state == 'PAUSED' then return {-1} end
  if state ~= 'ACTIVE' or redis.call('TYPE', stockKey).ok ~= 'string' then return {} end
  local rawStock = redis.call('GET', stockKey)
  if rawStock ~= '0' and (not string.match(rawStock, '^[1-9]%d*$')
      or #rawStock > 10 or (#rawStock == 10 and rawStock > '2147483647')) then
    return {}
  end
  local stock = tonumber(rawStock)
  local starts = tonumber(redis.call('HGET', activityKey, 'begin'))
  local ends = tonumber(redis.call('HGET', activityKey, 'end'))
  if not stock or stock < 0 or stock % 1 ~= 0 or not starts or not ends then return {} end
  if now < starts or now > ends then return {-1} end
  return {stock, starts, ends}
end
local snapshots = {}
for index = 1, #KEYS, 2 do
  snapshots[#snapshots + 1] = read(KEYS[index], KEYS[index + 1])
end
return snapshots
