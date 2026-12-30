# R3-T03/T04/T05/T06 Flink SQL 独立真机 E2E

验证 `两张 MySQL 表 INNER JOIN → Doris` 的完整运行闭环、TM 丢失恢复、受限表达式与 WHERE、
复合主键/唯一键与安全治理（R3-T03 / Issue #14、R3-T04 / Issue #15、R3-T05 / Issue #16、
R3-T06 / Issue #17）：

1. 隔离平台只挂载本轮新构建的 jar；独立 SQLite 卷、管理员与主密钥；显式开启
   `dataark.flink-sql.enabled=true` 与 `dataark.engine.dedicated.enabled=true`，关闭 ETL 开关。
2. MySQL 源库与 Doris 人工预建的 `UNIQUE KEY` 目标表；任务创建/校验（含真实 L4）/启动后，
   作业只走本运行的专属 Flink 集群（并行度 1、SQL Client 提交）。
3. 断言快照、增量 INSERT/UPDATE/DELETE、维表更新、JOIN 键变化、维表删除的传播；
   checkpoint 实际落盘；含口令 SQL 的临时目录在提交后删除；运行/版本/审计不含口令；
   活跃运行重复启动返回 409 且不新增运行，拒绝事件写审计。
4. 停止（取消，不生成保存点）后运行收敛为 CANCELED/STOPPED，专属集群实例为 DESTROYED，
   平台容器内无残留 Flink JVM，集群 `lib` 目录已清理。
5. `kill -9` 当前专属集群 TaskManager 进程：平台仍为 RUNNING 且保留 Flink `RESTARTING`，
   专属集群巡检用同一 conf/lib 自动拉起新 TM 并更新台账 PID，作业从 checkpoint 恢复为
   RUNNING，恢复后继续追平新增数据；终态再次停止幂等返回 200。
6. `E2E_SCENARIO=t05` 使用独立库 `t05_flink_sql`、BIGINT 主键订单表、BIGINT 金额列与表达式/WHERE SQL；
   `verify-t05.py` 逐键逐列验证 CAST 乘法、CASE 分支、BIGINT 写入，WHERE 对 INSERT 的过滤与
   UPDATE 后目标行删除、BIGINT/表达式结果随维表更新/JOIN key 变化重算、维表删除、TM 丢失后的
   checkpoint 恢复与继续追平。
7. `E2E_SCENARIO=t06` 使用独立库 `t06_flink_sql`、复合主键 `(tenant_id, id)` 的订单/客户表与复合
   `UNIQUE KEY(tenant_id, order_id)` 目标表，`verify-t06.py` 验证：复合 JOIN ON（tenant + customer）、
   相同 `order_id` 跨租户并存与隔离、表达式/WHERE/BIGINT、复合键维表更新/删除、JOIN key 变化、
   TM 丢失后 checkpoint 恢复与追平；另验证目标表独占（第二任务 409）、缺失目标表不自动建表（无自动 DDL）、
   结构漂移复验 `FAILED + F180`/启动 409 `FLINK_SQL_STRUCTURE_CHANGED` 且不新增运行、平台日志不含真实口令。

## 前置

- Docker 与 loop 栈组件已启动。最少需要 MySQL、Doris FE 和平台容器（共享 Flink 不必启动）：
  `dataark-loop-mysql-1`、`dataark-loop-doris-fe-1`、`dataark-loop-dataark-server-1`。
- 本机已 `mvn -pl dataark-server -am package -DskipTests` 构建本轮 jar。
- 口令只从 `.loop/secrets.env` 读取并通过环境变量传入，不写入仓库；脚本不打印口令。
- 需要 Git Bash（脚本含 `mapfile`、`trap` 与 `docker exec` 用法）。

## 运行

```bash
source .loop/secrets.env
export E2E_ENGINE_SOURCE_CONTAINER=dataark-loop-dataark-server-1
export E2E_MYSQL_CONTAINER=dataark-loop-mysql-1
export E2E_DORIS_CONTAINER=dataark-loop-doris-fe-1
export E2E_MYSQL_APP_PASSWORD="$DATAARK_LOOP_MYSQL_APP_PASSWORD"
export E2E_DORIS_APP_PASSWORD="$DATAARK_LOOP_DORIS_PASSWORD"
export E2E_PLATFORM_JAR=backend/dataark-server/target/dataark-server.jar
bash tests/e2e-flink-sql/run.sh

# R3-T05 表达式/WHERE/BIGINT 场景（同一隔离设施，独立库与校验器）
E2E_SCENARIO=t05 bash tests/e2e-flink-sql/run.sh

# R3-T06 复合主键 + 安全/治理场景
E2E_SCENARIO=t06 bash tests/e2e-flink-sql/run.sh
```

