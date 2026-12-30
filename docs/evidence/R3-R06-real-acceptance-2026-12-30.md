# R3-R06 真机回归、补充场景与验收证据（2026-12-30）

- 日期：2026-12-30（Asia/Shanghai）
- 结论：**通过**。在隔离真机环境重跑既有 T03–T06 全部通过（三次独立运行），并补充覆盖无页面取消/失败收敛
  与集群释放、停止超时、预览与真实提交计划一致、checkpoint 保留、活跃旧版本目标冲突、跨通道目标独占冲突；
  补充场景为单独一次 `E2E_R06_ONLY=1` 运行（复用 t03 平台/源表，跳过主断言）。
- 代码基线：`4558fc8`（R3-R05 文档同步）；R3-R06 仅新增/调整真机测试脚本与证据文档，不改变生产代码。
  平台 jar 由 `4558fc8` 的干净提交树构建；工作区既有未提交功能开关/主题改动不参与本次构建与验收。
- 生产开关仍默认 `false`；未执行生产发布。

## 环境

| 项 | 实际值 |
|---|---|
| 代码基线 | `4558fc8`，干净 worktree `DataArk-r3-r06` |
| 平台 jar | `backend/dataark-server/target/dataark-server.jar`，42,158,587 字节，2026-12-30 13:21:09 构建，SHA-256 `1C411D16AF8D0D239E7E351A21FA39B03C8D4FB9CC6DE0F56BAED9A6C778CEAC` |
| MySQL | `8.0.46`（`SELECT VERSION()`） |
| Doris | FE `apache/doris:fe-3.1.4`，`SELECT @@version_comment`：`doris-3.1.4-rc02-7f5ba43de6` |
| Flink | `1.20.1`，Commit ID `cb1e7b5`（`flink --version`） |
| Flink CDC | MySQL/Doris pipeline connector `3.7.0-1.20`（jar manifest `Implementation-Version`） |
| JDBC | `mysql-connector-j-8.4.0.jar` |
| 真机设施 | loop 栈 MySQL/Doris FE/平台；每个运行独立专属 Flink 集群；共享 Flink 作业未启动 |
| E2E 平台 | 独立 SQLite 卷、随机管理员与主密钥；Flink SQL=true、专属集群=true、ETL=false；状态巡检 2s、专属巡检 3s、checkpoint 间隔 10s |
| 运行方式 | 所有断言仅通过 API/容器命令轮询，不打开页面；合成数据、独立测试库；日志已检查不含真实口令 |

## 命令

```bash
# 环境变量按 tests/e2e-flink-sql/README.md 从 .loop/secrets.env 注入，不写入仓库
bash tests/e2e-flink-sql/run.sh                         # T03/T04
E2E_SCENARIO=t05 bash tests/e2e-flink-sql/run.sh        # T05
E2E_SCENARIO=t06 bash tests/e2e-flink-sql/run.sh        # T06
E2E_CAPTURE_SQL=1 E2E_R06_ONLY=1 E2E_R06_WAIT_SECONDS=900 \
  bash tests/e2e-flink-sql/run.sh                       # 仅 R3-R06 补充（t03 平台/源表，跳过主断言）
```

## 结果

