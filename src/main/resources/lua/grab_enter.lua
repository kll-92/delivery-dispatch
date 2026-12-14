-- 1 领取预抢资格，0 其他请求处理中，2 本人重试，-1 其他骑手已提交
local value = redis.call('GET', KEYS[1])
if not value then
    redis.call('SET', KEYS[1], ARGV[1], 'PX', 2000)
    return 1
end
if value == ARGV[2] then return 2 end
if string.sub(value, 1, 5) == 'done:' then return -1 end
return 0
