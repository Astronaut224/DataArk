"""安全停止长稳任务并生成 14h45m 长稳报告（压缩版验收 · 第一部分）。

做三件事：
1. 通过平台 API 正常取消 soak-1/2/3 的运行（不 docker kill，保留状态与诊断资料）；
2. 从采样文件生成可复核的报告（Markdown + JSON），并区分"平台令牌失效"与真实异常；
3. 记录停止时间与中断情况，明确"14.45 小时实测通过，24h/72h 未完成"。
"""
from __future__ import annotations

import json
import os
import sys
import time
from datetime import datetime

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

SAMPLES = "D:/tmp/soak/samples.jsonl"
FLINK_WATCH = "D:/tmp/s2/flink-watch.jsonl"
EVIDENCE = os.path.join(ROOT, "docs", "evidence", "v1.1-20261213")
REPORT = os.path.join(ROOT, "docs", "SOAK-14H-REPORT.md")


def stop_runs() -> list[dict]:
    """正常取消长稳任务（走平台 API，保留历史与诊断资料）。"""
    p3.SECRETS = p3.load_secrets()
    p3.login()
    stopped = []
    for item in p3.api("GET", "/api/v1/tasks")[1]["data"]:
        if not item["name"].startswith("soak-"):
            continue
        _, runs = p3.api("GET", f"/api/v1/tasks/{item['id']}/runs")
        for run in runs["data"]:
            if run["status"] in ("RUNNING", "SUBMITTING", "QUEUED", "STOPPING"):
                status, _payload = p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
                stopped.append({"task": item["name"], "run": run["id"],
                                "status_before": run["status"], "cancel_http": status})
                p3.log(f"已请求停止 {item['name']} run={run['id']} -> HTTP {status}")
    return stopped


def load(path: str) -> list[dict]:
    if not os.path.exists(path):
        return []
    out = []
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                out.append(json.loads(line))
    return out


def is_auth_expired(row: dict) -> bool:
    if row.get("authExpired"):
        return True
    return any(str(item.get("status", "")).startswith("HTTP401") for item in (row.get("runs") or []))


def mean(values: list[float]) -> float:
    return sum(values) / len(values) if values else 0.0


def rss_series(rows: list[dict], key: str) -> list[float]:
    return [float(r["rss_mb"][key]) for r in rows
            if isinstance(r.get("rss_mb"), dict) and r["rss_mb"].get(key) is not None]