| 范围 | 结论 | 断言 | 原始输出（行数 / SHA-256） |
|---|---|---|---|
| T03/T04 最小闭环与 TM 丢失恢复 | 通过 | 116 PASS / 0 FAIL | [t03-flink-sql-e2e-2026-12-30.txt](t03-flink-sql-e2e-2026-12-30.txt)（135 行，`C704ABBE8A03D89051229BC51F897873E820FA7093AF75D6779D557DA7463FDC`） |
| T05 表达式/WHERE/BIGINT | 通过 | 114 PASS / 0 FAIL | [t05-flink-sql-expressions-2026-12-30.txt](t05-flink-sql-expressions-2026-12-30.txt)（133 行，`154C0C4ADB57B6A460920FEB5A7E9E63261053DA34D009A16E6C422C68333E09`） |
| T06 复合键与发布前治理 | 通过 | 127 PASS / 0 FAIL | [t06-flink-sql-acceptance-2026-12-30.txt](t06-flink-sql-acceptance-2026-12-30.txt)（146 行，`607F3CCFBD7AC23B9DAE813E89FC33F6E786A3311D1D88E9A61FFE3A3283DFD7`） |
| R3-R06 补充场景 | 通过 | 39 PASS / 0 FAIL | [r06-supplemental-2026-12-30.txt](r06-supplemental-2026-12-30.txt)（75 行，`F54713086307C6B5E28C96CBC7635A82D9520826D98CB0966A580734A3A1CB86`） |

### 测试口径修正（非产品缺陷）

R3-R01 后运行查询接口只读，状态收敛只能由后台巡检推进。首次重跑 T03 时，隔离平台沿用了默认 30s
状态巡检；专属集群 `restart-strategy.fixed-delay.delay=10s` 使 `RESTARTING` 窗口短于 30s，TM 丢失后
平台未观察到 `RESTARTING`，两条恢复消息断言失败。修复只在 E2E 隔离平台注入
`DATAARK_ENGINE_STATUS_INTERVAL_SECONDS=2`（`E2E_STATUS_INTERVAL_SECONDS` 默认 2），未回退 R3-R01 的
只读语义；重跑 T03 后 `RESTARTING`、自动拉起新 TM、checkpoint 恢复与恢复消息断言全部通过。

- 预览/提交一致性：R3-R02 设计下，版本预览使用占位作业名 `dataark-flink-sql-preview`，真实提交使用运行期
  作业名；保存时 server-id 与标签前缀已是真实值，真实提交的标签前缀在版本前缀后追加 `-r<runId 后 8 位>`。
  补充脚本归一化 `pipeline.name` 与 `sink.label-prefix` 后逐字比较，并单独校验真实提交的作业名、server-id、
  运行期标签前缀与版本快照一致。首次补充运行因直接比较占位作业名而失败，第二次因未归一化运行期标签前缀而失败，
  修正后通过。
- checkpoint 路径：专属集群状态目录实际为 `<DATAARK_ENGINE_DEDICATED_STATE_DIR>/clusters/<clusterId>`
  （如 `/data/clusters/clusters/<id>`），checkpoint 目录为 `state.checkpoints.dir` 指向的
  `/data/clusters/checkpoints/<clusterId>`。首次补充运行按少一层 `clusters` 拼接导致 conf 读取为空；
  第二次改为全局 `find` 时又误取 `checkpoints/<clusterId>` 同名目录；改为只在 `<state_dir>/clusters` 下定位后
  通过，并实际观察到 `chk-3/4/5` 三个保留目录。

### 关键真机结论

- T03–T06：真实 MySQL→Flink SQL（两张 `mysql-cdc` 表 INNER JOIN）→Doris；快照/增量 INSERT/UPDATE/DELETE、
  维表更新/删除、JOIN 键变化、WHERE 跨边界删除、BIGINT/表达式、复合主键/唯一键、TM 丢失后自动恢复并追平；
  停止/取消收敛、专属集群 `DESTROYED`、无残留 Flink JVM、lib 清理、审计不含 SQL 原文/口令。
- 补充场景：版本预览与真实提交计划语义一致（仅占位作业名与运行期标签前缀不同，脱敏后逐字相同；真实作业名/
  server-id/运行期标签前缀与版本快照一致）；CDC 与 Flink SQL 双向保存冲突；活跃旧版本 v1 目标冲突；
  专属集群 checkpoint 保留 3 个（实际 `chk-3/4/5`）；停止请求受理后暂停 JM、真实 10 分钟停止超时
  收敛 FAILED 并回收集群；删除目标表并写入新数据触发作业失败、平台收敛 FAILED 并回收集群。
