-- KEYS: admission stock and activity metadata. Empty means unavailable.
if redis.call('TYPE', KEYS[1]).ok ~= 'string' or redis.call('TYPE', KEYS[2]).ok ~= 'hash' then
  return {}
end
if redis.call('HGET', KEYS[2], 'state') ~= 'ACTIVE' then return {} end
local stock = tonumber(redis.call('GET', KEYS[1]))
local starts = tonumber(redis.call('HGET', KEYS[2], 'begin'))
local ends = tonumber(redis.call('HGET', KEYS[2], 'end'))
if not stock or stock < 0 or stock % 1 ~= 0 or not starts or not ends then return {} end
local clock = redis.call('TIME')
local now = tonumber(clock[1])*1000 + math.floor(tonumber(clock[2])/1000)
if now < starts or now > ends then return {} end
return {stock, starts, ends}
