"""重写 compose.mem-limit.yml（一次性维护脚本，可保留作为记录）。

为什么需要它：该文件的中文注释曾被 PowerShell Set-Content 以非 UTF-8 编码写坏
（YAML 仍能解析，但注释变乱码）。这里用 Python 直接写 UTF-8 字节，保证内容正确。
"""
from __future__ import annotations

import pathlib

CONTENT = """# 资源保护 override：给 loop 栈的关键组件设 cgroup 内存上限。
#
# 为什么要单独一个文件：`mem_limit: ${VAR:-}` 在空值时 compose 直接报
# "invalid size"，所以不能写进基础 compose 当"可选开关"。
#
# 背景（2026-12-13 实测三次）：本机 WSL2 默认最多拿宿主内存的 50%（约 16 GiB），
# 而基础 compose 里 `taskmanager.memory.process.size` 默认 8192m × 2 个 TM = 16 GiB，
# 再叠加 Doris BE/FE、MySQL 与平台进程 ⇒ Docker 引擎整体崩溃（不是容器 OOM，
# 是 WSL 虚拟机被压垮，宿主侧 docker 直接连不上 npipe）。
#
# 一致性铁律（2026-12-13 实测踩过）：容器上限必须 ≥ 组件自报的进程内存
#   - Flink JM/TM：jobmanager/taskmanager.memory.process.size（compose.loop.yml 固定 2048m）
#   - Doris FE：fe.conf 的 JVM 堆（默认 2g）
#   - Doris BE：mem_limit（BE 自己按物理内存比例规划）
# 给得比自报值小，进程会被 cgroup 直接 OOM kill，而日志里只看到"进程没了"。
# 实测：FE 给 1500m 时稳定跑在 1497/1500（临界）；给 2560m 时又跑到 2519/2560（98%），
# 因此 FE 下限按 3.5g 给；JM 给 1500m 时 1139/1500（76%）。
#
# 用法（隔离测试环境）：
#   DATAARK_LOOP_SERVER_MEM_LIMIT=3g DATAARK_LOOP_BE_MEM_LIMIT=3g \\
#   docker compose --env-file .loop/compose.env -f deploy/compose/compose.loop.yml \\
#     -f deploy/compose/compose.mem-limit.yml up -d
#
# 取值依据（实测峰值）：平台核对 2 并发 × 50 万键 ≈ 1.8 GiB（改造后 0.79~1.3 GiB）、
# Doris BE 千万级补数 ≈ 2.9 GiB、千万级核对 ≈ 1.6~2.2 GiB、FE 稳态 ≈ 2.6 GiB。
services:
  dataark-server:
    # 平台容器上限；JVM 的 -XX:MaxRAMPercentage=70 会按这个上限算堆（而不是整机）
    mem_limit: ${DATAARK_LOOP_SERVER_MEM_LIMIT:-3g}

  taskmanager:
    # 必须 >= taskmanager.memory.process.size（compose.loop.yml 里 2048m）
    mem_limit: ${DATAARK_LOOP_TM_MEM_LIMIT:-2560m}

  doris-be:
    # Doris BE 是千万级核对/补数里最容易吃内存的组件（MemTracker/查询/Compaction 都在这里）
    mem_limit: ${DATAARK_LOOP_BE_MEM_LIMIT:-3g}

  doris-fe:
    # FE 的 JVM 堆默认 2g，加元数据/连接后实测能到 2.6 GiB ⇒ 上限给 3.5g
    mem_limit: ${DATAARK_LOOP_FE_MEM_LIMIT:-3584m}

  flink-jm:
    # 必须 >= jobmanager.memory.process.size（2048m），否则 JVM 会被 cgroup OOM kill
    mem_limit: ${DATAARK_LOOP_JM_MEM_LIMIT:-2560m}
"""


def main() -> None:
    path = pathlib.Path(__file__).resolve().parents[2] / "deploy/compose/compose.mem-limit.yml"
    path.write_text(CONTENT, encoding="utf-8", newline="\n")
    data = path.read_bytes()
    data.decode("utf-8")  # 立刻自检：必须能以 UTF-8 解码
    print(f"written {path} ({len(data)} bytes)")
    for line in CONTENT.splitlines():
        if "mem_limit" in line:
            print("  " + line.strip())


if __name__ == "__main__":
    main()
