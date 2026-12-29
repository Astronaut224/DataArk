"""把 ETL-HANDOFF.md 的 §4「未完成 / 求决策」替换为 2026-12-29 现状。

用法：python update-handoff-s4.py
"""
from __future__ import annotations

import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOC = ROOT / "docs" / "ETL-HANDOFF.md"

NEW_S4 = """## 4. 未完成 / 待决策（截至 2026-12-29）

> 状态口径以 [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（五级分类）为准。
> 12-12 以前的条目（GL5 根因分析等）仍可在 [DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md) 与
> [ETL-G-GATE](ETL-G-GATE.md) 检索。**后续开发计划见 [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md)。**

### 4.1 生产开关（仍未到开启条件）

- `dataark.etl.enabled` **生产必须保持 `false`**；受控试用可按环境开启。
  开启需**同时**确认 `.env` 与 compose 透传（`DATAARK_ETL_ENABLED` / `DATAARK_ETL_L4_MODE`），
  见 [DEPLOY-CROSS-NET](DEPLOY-CROSS-NET.md) 坑 4。
- 达到"正式生产发布"仍缺：① 24h/72h 连续长稳（已延期，工具 `tests/etl-soak/`）；
  ② S1 长期处置落地（默认走专属集群或定期重启）；③ GL5 #10/#11 在 ≥2 TM 拓扑下复验；
  ④ HA 与生产容量验证。

### 4.2 GL5（10/12，2 项未通过）

- 9 项删除语义直接通过（含保存点恢复后删除）；#8 判据竞态（先停实时再补数、2s 后删源行）
  应改为"先删再补"的确定性顺序。
- **#10/#11 未通过**：单 TM 拓扑下 kill 唯一 TM ⇒ slot 归零 ⇒ `NoResourceAvailableException`，
  作业 10×10s 重试耗尽而 FAILED。**生产须 ≥2 TM**，并在多 TM 下复验。

### 4.3 S1（共享集群元空间残留）

- 共享集群：每轮提交 **+26~34 MiB**（JM 与 TM 各一份），约 6~8 次提交 OOM；**缺陷未修复**。
- 独立集群（ADR-0062）：5 轮 **+0.04 MiB**、类加载 0 增长、`clusters 1→0`、`procs 3→1` ——
  隔离与回收已验证。
- 建议：默认/长周期任务走专属集群；共享集群需 ≥1024m 元空间 + 定期重启 + 提交次数配额。
- 遗留：`/api/v1/engine/clusters` 的 `instances` 累积 DESTROYED 记录（实测 40 条）无清理窗口。

### 4.4 后续开发

见 [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md)：批次 R（可靠性收尾）、A/B/C/D（表达式与类型扩展）、
E（多表/高级，需单独立项）、F（产品化）。

---

"""


def main() -> None:
    text = DOC.read_text(encoding="utf-8")
    start = text.index("## 4. 未完成 / 求决策（按优先级）")
    end = text.index("## 5. 测试命令与最新结果")
    text = text[:start] + NEW_S4 + text[end:]
    DOC.write_text(text, encoding="utf-8", newline="\n")
    check = DOC.read_text(encoding="utf-8")
    assert "截至 2026-12-29" in check and "ETL-NEXT-PLAN" in check
    print("handoff s4 updated; bytes=", len(DOC.read_bytes()))


if __name__ == "__main__":
    main()
