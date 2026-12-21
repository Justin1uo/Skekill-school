#!/usr/bin/env bash
# 跑一组压测：重置 → JMeter 非 GUI → 解析 JTL → 输出 DB/Redis 核验结果
# 用法: bash benchmark/run-one.sh <run-name> <threads> [loops=12]
set -euo pipefail

RUN="$1"
THREADS="$2"
LOOPS="${3:-12}"
APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$APP_DIR"

LOCAL_YML="$APP_DIR/src/main/resources/application-local.yml"
MYSQL_PW="$(grep -m1 '^[[:space:]]*password:' "$LOCAL_YML" | awk '{print $2}')"
REDIS_PW="$(grep -m2 '^[[:space:]]*password:' "$LOCAL_YML" | tail -1 | awk '{print $2}')"
REDIS_CLI="/d/develop/Redis5/bin/redis-cli.exe"
JTL="benchmark/results/$RUN.jtl"
LOG="benchmark/results/$RUN.jmeter.log"

bash benchmark/reset-state.sh | tail -1

rm -f "$JTL" "$LOG"
cmd.exe //c "D:\\develop\\apache-jmeter-5.6.3\\bin\\jmeter.bat -n -t benchmark\\selection-hot-course.jmx -l benchmark\\results\\$RUN.jtl -Jthreads=$THREADS -Jloops=$LOOPS -Jramp=0 -Jjmeter.save.saveservice.print_field_names=true" > "$LOG" 2>&1

# 等 MQ 异步消费追平（同步版本多等 3 秒无影响）
sleep 3

python benchmark/summarize.py "$JTL" "$RUN"

TOTAL=$(mysql -uroot -p"$MYSQL_PW" course_selection -N -e "SELECT COUNT(*) FROM selection;" 2>/dev/null)
C1=$(mysql -uroot -p"$MYSQL_PW" course_selection -N -e "SELECT COUNT(*) FROM selection WHERE course_id=1;" 2>/dev/null)
OVERSELL=$(mysql -uroot -p"$MYSQL_PW" course_selection -N -e "SELECT COALESCE(SUM(GREATEST(cnt-capacity,0)),0) FROM (SELECT s.course_id, COUNT(*) cnt, c.capacity FROM selection s JOIN course c ON c.id=s.course_id GROUP BY s.course_id, c.capacity) t;" 2>/dev/null)
CAP=$("$REDIS_CLI" -p 6380 -a "$REDIS_PW" GET course:cap:1 2>/dev/null)
echo "db_check| total=$TOTAL course1_rows=$C1 oversell=$OVERSELL redis_cap1=$CAP"
