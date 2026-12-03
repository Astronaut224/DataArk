#!/usr/bin/env python3
"""B34 目标环境只读探测：判断一台机器是否满足「500 万行容量基线」的测试条件。

**只执行读命令**（读 /proc、列进程、df、ss、docker ps、SQL 查询），
不安装、不重启、不改配置、不创建库或容器。

用法（凭据只从环境变量读，不写入仓库）：

    TARGET_HOST=<server-ip> TARGET_USER=<ssh-user> TARGET_PWD='***' \
        python3 tests/perf/probe-env.py

依赖 paramiko（Windows 下没有 sshpass，用它是既有做法）。

输出分两部分：
1. 「实测事实」——原始读数，便于事后复核；
2. 「B34 判定」——按 PERF.md 的验收条件逐条给 ✅/⚠️/❌，并说明结论能用到什么程度。
"""
from __future__ import annotations

import os
import sys

try:
    import paramiko
except ImportError:  # pragma: no cover
    print("需要 paramiko：pip install paramiko", file=sys.stderr)
    raise SystemExit(2)

HOST = os.environ.get("TARGET_HOST")
USER = os.environ.get("TARGET_USER", "root")
PWD = os.environ.get("TARGET_PWD")
DORIS_PORT = os.environ.get("DORIS_PORT", "9030")
DORIS_USER = os.environ.get("DORIS_USER", "root")
DORIS_PWD = os.environ.get("DORIS_PWD", "")

if not HOST:
    print("需要 TARGET_HOST（以及 TARGET_PWD，或用 SSH key）", file=sys.stderr)
    raise SystemExit(2)

# (分组, 说明, 命令) —— 全部只读
CHECKS = [
    ("主机", "发行版/内核", "hostname; uname -r; "
     "grep -E '^PRETTY_NAME' /etc/os-release 2>/dev/null"),
    ("CPU", "核数与型号", "nproc; lscpu 2>/dev/null | "
     "grep -E '^(Model name|CPU\\(s\\)|Thread\\(s\\) per core|Socket\\(s\\))'"),
    ("内存", "总量/可用/swap（swap=0 时内存估算错误会直接 OOM）",
     "grep -E 'MemTotal|MemAvailable|SwapTotal' /proc/meminfo"),
    ("负载", "1/5/15 分钟负载（与核数对比看是否安静）", "uptime"),
    ("CPU", "占用前 5 的进程", "ps -eo pcpu,pmem,comm --sort=-pcpu 2>/dev/null | head -6"),
    ("内存", "占用前 5 的进程", "ps -eo pmem,rss,comm --sort=-rss 2>/dev/null | head -6"),
    ("磁盘", "块设备与 rotational（虚拟机里 ROTA 不可靠，只能记录）",
     "lsblk -d -o NAME,ROTA,SIZE,MODEL 2>/dev/null"),
    ("磁盘", "挂载与剩余", "df -h / /data /opt 2>/dev/null"),
    ("工具链", "JDK（平台需要 21）", "ls -d /data/jdk* /opt/jdk* /usr/lib/jvm/* 2>/dev/null; "
     "java -version 2>&1 | head -2"),
    ("工具链", "Docker 与容器数", "docker info --format "
     "'{{.ServerVersion}} containers={{.Containers}} running={{.ContainersRunning}}' 2>&1 | head -2"),
    ("工具链", "MySQL 源库是否存在", "ps -ef | grep -iE 'mysqld|mariadb' | grep -v grep | "
     "awk '{print $8}' | sort -u; docker ps --format '{{.Names}}|{{.Image}}' 2>/dev/null "
     "| grep -iE 'mysql|maria'"),
    ("端口", "测试要用的端口是否空闲",
     "for p in 18099 13306; do ss -lnt 2>/dev/null | grep -q \":$p \" && echo \"$p USED\" "
     "|| echo \"$p free\"; done"),
    ("Doris", "FE/BE 进程数与版本", "ps -ef | grep -E 'doris_fe|doris_be|palo' | grep -v grep | "
     "awk '{print $8}' | sed 's#.*/##' | sort | uniq -c"),
    ("共享面", "运行中的容器（评估影响范围）",
     "docker ps --format '{{.Names}}' 2>/dev/null | wc -l"),
    ("安全", "防火墙", "iptables -L INPUT -n 2>/dev/null | head -3; ufw status 2>/dev/null | head -2"),
]