可选变量：`E2E_SCENARIO`（`t03` 默认 / `t05` / `t06`）、`E2E_API_PORT`（默认 `18300`）、
`E2E_FLINK_SQL_DB`（默认随场景为 `t03_flink_sql` / `t05_flink_sql` / `t06_flink_sql`）、
`E2E_WAIT_SECONDS`（默认 `420`）、`E2E_CHECKPOINT_INTERVAL`（默认 `10s`）、
`E2E_DEDICATED_SUPERVISOR_INTERVAL_SECONDS`（默认 `3`）、
`E2E_DEDICATED_SUPERVISOR_INITIAL_DELAY_SECONDS`（默认 `3`）、
`E2E_STATUS_INTERVAL_SECONDS`（隔离平台后台状态巡检间隔，默认 `2`；R3-R01 后读接口不再触发刷新，
TM 丢失恢复断言依赖后台巡检在 10s 重启窗口内观察到 `RESTARTING`）、
`E2E_CAPTURE_SQL=1`（仅测试：临时挂载 `sql-client.sh` 包装器捕获真实提交 SQL，退出时删除；不用于生产）、
`E2E_R06_EXTRA=1`（t03 主断言后追加 R3-R06 治理/预览一致性/停止超时/失败收敛，约 20 分钟）、
`E2E_R06_ONLY=1`（使用 t03 平台/源表但跳过主断言，仅执行 R3-R06 补充；需 `E2E_CAPTURE_SQL=1`，约 15 分钟）、
`E2E_R06_WAIT_SECONDS`（补充脚本等待停止超时上限，默认 `900`）、
`E2E_KEEP=1`（失败时保留容器/卷/测试库）。

脚本只创建和清理当前场景的库（`t03_flink_sql`、`t05_flink_sql` 或 `t06_flink_sql`）与自己的隔离平台容器/卷；
不改 `ark_demo` 或 `.loop` 数据。
`run.sh` 退出后清理测试库；`E2E_KEEP=1` 仅用于保留失败现场，不用于生产。

## 边界

默认场景证明 R3-T03 的首期直通列 JOIN 运行闭环与 R3-T04 的 TM 进程丢失后 checkpoint 自动恢复、
重复启动 409、终态停止幂等、拒绝审计；`t05` 场景证明 R3-T05 的受限表达式、BIGINT 与 WHERE
跨边界删除语义；`t06` 场景证明复合主键/唯一键映射、复合 JOIN 与安全治理负向。函数白名单仍为空，
本目录不覆盖函数调用、JobManager 丢失恢复、并行度 > 1、长稳/吞吐或 exactly-once；功能开关关闭 403/
入口隐藏、专属集群禁用与容量不足拒绝由服务端/前端自动化测试覆盖，T06 脚本不另起第二平台。

`E2E_R06_EXTRA=1` 在 t03 平台上追加 `verify-r06.py`，`E2E_R06_ONLY=1` 使用同一 t03 平台/源表但跳过主断言；
补充脚本归一化运行期作业名与 `sink.label-prefix` 后，与版本脱敏预览逐字比对，并单独校验真实作业名、
server-id、运行期标签前缀；
CDC 保存被 Flink SQL 声明拒绝、Flink SQL 保存被 CDC 当前版本拒绝；活跃旧版本 v1 运行中任务更新到
新目标后，新任务写旧目标被 409 拒绝；专属集群 `execution.checkpointing.num-retained=3` 与实际保留
3 个 checkpoint；停止请求受理后暂停 JM 触发 10 分钟停止超时并回收集群；删除目标表并写入新数据触发
作业失败、平台收敛 FAILED 并回收集群。该补充需要设置 `E2E_CAPTURE_SQL=1` 才能比对真实提交 SQL，
会额外等待约 10 分钟停止超时。
