"""把第十八轮进度追加到 DEVELOPMENT-PROGRESS.md（UTF-8 安全）。

背景：PowerShell 的 Add-Content 在本机会把中文写坏（控制台码页），
因此这类含中文的长文本一律用 Python 以 UTF-8 追加。
"""
from __future__ import annotations

import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOC = ROOT / "docs" / "DEVELOPMENT-PROGRESS.md"
MARKER = "### 2026-12-13（第十八轮）"

BLOCK = """
### 2026-12-13（第十八轮）压缩版最终验收与版本收尾（按用户压缩授权执行）

用户明确压缩验收范围：不再机械追求 24h/72h 连续时长，改为**以风险覆盖为核心的针对性验收**，
并要求冻结 V1.1 候选版本、形成可交付部署包。本轮结果：

**① 长稳 14.76 小时**
166 轮采样全部一致；checkpoint 1802/1802/1803 **零失败零恢复**；容器 RestartCount 全 0；
平台 GC 后存活集 23~29 MiB 稳定；JM 元空间 15 小时仅 +9 MiB、Old GC 全程 0 次。
停止走平台 API 正常取消（3 个 run HTTP 200），证据固化在 `docs/evidence/v1.1-20261213/`。
**24h/72h 未完成，按授权延期，不相乘为通过**；交付 `tests/etl-soak/` 可独立执行的长稳工具
（start/status/stop/report，含资源保护告警与"中断不累加时长"）。

**② S2 收口 5/5 通过**（`s2-closure.py`）：重复核对存活集零增长；千万级核对峰值 859 MiB / 3072
且覆盖率 1.0、零截断；并发核对遵守 2 线程池准入；取消后存活集回落；`maxKeys` 不足时必标 truncated。
判据修正：首次跑 FAIL 是因为拿 RSS 当判据（422→773 MiB），而 GC 后存活集 29→29 MiB **零增长**——
与 S2 定性的方法论错误相同，已改为"存活集为主、RSS 只设上限"。

**③ S1 生命周期专项（重大发现）**
- 共享集群：每轮提交 **+26~34 MiB** 元空间（≈ +3900 类），第 6 次提交 `OutOfMemoryError: Metaspace`，
  JM 退出——缺陷复现并量化；
- **新发现：TM 同样中招**。GL5 跑到第 6~7 个作业时 TM 也元空间 OOM（此前只记录 JM 侧）；
- 独立集群：5 轮元空间仅 **+0.04 MiB**、类加载 0 增长、每轮 `clusters 1→0`、`procs 3→1`
  ⇒ **ADR-0062 方案 A 的隔离与回收得到真机验证**；
- 附带发现：专属 JM ≤512m 起不来（Flink 要求 Total Flink Memory ≥ Off-heap 128m，可行下限约 704m）；
  `/api/v1/engine/clusters` 的 instances 累积 DESTROYED 记录（实测 40 条）无清理窗口。

**④ GL5 最终构建复核 10/12**
9 项删除语义直接通过（含**保存点生成 + 从保存点恢复 201**——早前"卡 STOPPING"实为 JM/TM
处于元空间崩溃边缘的假象，在 1024m 元空间下自愈，结论据此更正）；
#8 判据有竞态（先停实时再补数、2s 后删源行，通过与否取决于时序）；
#10/#11 因**单 TM 拓扑**下 kill 唯一 TM 使 slot 归零，作业 10×10s 重试耗尽而 FAILED
（`NoResourceAvailableException`）⇒ 生产必须 ≥2 TM，已写入部署建议。

**⑤ 主动风险验证**（不依赖长时间运行）
日志轮转 Docker `max-size=50m × max-file=5`（单容器硬上限 250 MB）；SQLite 元数据库主库 3.00 MiB、
**WAL 3.96 MiB**、`auto_vacuum=0`、freelist 1.31 MiB，`sync_audit_log` 2148 行只增，
`audit-retention.sh` dry-run 可用；checkpoint 未配 storage ⇒ 不落盘无堆积（长稳累计 1800+ 零失败）；
跨日 TIME 模式分 3 片补数，目标端总数与逐日行数均与源端一致。

**⑥ 回归与收尾**
后端 **810/810**、前端 **319/319**、`pnpm typecheck`/`build` 全通过。
容器上限再次修正（FE 2560m 跑到 98% ⇒ 3584m；补上 TM 上限）；
保存点目录补齐到平台/JM/TM **三方共享**（原来只有平台挂载）。

**五级分类结论**：已通过（功能类全部）/ 部分通过（GL5 12 项中 10 项、S1 专项、GL14）/
未通过（GL5 #10-#11 单 TM 拓扑、S1 共享集群长期运行）/ 延期（24h、72h）/ 不适用（GL8、GL13、列级删除）。
发布层级：**内部测试达到、受控试用达到（有条件）、正式生产发布未达到**。
"""


def main() -> None:
    text = DOC.read_text(encoding="utf-8")
    if MARKER in text:
        # 已经追加过（可能带乱码）：从该标记处截断，重新追加正确版本
        text = text[: text.index(MARKER)].rstrip() + "\n"
    DOC.write_text(text + BLOCK, encoding="utf-8", newline="\n")
    check = DOC.read_text(encoding="utf-8")
    assert MARKER in check and "单 TM 拓扑" in check
    print(f"appended; file bytes={len(DOC.read_bytes())}")


if __name__ == "__main__":
    main()
