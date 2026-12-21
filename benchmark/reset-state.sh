#!/usr/bin/env bash
# 压测前 SOP：重建数据 → 清空压测专用 Redis(6380) → 预热 → 校验初始态
# 用法: bash benchmark/reset-state.sh
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
LOCAL_YML="$APP_DIR/src/main/resources/application-local.yml"
MYSQL_PW="$(grep -m1 '^[[:space:]]*password:' "$LOCAL_YML" | awk '{print $2}')"
REDIS_PW="$(grep -m2 '^[[:space:]]*password:' "$LOCAL_YML" | tail -1 | awk '{print $2}')"
REDIS_CLI="/d/develop/Redis5/bin/redis-cli.exe"

echo "[1/4] gen-data"
curl -s -X POST http://localhost:8080/api/admin/gen-data > /dev/null
echo "[2/4] flushdb on 6380"
"$REDIS_CLI" -p 6380 -a "$REDIS_PW" FLUSHDB > /dev/null 2>&1
echo "[3/4] warmup"
curl -s -X POST http://localhost:8080/api/admin/warmup > /dev/null
echo "[4/4] verify initial state"
CNT=$(mysql -uroot -p"$MYSQL_PW" course_selection -N -e "SELECT COUNT(*) FROM selection;" 2>/dev/null)
CAP=$("$REDIS_CLI" -p 6380 -a "$REDIS_PW" GET course:cap:1 2>/dev/null)
echo "selection_count=$CNT (expect 0)  cap:1=$CAP (expect 100)"
