#!/usr/bin/env python3
"""解析 JMeter JTL(CSV) 输出汇总指标，并追加到 summary.jsonl。

口径：
- QPS = 总请求数 / (最后一个请求完成时间 - 第一个请求开始时间)，不是 JMeter 控制台按秒取整的值
- P50/P95/P99 = 基于每个采样 elapsed(ms) 的线性插值分位数
- 系统错误 = HTTP 非 200 / success=false / 响应体 code=1007 / 无法解析 code
- 业务拒绝（1002/1003/1004/1005/1006 等）是业务正常返回，不计入"错误率"
"""
import csv
import json
import math
import os
import sys
from collections import Counter

sys.path.insert(0, os.path.dirname(__file__))


def percentile(sorted_vals, p):
    if not sorted_vals:
        return None
    k = (len(sorted_vals) - 1) * p
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return sorted_vals[int(k)]
    return sorted_vals[f] + (sorted_vals[c] - sorted_vals[f]) * (k - f)


def main():
    jtl, run = sys.argv[1], sys.argv[2]
    rows = []
    with open(jtl, encoding="utf-8-sig", errors="ignore", newline="") as f:
        for row in csv.DictReader(f):
            if row.get("timeStamp"):
                rows.append(row)

    elapsed = sorted(float(r["elapsed"]) for r in rows)
    codes = Counter(r.get("responseMessage", "") for r in rows)
    http_err = sum(
        1 for r in rows
        if r.get("responseCode") != "200" or str(r.get("success", "")).lower() != "true"
    )
    system_err = http_err + codes.get("1007", 0) + sum(
        v for k, v in codes.items() if not k.isdigit()
    )
    start = min(float(r["timeStamp"]) for r in rows)
    end = max(float(r["timeStamp"]) + float(r["elapsed"]) for r in rows)
    duration_s = (end - start) / 1000.0
    total = len(rows)

    summary = {
        "run": run,
        "total": total,
        "duration_s": round(duration_s, 3),
        "qps": round(total / duration_s, 1) if duration_s > 0 else None,
        "avg_ms": round(sum(elapsed) / total, 1) if total else None,
        "p50_ms": round(percentile(elapsed, 0.50), 1) if total else None,
        "p95_ms": round(percentile(elapsed, 0.95), 1) if total else None,
        "p99_ms": round(percentile(elapsed, 0.99), 1) if total else None,
        "system_errors": system_err,
        "error_rate_pct": round(system_err * 100.0 / total, 3) if total else None,
        "biz_codes": dict(sorted(codes.items(), key=lambda kv: kv[0])),
    }
    print(json.dumps(summary, ensure_ascii=False))
    with open(os.path.join(os.path.dirname(jtl), "summary.jsonl"), "a", encoding="utf-8") as f:
        f.write(json.dumps(summary, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()
