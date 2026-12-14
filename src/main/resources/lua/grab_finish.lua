-- 持有者的随机编号必须一致，防止旧请求误删或覆盖新请求。
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
if ARGV[2] == '' then return redis.call('DEL', KEYS[1]) end
redis.call('SET', KEYS[1], ARGV[2], 'PX', 10000)
return 1