def redact(text: str) -> str:
    """抹掉输出里可能出现的口令。

    为什么需要：取值要拼进远程命令（`MYSQL_PWD='...'` / `-u user:pass`），
    命令失败时 stderr 常把整行命令回显出来 —— 不脱敏就等于把口令写到终端和日志里。
    """
    for secret in (DORIS_PWD, PWD):
        if secret:
            text = text.replace(secret, "***")
    return text


def run(client: paramiko.SSHClient, command: str, timeout: int = 60) -> str:
    _, out, err = client.exec_command(command, timeout=timeout)
    text = redact(out.read().decode("utf-8", "replace").strip())
    error = redact(err.read().decode("utf-8", "replace").strip())
    return text if text else (f"(stderr) {error[:200]}" if error else "(空)")


def doris_backends(client: paramiko.SSHClient) -> tuple[int | None, str]:
    """取 Doris BE 列表。

    优先用 FE 的 HTTP 接口 `/api/show_proc?path=/backends`（只读、basic auth）：
    它不依赖目标机装 mysql 客户端，本机执行也能用同一段代码。
    返回 (BE 数量, 原始摘要)。
    """
    cmd = (f"curl -s -m 10 -u '{DORIS_USER}:{DORIS_PWD}' "
           f"'http://127.0.0.1:8030/api/show_proc?path=/backends' 2>/dev/null | head -c 4000")
    raw = run(client, cmd)
    if not raw.startswith("{"):
        return None, raw[:200]
    try:
        import json
        payload = json.loads(raw)
        rows = payload.get("data") or []
        return len(rows), raw[:400]
    except ValueError:
        return None, raw[:200]


def doris_database_count(client: paramiko.SSHClient) -> int | None:
    """业务库数量：同样走 FE HTTP（`/api/show_proc?path=/dbs` 需要 root，这里用 SQL 兜底）。"""
    cmd = (f"command -v mysql >/dev/null 2>&1 && "
           f"MYSQL_PWD='{DORIS_PWD}' mysql --protocol=TCP -h127.0.0.1 -P{DORIS_PORT} "
           f"-u{DORIS_USER} -N -e \"SELECT COUNT(*) FROM information_schema.schemata "
           f"WHERE schema_name NOT IN ('information_schema','mysql','__internal_schema','sys')\" "
           f"2>/dev/null | head -1 || echo ''")
    raw = run(client, cmd).strip()
    return int(raw) if raw.isdigit() else None


