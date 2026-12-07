-- All accessed keys are explicit. This deployment uses a single Redis instance.
-- KEYS: stock, buyers(set), stream, activity(hash), user->order(hash), request(hash),
-- optional duplicate confirmation awaiting a durable receipt, and its ticket.
-- ARGV: voucher ID, user ID, order ID, optional ticket owner prefix and terms fingerprint.
if KEYS[8] then
  local ticket=redis.call('GET',KEYS[8])
  if not ticket or string.sub(ticket,1,#ARGV[4])~=ARGV[4] then return 5 end
  if ticket~=ARGV[4]..ARGV[5] then return 6 end
  -- A retry after the receipt write failed must keep the original result, even after release.
  if redis.call('EXISTS',KEYS[7])==1 then return 2 end
end
local types={'string','set','stream','hash','hash','hash'}
for i=1,6 do
  local t=redis.call('TYPE',KEYS[i]).ok
  if t~='none' and t~=types[i] then return 4 end
end
local rawStock=redis.call('GET',KEYS[1])
if rawStock and rawStock~='0' and (not string.match(rawStock,'^[1-9]%d*$')
    or #rawStock>10 or (#rawStock==10 and rawStock>'2147483647')) then
  return 4
end
local stock=tonumber(rawStock)
local start=tonumber(redis.call('HGET',KEYS[4],'begin'))
local finish=tonumber(redis.call('HGET',KEYS[4],'end'))
if not stock or not start or not finish or redis.call('HGET',KEYS[4],'state')~='ACTIVE' then return 3 end
local clock=redis.call('TIME')
local now=tonumber(clock[1])*1000+math.floor(tonumber(clock[2])/1000)
if now<start or now>finish then return 3 end
-- Duplicate status remains queryable even after inventory is sold out.
if redis.call('SISMEMBER',KEYS[2],ARGV[2])==1 then
  if KEYS[7] then
    local original=redis.call('HGET',KEYS[5],ARGV[2])
    local ttl=redis.call('PTTL',KEYS[8])
    if original and ttl>0 then redis.call('SET',KEYS[7],original,'NX','PX',ttl) end
  end
  -- Duplicate confirmations are finalized in MySQL. Keep the ticket available for retries.
  return 2
end
if stock<=0 then return 1 end
redis.call('DECR',KEYS[1])
redis.call('SADD',KEYS[2],ARGV[2])
redis.call('HSET',KEYS[5],ARGV[2],ARGV[3])
local streamId=redis.call('XADD',KEYS[3],'*','userId',ARGV[2],'voucherId',ARGV[1],'id',ARGV[3])
redis.call('HSET',KEYS[6],'orderId',ARGV[3],'userId',ARGV[2],'voucherId',ARGV[1],
  'state','PROCESSING','streamIds',streamId)
redis.call('EXPIRE',KEYS[6],604800)
if KEYS[8] then redis.call('DEL',KEYS[8]) end
return 0