- checkpoint 保留：专属集群 conf 写入 `execution.checkpointing.num-retained: 3`，实际 checkpoint 目录仅保留 3 个；
  Flink 1.20.1 下 SQL `SET` 与 SQL Client `flink-conf` 不生效的对照证据见
  [R3-R01/R3-R02 验证](R3-R01-R02-lifecycle-and-execution-plan-2026-12-30.md)。

## 补充场景方法

- **预览/真实提交一致**：仅在隔离平台挂载测试用 `sql-client.sh` 包装器，把实际提交的临时 SQL 复制到
  容器内临时目录；归一化 `pipeline.name` 与 `sink.label-prefix`（运行期追加 `-r<runId 后 8 位>`）后与版本
  `sqlPreviewMasked` 脱敏逐字比较，并单独校验真实提交的作业名、server-id、运行期标签前缀与版本快照一致；
  记录 SHA-256；最终补充专跑归一化执行计划 SHA-256
  `878fcdecbd03d354db4eb0a68ac6ea2560333549a4f0628a660195083cc07564`，脱敏预览 SHA-256
  `103c19065903e709590bacc566398546af846988aa1f7ba31b6918ed3e5cff16`。比对后立即删除捕获文件。
  不修改生产代码，包装器与临时目录随容器/脚本清理。
- **跨通道**：主 Flink SQL 任务持有 `r06_sink` 声明时，CDC 保存被 409 拒绝；CDC 当前版本持有 `r06_cdc` 时，
  Flink SQL 保存被 409 拒绝。CDC/ETL 之间共享写政策未被改动。
- **活跃旧版本**：主任务 v1 运行中，把任务当前版本更新到 `r06_alt`；新任务写旧目标 `r06_sink` 被 409 拒绝，
  消息指出活跃运行 v1。
- **停止超时**：停止请求受理并进入 `STOPPING` 后，对专属 JM 发送 `SIGSTOP` 使取消无法完成；等待运行自身
  `stopRequestedAt` 起算的真实 10 分钟超时，平台收敛 `FAILED`、写停止超时消息并回收专属集群。
  这是受控暂停而非自然发生的 Flink 取消挂起。
- **checkpoint 保留**：读取专属集群 conf 的 `execution.checkpointing.num-retained: 3`，并检查作业 checkpoint
  目录实际只保留 `chk-3/4/5` 三个（作业已完成至少 6 次 checkpoint）。Flink 1.20.1 下 SQL `SET`/SQL Client
  `flink-conf` 不生效的对照证据见 [R3-R01/R3-R02 验证](R3-R01-R02-lifecycle-and-execution-plan-2026-12-30.md)。
- **失败收敛**：作业 `RUNNING` 后删除目标表并写入新数据，触发真实 Flink 作业失败；平台在无页面轮询下收敛
  `FAILED` 并回收专属集群。
- **无页面**：T03–T06 与补充脚本均未打开 UI，全部通过 API/容器命令轮询。

## 边界

- 真机跨通道覆盖保存时 CDC 当前版本与 Flink SQL 声明的双向冲突；CDC 活跃旧版本与严格模式的跨通道组合
  由 R3-R05 自动化测试覆盖；ETL 复用同一 `TaskService` 检查路径，真机未单独构造 ETL 活跃旧版本。
- 真机活跃旧版本覆盖 Flink SQL v1 运行；CDC 活跃旧版本由 R3-R05 自动化测试覆盖，ETL 活跃旧版本真机未单独构造。
- 停止超时为受控 JM 暂停；失败收敛为受控删除目标表。两者验证平台收敛与集群回收路径，不代表任意生产故障模式。
- 函数白名单为空；并行度固定 1；长稳/吞吐/exactly-once、JobManager 丢失恢复、保存点/停止保存点、生产发布
  未验证。首期边界不变。
