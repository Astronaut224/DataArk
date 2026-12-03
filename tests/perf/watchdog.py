#!/usr/bin/env python3
"""压测看门狗：盯着**目标机**的 load 与可用内存，超阈值就中止压测。

为什么需要它：B34 的目标机是共享测试机（31 个在用容器、51 个 Doris 业务库、swap=0）。
压测本身会推高唯一 BE 的 compaction 与 CPU；一旦把机器拖垮，受害的是别人的服务。
PERF.md §5.4 要求「全程监控 load 与可用内存，超阈值立即中止」——本脚本就是那条的执行体。

判定口径（**相对基线**，不是绝对值）：
  目标机本来就忙（实测 load1 约 10 / 8 核），用绝对阈值会一上来就误杀。
  所以先采样若干次得到基线，之后按「基线 + 余量」判定：
    * load1 > 基线 + load_delta（默认 6）连续 2 次 → 中止
    * MemAvailable < mem_floor_mb（默认 6144）1 次 → 中止（swap=0，内存见底就是 OOM 前兆）

中止动作：按 pid 杀掉平台进程（驱动 Doris 写入的就是它），并写 abort 标记文件；
压测进程随后会因 API 不可用而失败退出，run.sh 的 trap 负责清理 Doris 测试库与容器。

凭据只从环境变量读（TARGET_PWD / DORIS_PWD 等），不落仓库、不打印。

用法：
    python tests/perf/watchdog.py --host <server-ip> --user <ssh-user> \
        --pidfile tests/perf/.work/platform.pid --csv /tmp/watch.csv \
        --abort-file /tmp/watchdog.abort --stop-file /tmp/watchdog.stop
"""
from __future__ import annotations

import argparse
import csv
import os
import platform
import subprocess
import sys
import time

def _paramiko():
    """只在需要 SSH 时才导入：--local 模式不依赖 paramiko。"""
    try:
        import paramiko  # noqa: PLC0415 - 有意延迟导入
        return paramiko
    except ImportError:  # pragma: no cover
        print("需要 paramiko：pip install paramiko", file=sys.stderr)
        raise SystemExit(2)

SAMPLE_CMD = (
    "cat /proc/loadavg; "
    "grep -E '^MemAvailable:' /proc/meminfo; "
    "nproc"
)


def log(msg: str) -> None:
    print(f"[watchdog] {msg}", flush=True)


def kill_pid(pid: int) -> None:
    """按 pid 中止平台进程（Windows 用 taskkill，POSIX 用 kill -TERM）。"""
    try:
        if platform.system() == "Windows":
            subprocess.run(["taskkill", "/F", "/PID", str(pid)],
                           capture_output=True, check=False)
        else:
            os.kill(pid, 15)
        log(f"已请求终止平台进程 pid={pid}")
    except Exception as error:  # noqa: BLE001 - 中止路径要尽力而为
        log(f"终止平台进程失败（pid={pid}）：{error}")


def sample_local() -> tuple[float, float, float, int, int]:
    """在本机读 /proc（压测与服务同机时用：不占 SSH、不受我的连接影响）。"""
    with open("/proc/loadavg", encoding="utf-8") as handle:
        parts = handle.read().split()
    load1, load5, load15 = float(parts[0]), float(parts[1]), float(parts[2])
    mem_mb = 0
    with open("/proc/meminfo", encoding="utf-8") as handle:
        for line in handle:
            if line.startswith("MemAvailable:"):
                mem_mb = int(line.split()[1]) // 1024
                break
    return load1, load5, load15, mem_mb, os.cpu_count() or 1


