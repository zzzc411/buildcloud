-- =====================================================================================
-- 热点参数限流 —— Redis 固定窗口计数（Lua 原子：INCR + 首次设置过期）
--
-- 被调用于：com.buildcloud.material.service.protection.HotspotRateLimiter
-- 用 redis-cli 手工验证：
--   redis-cli --eval scripts/lua/material-hotspot-ratelimit.lua "rl:hotspot:material:1" , 100 1
--   （PowerShell 下注意 L3-14：KEYS/ARGV 分隔符 `,` 会被 PS 当数组运算符吞掉，
--     要用 sh -c 包裹或改用 EVAL "脚本" 1 key arg1 arg2）
--
-- 语义：**固定窗口**（不是滑动窗口、不是令牌桶）
--   窗口内计数 <= limit  → 放行，返回当前计数（>=1）
--   窗口内计数 >  limit  → 拒绝，返回 -1
--
-- 为什么固定窗口够用（设计取舍，写在这里避免下一个人"优化"成滑动窗口）：
--   本限流保护的对象是「单个 materialId 每秒打进来的请求数」，目的是不让某个热点物料
--   把 DB 连接池与 Redis 单 key 打满。固定窗口在窗口边界处最多允许 2 倍突发
--   （1 秒窗口的首尾各打满一次），对"保护后端"这个目标完全可接受；
--   换取的是 O(1) 的 Lua（一次 INCR + 一次 EXPIRE），没有 zset 的 O(log N) 与额外内存。
--
-- 为什么过期时间只在"第一次"设置（count == 1）：
--   如果每次都 EXPIRE，那么在持续有请求的窗口里 key 永远不过期，计数器会一直涨下去
--   → 计数一旦超过 limit，该物料会被**永久**限流（哪怕之后没请求）。
--   只在 count==1 时设过期，才能保证"每个窗口一个计数器"。
--
-- 返回值：
--   >= 1  : 放行，值为本窗口内第几次请求
--   -1    : 拒绝（超限）
--   -2    : 参数非法（limit/window 非正 → 属于配置错误，调用方应抛错而不是静默放行）
-- =====================================================================================

local key = KEYS[1]
local limit = tonumber(ARGV[1])
local windowSeconds = tonumber(ARGV[2])

if limit == nil or windowSeconds == nil or limit <= 0 or windowSeconds <= 0 then
    return -2
end

local current = redis.call('INCR', key)
if current == 1 then
    -- 首次计数：设置窗口过期（key 不存在时的第一条请求）
    redis.call('EXPIRE', key, windowSeconds)
end
if current > limit then
    return -1
end
return current
