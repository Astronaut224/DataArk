"""追加第十九轮进度（2026-12-29）：进度复核 + ETL 后续开发计划。

用 Python 写 UTF-8，避免 PowerShell 控制台码页破坏中文。
"""
from __future__ import annotations

import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOC = ROOT / "docs" / "DEVELOPMENT-PROGRESS.md"
MARKER = "### 2026-12-29（第十九轮）"

BLOCK = """
### 2026-12-29（第十九轮）进度复核 + ETL 后续开发计划

**复核（以 git 与实测为准）**：自 12-13 第十八轮后，仓库只有两笔提交（均为 12-14）：
`95f9c30` 给部署版 compose 补 ETL 开关透传（`DATAARK_ETL_ENABLED` / `DATAARK_ETL_L4_MODE`）、
`b4ca94d` 部署手册补「坑 4」。**功能代码未变**，当前基线 `b4ca94d`。
12-14 在测试环境打开 `dataark.etl.enabled`（受控试用），并验证：能力清单 200 `enabled:true`、
`/etl/validate` 越过闸门进入静态校验；**生产开关仍为 `false`**。

**发现文档滞后**：`ETL-PLAN.md` §0.0 阶段状态停在 12-11、`ETL-HANDOFF.md` §4 停在 12-12
（仍写"GL10 暂缓、S1 等授权"），与 12-13 结论冲突。本轮已同步：
- `ETL-PLAN.md`：头部状态与 §0.0 加 12-29 补注（并行度已修复、GL10 千万级/GL5 10-12/S1/长稳以 READINESS 为准）；
- `ETL-HANDOFF.md`：§4 重写为截至 12-29 的待决策（含 GL5 #10/#11、S1、生产开关条件），§5 测试数改为 810/319；
- `ETL-RELEASE-READINESS.md`：新增 §7「ETL 当前能力边界与后续计划」并链到新文档。

**新增 `docs/ETL-NEXT-PLAN.md`（后续开发计划）**，以代码与能力清单实测为边界：
- 当前只开放 `ROUND` / `UPPER` 两个函数、`INT/BIGINT/DECIMAL/VARCHAR` 四类类型；
  语法只支持列/字面量/`+ - * /`/比较/AND OR/CAST/CASE；不支持 `IN`、`LIKE`、`IS NULL`、`BETWEEN`、`NOT`；
  F1–F6：子查询/JOIN/窗口/聚合/正则/日期函数、IN 列表、可空列算术、裸除法、数值转字符串、过滤引用计算列；
  引擎 `SqlType` 无日期类型（日期列只能直通）；无多表 JOIN / SQL 任务 / UDF / 自动建表。
- 局限的根因是**双引擎语义一致**（实时 CDC 与 MySQL 补数必须算出同一值）+ AST 唯一真源 + 安全边界，
  **验证工作量而非代码量**；所以只能按白名单逐项开放。
- 计划分 7 批：**R** 可靠性收尾（S1 默认专属集群、多 TM 下复验 GL5 #10/#11、24h/72h 长稳、HA、开关分级）→
  **A** 字符串/NULL/数值/语法基础扩展 → **B** 字符串进阶、IN/BETWEEN、过滤引用计算列 → **C** 时间类型与函数（先出时区 ADR）→
  **D** 类型扩展 → **E** 多表/SQL/聚合/UDF/软删除重建（需单独立项，不在本计划承诺）→ **F** 产品化与运维；
  并写明"明确不做"（任意 SQL 文本、非确定函数/正则、自动 TRUNCATE/改列、UDF、未验证先开）。
- 立即可做的低成本项：**`capabilities.forbidden`（F1–F6）已由接口返回、前端类型里有，但
  `EtlConfigPanel` 只渲染 `functions` 与 `limits`，没有展示 forbidden** → 前端把能力边界常驻显示即可，
  这正对应"用户觉得局限大"的感受来源；另建议把能力边界写进任务编辑页提示与操作手册。

**未变更**：本轮只改文档与新增计划，未改代码、未跑回归（沿用 12-13 的 810/319 与 12-13 验收结论）。
"""


def main() -> None:
    text = DOC.read_text(encoding="utf-8")
    if MARKER in text:
        text = text[: text.index(MARKER)].rstrip() + "\n"
    DOC.write_text(text + BLOCK, encoding="utf-8", newline="\n")
    check = DOC.read_text(encoding="utf-8")
    assert MARKER in check and "ETL-NEXT-PLAN" in check
    print("appended; bytes=", len(DOC.read_bytes()))


if __name__ == "__main__":
    main()