def sample(client) -> tuple[float, float, float, int, int]:
    """读一次目标机读数：load1/5/15、MemAvailable(MB)、核数。"""
    _stdin, stdout, _stderr = client.exec_command(SAMPLE_CMD, timeout=20)
    out = stdout.read().decode("utf-8", "replace")
    load1 = load5 = load15 = 0.0
    mem_mb = 0
    cores = 1
    for line in out.splitlines():
        line = line.strip()
        if not line:
            continue
        if line[0].isdigit() and "." in line and " " in line:
            parts = line.split()
            if len(parts) >= 3:
                load1, load5, load15 = (float(parts[0]), float(parts[1]), float(parts[2]))
        elif line.startswith("MemAvailable:"):
            mem_mb = int(line.split()[1]) // 1024
        elif line.isdigit():
            cores = int(line)
    return load1, load5, load15, mem_mb, cores


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", help="目标机地址；配合 --local 时可省略")
    parser.add_argument("--local", action="store_true",
                        help="在本机读 /proc（压测与服务同机时使用）")
    parser.add_argument("--user", default="root")
    parser.add_argument("--interval", type=int, default=25, help="采样间隔（秒）")
    parser.add_argument("--baseline-samples", type=int, default=4, help="取基线的样本数")
    parser.add_argument("--load-delta", type=float, default=6.0,
                        help="允许比基线高出的 load1（连续 2 次超限才中止）")
    parser.add_argument("--load-ceiling", type=float, default=0,
                        help="绝对上限（>0 时生效）：load1 超过它立即中止")
    parser.add_argument("--mem-floor-mb", type=int, default=6144)
    parser.add_argument("--pidfile", required=True)
    parser.add_argument("--csv", required=True)
    parser.add_argument("--abort-file", required=True)
    parser.add_argument("--stop-file", required=True)
    args = parser.parse_args()

    client = None
    if not args.local:
        if not args.host:
            print("[watchdog] 非 --local 模式需要 --host", file=sys.stderr)
            return 2
        paramiko = _paramiko()
        client = paramiko.SSHClient()
        client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
        try:
            client.connect(args.host, username=args.user, password=os.environ.get("TARGET_PWD"),
                           timeout=15, banner_timeout=20, auth_timeout=20)
        except Exception as error:  # noqa: BLE001
            print(f"[watchdog] 无法连接目标机：{error}", file=sys.stderr)
            return 2

    baseline_samples: list[float] = []
    baseline_load = None
    breach_streak = 0
    rows: list[list[object]] = []

    where = "本机 /proc" if args.local else args.host
    log(f"开始监控 {where}（间隔 {args.interval}s，内存地板 {args.mem_floor_mb}MB）")
    try:
        while True:
            if os.path.exists(args.stop_file):
                log("收到停止信号，退出监控")
                break
            try:
                load1, load5, load15, mem_mb, cores = (
                    sample_local() if args.local else sample(client))
            except Exception as error:  # noqa: BLE001 - 采样失败不中止压测
                log(f"采样失败（忽略本次）：{error}")
                time.sleep(args.interval)
                continue

            if baseline_load is None:
                baseline_samples.append(load1)
                if len(baseline_samples) >= args.baseline_samples:
                    baseline_load = sum(baseline_samples) / len(baseline_samples)
                    log(f"基线确定：load1≈{baseline_load:.2f}，"
                        f"中止线≈{baseline_load + args.load_delta:.2f}")
                time.sleep(args.interval)
                continue

            limit = baseline_load + args.load_delta
            if args.load_ceiling > 0:
                limit = min(limit, args.load_ceiling)

            breached_load = load1 > limit
            breached_mem = mem_mb < args.mem_floor_mb
            breach_streak = breach_streak + 1 if breached_load else 0

            rows.append([time.strftime("%H:%M:%S"), round(load1, 2), round(load5, 2),
                         round(load15, 2), mem_mb, cores, "LOAD" if breached_load else "",
                         "MEM" if breached_mem else ""])
            log(f"load1={load1:.2f}（线 {limit:.2f}）/ 可用内存 {mem_mb}MB"
                + ("  ⚠负载超线" if breached_load else "")
                + ("  ⚠内存见底" if breached_mem else ""))

            abort_reason = ""
            if breached_mem:
                abort_reason = f"可用内存 {mem_mb}MB 低于地板 {args.mem_floor_mb}MB"
            elif breach_streak >= 2:
                abort_reason = f"load1 连续 {breach_streak} 次超过 {limit:.2f}"

            if abort_reason:
                log(f"中止压测：{abort_reason}")
                pid = 0
                try:
                    with open(args.pidfile, encoding="utf-8") as handle:
                        pid = int(handle.read().strip() or 0)
                except Exception:  # noqa: BLE001
                    pid = 0
                if pid:
                    if args.local:
                        kill_pid(pid)
                    else:
                        try:
                            _i, o, _e = client.exec_command(f"kill -TERM {pid}", timeout=20)
                            o.channel.recv_exit_status()
                            log(f"已请求远端终止平台进程 pid={pid}")
                        except Exception as error:  # noqa: BLE001
                            log(f"远端终止失败（pid={pid}）：{error}")
                with open(args.abort_file, "w", encoding="utf-8") as handle:
                    handle.write(abort_reason + "\n")
                break

            time.sleep(args.interval)
    finally:
        if client is not None:
            client.close()
        with open(args.csv, "w", encoding="utf-8", newline="") as handle:
            writer = csv.writer(handle)
            writer.writerow(["time", "load1", "load5", "load15", "mem_avail_mb",
                             "cores", "load_breach", "mem_breach"])
            writer.writerows(rows)
        log(f"采样明细已写入 {args.csv}（{len(rows)} 条）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
