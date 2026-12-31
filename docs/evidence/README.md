# 真机验收证据台账

本目录保存脱敏后的真机验收原始输出、结论与边界。原始输出均由隔离平台、独立测试库与合成数据产生，
凭据从环境变量注入，不写入仓库。证据结论只覆盖各文件列出的范围；未验证项不得按“未测出问题”推断为通过。

## MySQL 完整授权（#31 / T03，2026-12-31）

- [T03 真实 MySQL 多库授权验证](T03-mysql-grant-2026-12-31.md)：在一次性 `mysql:8.0.46` 容器上，
  平台预检生成的完整 `grantScript` 由 root **只执行一次**（2 条可执行语句，无手工库级补授权）；
  原先对默认库仅表级 SELECT 的受限账号随后可看到并读取第二个合成库，且
  `SHOW MASTER STATUS` / `SHOW BINLOG EVENTS` / `FLUSH TABLES WITH READ LOCK` 可用；
  授权后重新预检不再生成脚本。原始输出：
  [t03-mysql-grant-2026-12-31.txt](t03-mysql-grant-2026-12-31.txt)
  （137 行，SHA-256 `376ECF806DB990FFCD6E297D437377A621A23AED03526814D16ABCAD41C7215E`）。
  **边界**：仅 MySQL 8.0.46；8.4.x 未验证；未触碰任何生产库。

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
  真实 L4 在 `sink.enable-delete=true`、目标表占位时离线编译通过。完整 T03–T06 真机回归见 R3-R06 节。

## Flink SQL 运行可信闭环（R3-R06，2026-12-30）

- [R3-R06 真机回归、补充场景与验收证据](R3-R06-real-acceptance-2026-12-30.md)：基线 `4558fc8`，
  平台 jar SHA-256 `1C411D16AF8D0D239E7E351A21FA39B03C8D4FB9CC6DE0F56BAED9A6C778CEAC`；
  T03/T04 **116 PASS / 0 FAIL**、T05 **114 PASS / 0 FAIL**、T06 **127 PASS / 0 FAIL**；
  补充专跑 **39 PASS / 0 FAIL**，覆盖跨通道/活跃旧版本目标冲突、预览与真实提交计划一致、checkpoint 保留、
  停止超时与失败收敛。
  原始输出：[T03/T04](t03-flink-sql-e2e-2026-12-30.txt)（135 行，`C704ABBE8A03D89051229BC51F897873E820FA7093AF75D6779D557DA7463FDC`）、
  [T05](t05-flink-sql-expressions-2026-12-30.txt)（133 行，`154C0C4ADB57B6A460920FEB5A7E9E63261053DA34D009A16E6C422C68333E09`）、
  [T06](t06-flink-sql-acceptance-2026-12-30.txt)（146 行，`607F3CCFBD7AC23B9DAE813E89FC33F6E786A3311D1D88E9A61FFE3A3283DFD7`）、
  [R3-R06 补充](r06-supplemental-2026-12-30.txt)（75 行，`F54713086307C6B5E28C96CBC7635A82D9520826D98CB0966A580734A3A1CB86`）。
- 测试口径：R3-R01 后读接口只读，E2E 隔离平台显式设置 2s 后台状态巡检以覆盖 10s 重启窗口；
  未回退只读语义，首次 T03 失败原因与修正见结论文件。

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
R3-R06 的补充边界（真机跨通道覆盖保存时 CDC 当前版本、停止超时为受控 JM 暂停等）见
[R3-R06 结论](R3-R06-real-acceptance-2026-12-30.md)。