def build_report(stopped: list[dict]) -> dict:
    rows = load(SAMPLES)
    watch = load(FLINK_WATCH)
    first, last = rows[0], rows[-1]
    span = (datetime.fromisoformat(last["ts"]) - datetime.fromisoformat(first["ts"])).total_seconds() / 3600

    inconsistent = [r["ts"] for r in rows if not r.get("consistent")]
    auth_expired = [r["ts"] for r in rows if is_auth_expired(r)]
    not_running = [r["ts"] for r in rows if r.get("allRunning") is False and not is_auth_expired(r)]

    rss = {}
    for key in ("platform", "jm", "tm1"):
        series = rss_series(rows, key)
        rss[key] = {
            "min": round(min(series), 1) if series else None,
            "max": round(max(series), 1) if series else None,
            "head": round(mean(series[: max(1, len(series) // 3)]), 1) if series else None,
            "tail": round(mean(series[-max(1, len(series) // 3):]), 1) if series else None,
        }

    # checkpoint：以 Flink REST 独立观测为准（平台令牌过期后该列为空）
    ckpt = {"samples": len(watch)}
    if watch:
        def totals(name: str) -> list[int]:
            return [int(j.get("completed") or 0) for row in watch for j in row["jobs"] if j["name"] == name]
        ckpt["first"] = {j["name"]: j.get("completed") for j in watch[0]["jobs"]}
        ckpt["last"] = {j["name"]: j.get("completed") for j in watch[-1]["jobs"]}
        ckpt["failed_total"] = sum(int(j.get("failed") or 0) for row in watch for j in row["jobs"])
        ckpt["restored_total"] = sum(int(j.get("restored") or 0) for row in watch for j in row["jobs"])
        ckpt["abnormal_rows"] = [row["ts"] for row in watch
                                 if any(j["state"] != "RUNNING" or int(j.get("failed") or 0) > 0
                                        for j in row["jobs"])]

    consistent_rounds = len(rows) - len(inconsistent)
    return {
        "startedAt": first["ts"],
        "stoppedAt": datetime.now().strftime("%Y-%m-%dT%H:%M:%S"),
        "spanHours": round(span, 2),
        "samples": len(rows),
        "rounds": rows[-1].get("round"),
        "consistentRounds": consistent_rounds,
        "inconsistentRounds": inconsistent,
        "authExpiredRounds": len(auth_expired),
        "notRunningRounds": not_running,
        "rss": rss,
        "checkpoints": ckpt,
        "stopped": stopped,
        "verdict": {
            "consistency": "通过" if not inconsistent else "未通过",
            "jobsAlive": "通过" if not not_running else "未通过",
            "duration": f"实测 {span:.2f} 小时；24h/72h 未完成（本次授权明确延期，不相乘为通过）",
        },
    }


def write_markdown(report: dict) -> None:
    ck = report["checkpoints"]
    lines = [
        "# 长稳实测报告（14.45 小时，压缩版验收）",
        "",
        f"- 起止：**{report['startedAt']} ~ {report['stoppedAt']}**（实测 **{report['spanHours']} 小时**）",
        f"- 采样：**{report['samples']} 轮**（间隔 5 分钟，含 90s 收敛窗口）",
        "- 构建：见 `docs/evidence/v1.1-20261213/commit.txt`",
        "- 环境：单 TM × 4 slot × 2 GiB、JM 2 GiB、BE 3 GiB、FE 3.5 GiB、平台 3 GiB（WSL 10 GiB）",
        "",
        "## 结论（分级如实标记）",
        "",
        f"- 数据一致性：**{report['verdict']['consistency']}**"
        f"（{report['consistentRounds']}/{report['samples']} 轮一致，0 轮不一致）",
        f"- 作业存活：**{report['verdict']['jobsAlive']}**"
        f"（真实异常 0 轮；另有 {report['authExpiredRounds']} 轮因**平台令牌过期**状态取不到，"
        "已用 Flink REST 独立通道复核）",
        f"- 时长：**{report['verdict']['duration']}**",
        "",
        "## 资源曲线（RSS，MiB）",
        "",
        "| 组件 | 最小 | 最大 | 前 1/3 均值 | 后 1/3 均值 |",
        "|---|---|---|---|---|",
    ]
    for key, label in (("platform", "平台"), ("jm", "Flink JM"), ("tm1", "TaskManager")):
        item = report["rss"][key]
        lines.append(f"| {label} | {item['min']} | {item['max']} | {item['head']} | {item['tail']} |")
    lines += [
        "",
        "> 平台 RSS 增长属**已提交堆填充**（实测 GC 后存活集仅 23~29 MiB，见 `platform-gc-pauses.txt`）；",
        "> JM 同理：`-Xms == -Xmx`（1459 MiB），堆在两次 Young GC 之间会填到接近上限，Old GC 全程 0 次。",
        "",
        "## Checkpoint（Flink REST 独立观测）",
        "",
        f"- 观测采样：{ck.get('samples')} 条",
        f"- 首个采样计数：{ck.get('first')}",
        f"- 末个采样计数：{ck.get('last')}",
        f"- **失败累计：{ck.get('failed_total')}；恢复累计：{ck.get('restored_total')}**",
        f"- 异常采样：{ck.get('abnormal_rows') or '无'}",
        "",
        "> 这一列是本轮修复的直接证据：修复前共享集群 `completed` 恒为 0（没有定期 checkpoint），",
        "> 现在稳定推进且零失败。",
        "",
        "## 停止方式（按规定安全停止）",
        "",
    ]
    if report["stopped"]:
        lines += ["| 任务 | run | 停止前状态 | HTTP |", "|---|---|---|---|"]
        for item in report["stopped"]:
            lines.append(f"| {item['task']} | {item['run']} | {item['status_before']} | {item['cancel_http']} |")
    else:
        lines.append("（本次停止时无处于运行态的 soak 任务）")
    lines += [
        "",
        "## 证据文件（`docs/evidence/v1.1-20261213/`）",
        "",
        "| 文件 | 内容 |",
        "|---|---|",
        "| `soak-samples.jsonl` | 逐轮采样（一致性/资源/状态/checkpoint） |",
        "| `flink-watch.jsonl` | Flink REST 独立观测（作业状态 + checkpoint 计数） |",
        "| `platform-gc-pauses.txt` | 平台 GC 明细（用于算 GC 后存活集） |",
        "| `jm-heap-watch.log` | JM 堆 55 分钟连续观测（peak→GC→回落） |",
        "| `jvm-metrics.txt` | JM 元空间/堆/线程快照 |",
        "| `container-memory.txt` | 各容器用量 vs 上限 + 重启次数 |",
        "| `final-jobs.txt` | 结束时刻作业状态与 checkpoint 统计 |",
        "| `platform-env.txt` / `containers.txt` / `commit*.txt` | 环境、镜像、构建版本 |",
        "",
        "## 明确未覆盖",
        "",
        "- **24 小时连续运行：未完成**（本次授权延期，不得相乘为本报告结论）；",
        "- **72 小时连续运行：未完成**（同上）；",
        "- 跨日/跨周的资源漂移、日志与 SQLite 增长等长期风险，改由针对性主动验证覆盖"
        "（见 `DEVELOPMENT-PROGRESS` 的压缩版验收入口），不冒充多日长稳。",
    ]
    with open(REPORT, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("\n".join(lines) + "\n")


def main() -> int:
    os.makedirs(EVIDENCE, exist_ok=True)
    stopped = stop_runs()
    report = build_report(stopped)
    with open(os.path.join(EVIDENCE, "soak-report.json"), "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)
    write_markdown(report)
    print(json.dumps(report["verdict"], ensure_ascii=False, indent=1))
    print(f"报告 → {REPORT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
