-- ============================================================
-- 扣减补偿（Stage 3）：DB 写入失败时回退 deduct_course.lua 的副作用
-- 调用方：SelectionLua.refund()
--
-- KEYS[1] = course:cap:{courseId}      剩余名额 (STRING)
-- KEYS[2] = course:selected:{courseId} 已选学生集合 (SET)
-- ARGV[1] = studentId
-- 返回: 1 已补偿 / 0 无需补偿（成员不存在，说明扣减没成功或已补偿过）
-- ============================================================

-- ★ 先判成员再回补，是防"重复补偿把名额加多了"的关键：
--   SREM 返回 0 表示集合中本来就没有这个学生 → 不能 INCR，
--   否则同一失败被重试两次就会多还一个名额，制造少卖。
if redis.call('SREM', KEYS[2], ARGV[1]) == 1 then
  redis.call('INCR', KEYS[1])
  return 1
end
return 0
