"""更新 ETL-HANDOFF.md 的头部状态区（V1.1 压缩版验收结论）。

只替换文档开头到 "## 2. Git 状态" 之前的一段，保留后面所有历史内容。
用 Python 写，避免 PowerShell 破坏中文编码。
"""
from __future__ import annotations

import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOC = ROOT / "docs" / "ETL-HANDOFF.md"
ANCHOR = "## 2. Git 状态"

HEADER = """# ETL 开发交接（截至 2026-12-13 · V1.1 压缩版最终验收）

> 本文档给"接手的人"看：现在到哪一步、下一步做什么、哪里还有坑。
> 更完整的结论看 [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（五级分类）与
> [ETL-G-GATE](ETL-G-GATE.md)（门禁台账）。

## 1. 一句话状态

**功能类验收全部通过，时间类验收按授权延期，可进入受控试用。**

- 功能面：并行度 > 1 静默丢增量已修复（放开到 1~4）、GL5 删除语义 9 项直接通过、
  GL10 千万级（实时/补数/核对）全部通过、S2 平台内存定性并整改（存活集峰值 −73%）。
- 时间面：**14.76 小时长稳实测通过**（一致性 166/166 轮、checkpoint 1802 次零失败、容器 0 重启）；
  **24h/72h 连续运行未完成**（授权明确延期），已交付可独立执行的长稳工具 `tests/etl-soak/`。
- 未通过：GL5 #10/#11（单 TM 拓扑下 TM 失效后作业恢复，`NoResourceAvailableException`）、
  S1 共享集群长期运行（每次提交 +26~34 MiB 元空间，约 6~8 次提交必崩）。
- 生产开关：`dataark.etl.enabled` **保持 `false`**，由发布负责人确认后开启。
- 交付包：`dist/dataark-etl-0.3.0-<sha>.tar.gz`（含 BUILD-INFO.txt 与 sha256）。

**三条最重要的运维前提（不看会踩）**：
1. **容器内存上限必须 ≥ 组件自报进程内存**（FE 给 1500m 会跑到 1497/1500；JM/TM 同理）；
2. **TM 至少 2 个**（单 TM 时 kill 它就等于集群无 slot，作业重试耗尽而失败）；
3. **共享集群必须开 checkpoint 且元空间 ≥1024m**（checkpoint 不开则并行度 > 1 静默丢增量；
   元空间 256m 时约 6~8 次作业提交就 OOM，且 **JM 与 TM 都会崩**）。

## 2. 本轮（2026-12-13）新增/更正的事实

| 事实 | 说明 |
|---|---|
| S1 影响面**扩大** | 不只 JM：TM 也会 `OutOfMemoryError: Metaspace`（GL5 跑到第 6~7 个作业时实测） |
| 保存点能力**更正为可用** | 早前"卡在 STOPPING"是 JM/TM 处于元空间崩溃边缘的表现；1024m 下生成保存点 + 从保存点恢复均通过。**但保存点目录必须平台/JM/TM 三方共享** |
| 专属集群**最小内存** | JM ≤512m 起不来（Total Flink Memory 64mb < Off-heap 128mb）；可行下限约 704m，实践取 1024m |
| 专属集群**隔离有效** | 5 轮元空间仅 +0.04 MiB、类加载 0 增长、每轮 clusters 1→0 / 进程 3→1 |
| 专属集群**记录累积** | `/api/v1/engine/clusters` 的 instances 保留 DESTROYED 记录（实测 40 条），无清理窗口 |
| SQLite 元数据 | 主库 3.00 MiB、**WAL 3.96 MiB**、`auto_vacuum=0`、freelist 1.31 MiB；审计 2148 行只增 |
| 日志轮转 | Docker `max-size=50m × max-file=5` ⇒ 单容器硬上限 250 MB，不会无限增长 |

"""


def main() -> None:
    text = DOC.read_text(encoding="utf-8")
    if ANCHOR not in text:
        raise SystemExit(f"找不到锚点：{ANCHOR}")
    tail = text[text.index(ANCHOR):]
    DOC.write_text(HEADER + tail, encoding="utf-8", newline="\n")
    print(f"updated; bytes={len(DOC.read_bytes())}")


if __name__ == "__main__":
    main()