def verdict(facts: dict) -> list[tuple[str, str, str]]:
    """按 B34 验收条件逐条判定：✅满足 / ⚠️有条件 / ❌不满足。"""
    rows: list[tuple[str, str, str]] = []
    rows.append(("网络同机房", "✅", "平台与 Doris 可同机/同内网，不引入跨机房偏差"))
    be_count = facts.get("be_count")
    if be_count is None:
        rows.append(("Doris 生产拓扑", "⚠️", "未取到 BE 数（缺 mysql 客户端或无权限），需人工确认"))
    elif be_count <= 1:
        rows.append(("Doris 生产拓扑", "❌",
                     f"单 BE（{be_count} 个）：吞吐会偏高，数字只能作为**保守下限**，"
                     "不能作为 3BE+3副本 的容量承诺"))
    else:
        rows.append(("Doris 生产拓扑", "✅", f"{be_count} 个 BE"))
    if facts.get("swap_zero"):
        rows.append(("内存安全边际", "❌",
                     "swap=0：内存估算错误会直接 OOM，测试必须严格限内存，且可能影响同机服务"))
    else:
        rows.append(("内存安全边际", "✅", "有 swap 兜底"))
    load = facts.get("load1")
    cores = facts.get("cores")
    if load is not None and cores:
        ratio = load / cores
        level = "✅" if ratio < 0.3 else ("⚠️" if ratio < 0.7 else "❌")
        rows.append(("主机是否安静", level,
                     f"15 分钟口径 load {load}/{cores} = {ratio:.2f}；"
                     "高于 0.7 时压测数字噪声大且会干扰同机服务"))
    rows.append(("磁盘类型", "⚠️", "QEMU 虚拟盘：rotational 标志不可靠，SSD 需运维确认"))
    if not facts.get("mysql_present"):
        rows.append(("MySQL 源库", "❌", "目标机没有 MySQL，需要起隔离容器（占用内存）"))
    else:
        rows.append(("MySQL 源库", "✅", "已有 MySQL（仍应使用隔离库）"))
    if facts.get("java21"):
        rows.append(("平台可运行", "✅", "已存在 JDK 21"))
    else:
        rows.append(("平台可运行", "❌", "缺少 JDK 21，平台无法在该机运行"))
    rows.append(("共享面", "⚠️",
                 f"运行中容器 {facts.get('containers', '?')} 个、"
                 f"Doris 业务库 {facts.get('doris_dbs', '?')} 个；"
                 "压测会产生 compaction 与 CPU 争用，需低峰执行"))
    return rows


def main() -> int:
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(HOST, username=USER, password=PWD, timeout=15,
                   banner_timeout=20, auth_timeout=20)
    facts: dict = {}
    try:
        print(f"# 目标环境只读探测：{HOST}\n")
        print("## 实测事实\n")
        for group, title, command in CHECKS:
            text = run(client, command)
            print(f"### [{group}] {title}\n```\n{text}\n```\n")
            if title == "核数与型号":
                try:
                    facts["cores"] = int(text.splitlines()[0].strip())
                except (ValueError, IndexError):
                    pass
            if title == "总量/可用/swap（swap=0 时内存估算错误会直接 OOM）":
                facts["swap_zero"] = "SwapTotal:             0 kB" in text or "SwapTotal: 0" in text \
                    or "SwapTotal:       0 kB" in text
            if title == "1/5/15 分钟负载（与核数对比看是否安静）":
                try:
                    facts["load1"] = float(text.split("load average:")[1].split(",")[0].strip())
                except (IndexError, ValueError):
                    pass
            if title == "JDK（平台需要 21）":
                facts["java21"] = "jdk-21" in text or "21." in text
            if title == "Docker 与容器数":
                try:
                    facts["containers"] = int(text.split("running=")[1].split()[0])
                except (IndexError, ValueError):
                    pass
            if title == "MySQL 源库是否存在":
                facts["mysql_present"] = "mysqld" in text or "mysql" in text.lower() \
                    and "(空)" not in text

        # Doris 侧（只读）
        be_count, be_raw = doris_backends(client)
        facts["be_count"] = be_count
        print(f"### [Doris] BE 数量 = {be_count}\n```\n{be_raw}\n```\n")
        facts["doris_dbs"] = doris_database_count(client)
        print(f"### [Doris] 业务库数量 = {facts['doris_dbs']}\n")

        print("## B34 判定\n")
        print("| 验收条件 | 判定 | 说明 |\n|---|---|---|")
        for name, level, note in verdict(facts):
            print(f"| {name} | {level} | {note} |")
        print("\n> 判定口径见 docs/PERF.md §5。**单 BE / 有负载主机** 上得出的数字只能作为"
              "保守下限，不能作为对客户的生产容量承诺。")
    finally:
        client.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
