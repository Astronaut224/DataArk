# 真机验收证据台账

本目录保存脱敏后的真机验收原始输出、结论与边界。原始输出均由隔离平台、独立测试库与合成数据产生，
凭据从环境变量注入，不写入仓库。证据结论只覆盖各文件列出的范围；未验证项不得按“未测出问题”推断为通过。

## Flink SQL（路线 3，默认关闭）

四次运行使用**同一最终 jar**（SHA-256
`5F8E66248CB185AA3A27F0F713A16EAD28091F1150E249F93AAB4F148AC155DC`，42,125,540 字节，构建于
2026-12-29 16:12:42），环境为 MySQL 8.0.46、Doris 3.1.4-rc02、Flink 1.20.1、
Flink CDC 3.7.0-1.20；均为隔离平台容器 + 每运行专属 Flink 集群，分别在独立场景中执行，不是单次进程内
跑完全部断言。

| 任务 | 结论 | 断言 | 原始输出（行数 / SHA-256） | 覆盖与边界 |
|---|---|---|---|---|
| R3-T03 最小运行闭环 | 通过 | 101 PASS / 0 FAIL | [t03-flink-sql-e2e-2026-12-29.txt](t03-flink-sql-e2e-2026-12-29.txt)（120 行，`0A3A3712F49678776CB599AB86D796380E45CE0612E85B9BBDBCD8A5700B7C8C`） | 两表 INNER JOIN → Doris 快照/增量、维表更新/删除、JOIN 键变化、停止回收、凭据边界；见 [T03 结论](T03-flink-sql-e2e-2026-12-29.md) |
| R3-T04 TM 丢失与运行治理 | 通过 | 116 PASS / 0 FAIL | [t04-flink-sql-tm-recovery-2026-12-29.txt](t04-flink-sql-tm-recovery-2026-12-29.txt)（135 行，`1B6D933F8A3254624ABED34222ECCAA4CD3CCBDCA5C81F326C29C892C964A738`） | TM 进程 `kill -9` 后自动拉起并从 checkpoint 恢复追平；重复启动 409、停止幂等、拒绝审计；见 [T04 结论](T04-flink-sql-tm-recovery-2026-12-29.md) |
| R3-T05 表达式与 WHERE | 通过 | 114 PASS / 0 FAIL | [t05-flink-sql-expressions-2026-12-29.txt](t05-flink-sql-expressions-2026-12-29.txt)（133 行，`5BABB15D97775788067825682CEDDB8A890B2DB7E143C28143ED09B8F6D913BF`） | CAST/CASE/算术、BIGINT、WHERE 跨边界删除、维表/键变化与 TM 恢复；见 [T05 结论](T05-flink-sql-expressions-2026-12-29.md) |
| R3-T06 复合键与发布前治理 | 通过 | 127 PASS / 0 FAIL | [t06-flink-sql-acceptance-2026-12-29.txt](t06-flink-sql-acceptance-2026-12-29.txt)（146 行，`CC08C289377A6B88826EBE57DC88EAA6C66501696EBC5585E21EDF5DB6214FC8`） | 复合主键/唯一键与复合 JOIN ON、跨租户隔离、表达式/WHERE、TM 恢复与继续追平、目标表独占、无自动 DDL、结构漂移、凭据/审计/停止回收；见 [T06 结论](T06-flink-sql-acceptance-2026-12-29.md) |

浏览器自检截图（本地后端 + 临时 SQLite/临时数据源，1280×900，仅 UI/布局/能力展示，不是真实 L4/提交）：
[浅色](T06-browser-light-2026-12-29.png)（181,006 字节，SHA-256
`96E83D70B30343B897B6C93238A0691AE0A265F0D6475CE68234684D360C43A8`）、
[深色](T06-browser-dark-2026-12-29.png)（178,979 字节，SHA-256
`A3C19C4FE730A5E269F58F9CD7B2FD3E57D77E8C977573691B315FE7DD7C4DCD`）。
测量结果与修复的遗留文案见 [T06 结论](T06-flink-sql-acceptance-2026-12-29.md)。

## Flink SQL 运行可信闭环（R3-R01/R3-R02，2026-12-30）

- [R3-R01/R3-R02 运行生命周期与统一执行计划验证](R3-R01-R02-lifecycle-and-execution-plan-2026-12-30.md)：
  提交 `3a21d3b`；真实 Flink 1.20.1 验证 checkpoint 保留数必须写入 JM/TM 集群配置
  （`execution.checkpointing.num-retained`），SQL `SET` 与 SQL Client `flink-conf` 均不生效；
  真实 L4 在 `sink.enable-delete=true`、目标表占位时离线编译通过。完整 T03–T06 真机回归留 R3-R06。

## 批次 S（T09，历史基线）

| 任务 | 结论 | 断言 | 原始输出（行数 / SHA-256） | 说明 |
|---|---|---|---|---|
| T09 受限 SQL 表输入真机验收 | 通过 | 97 PASS / 0 FAIL | [t09-sql-e2e-2026-12-29.txt](t09-sql-e2e-2026-12-29.txt)（118 行，`8E89E160654504A1460003DDF890D4B575F60B1F5957BAE60233D9CE16E2F89B`） | 历史基线，见 [T09 结论](T09-sql-e2e-2026-12-29.md)；同断言集在 R3-T06 jar 上的独立重跑见下 |

## 回归（R3-T06 本轮重跑）

| 范围 | 结论 | 断言 | 原始输出 | 说明 |
|---|---|---|---|---|
| 批次 S `tests/e2e-sql/run.sh` | 通过 | 97 PASS / 0 FAIL | [t06-regression-e2e-sql-2026-12-29.txt](t06-regression-e2e-sql-2026-12-29.txt)（118 行，SHA-256 `F0186F6117E1751097F9826968A7A57429CEF0726724D708F7B64A359483E996`） | 当前最终 jar、隔离平台；覆盖 SQL 校验/真实 L4、真实 Flink CDC 快照/增量/过滤、停止、补数恢复与四类核对。与 T09 历史输出不是同一文件，哈希不同属正常 |

未覆盖边界：函数白名单为空；并行度固定 1；长稳/吞吐/exactly-once、JobManager 丢失、保存点/停止保存点
与生产发布未验证；R3-T06 未重复运行 `tests/e2e`、`tests/e2e-cdc`、`tests/etl-p3-*` 等全部旧真机套件，
旧套件以全量后端集成测试与既有证据为回归口径。各任务详细边界以对应结论文件为准。
