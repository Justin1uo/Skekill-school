-- ============================================================
-- Agent 会话版本号 CAS 更新（M2）
--
-- KEYS[1] = agent:session:{tokenHash}   会话 JSON
-- ARGV[1] = expectedVersion             调用方读到的版本号
-- ARGV[2] = newJson                     更新后的会话 JSON（version 已 +1）
-- ARGV[3] = ttlSeconds                  新 TTL（滑动续期）
-- 返回: 1 成功 / 0 版本冲突 / -1 会话不存在（过期或被清）
--
-- ★ 为什么必须用 Lua 做比较再写：
--   "GET 出来在 Java 比较版本再 SET" 是 check-then-act，两个并发工具调用
--   会同时通过版本比较，后写覆盖先写（丢更新）。Redis 单线程执行本脚本，
--   比较与写入之间不可能插入其他命令，CAS 才成立。
-- ★ 不在脚本内读时间/随机数：保持脚本确定性（复制与重放语义清晰）。
-- ============================================================
local raw = redis.call('GET', KEYS[1])
if not raw then return -1 end
local obj = cjson.decode(raw)
if tonumber(obj.version) ~= tonumber(ARGV[1]) then return 0 end
redis.call('SET', KEYS[1], ARGV[2], 'EX', tonumber(ARGV[3]))
return 1
