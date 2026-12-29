# tests/e2e-sql — T09 受限 SQL 表输入真机验收

验证「受限 SQL 表输入」在真实 MySQL 8.0 → Flink CDC → Doris 3.1.4 上成立：SQL 经静态校验与真实 L4 编译、保存为任务、快照与增量写入、保存点停止、补数恢复、逐键核对。

本次实测记录与完整输出见 [docs/evidence/T09-sql-e2e-2026-12-29.md](../../docs/evidence/T09-sql-e2e-2026-12-29.md)。

## 前置条件

- Docker，且已有一套运行中的 local loop 栈（`deploy/scripts/loop-stack.sh up`），包含 MySQL、Doris FE/BE、Flink JM/TM、平台容器；
- 平台镜像内含 Flink CDC 发行版挂载（`/opt/flink-cdc`）与 Flink 发行版（`/opt/flink-1.20.1`）；测试平台会从源平台容器继承这些挂载与引擎配置；
- 源平台容器的 ETL 开关不必为 `true`；脚本会为隔离平台显式设置 `DATAARK_ETL_ENABLED=true`、`DATAARK_ETL_L4_MODE=required`。源容器需要提供可用的 Flink/Flink CDC 路径与挂载（缺少时真实 L4 会返回 `E200`）；
- Git Bash、Python 3、`curl`、`docker`。
- MySQL/Doris 的应用账号（默认 `dataark@%`）已由 loop 栈初始化，口令从环境变量传入，不写入仓库。

## 运行

在仓库根目录（Git Bash）：

```bash
source .loop/secrets.env
export E2E_ENGINE_SOURCE_CONTAINER=dataark-loop-dataark-server-1
export E2E_MYSQL_CONTAINER=dataark-loop-mysql-1
export E2E_DORIS_CONTAINER=dataark-loop-doris-fe-1
export E2E_MYSQL_APP_PASSWORD="$DATAARK_LOOP_MYSQL_APP_PASSWORD"
export E2E_DORIS_APP_PASSWORD="$DATAARK_LOOP_DORIS_PASSWORD"

# 可选：显式挂载本轮新构建的 jar，不必覆盖 loop 栈现有 jar
export E2E_PLATFORM_JAR=backend/dataark-server/target/dataark-server.jar

bash tests/e2e-sql/run.sh
```

如果使用了独立状态的 loop 项目（例如本次验收的 `.loop-t09` / `dataark-loop-t09-*`），把上面的容器名与 `secrets.env` 换成对应项目即可。脚本自己会设置 `MSYS_NO_PATHCONV=1`，防止 Git Bash 把容器内 `/opt/flink-cdc` 改写成宿主路径。

常用环境变量：

| 变量 | 默认值 | 说明 |
|---|---|---|
| `E2E_API_PORT` | `18299` | 隔离平台宿主机端口 |
| `E2E_SQL_DB` | `t09_sql` | 仅使用这个 MySQL/Doris 库 |
| `E2E_WAIT_SECONDS` | `300` | 等待 CDC 状态/补数/核对的上限 |
| `E2E_KEEP` | `0` | 设为 `1` 时失败保留平台、卷与测试库；成功仍清理 |
| `E2E_PLATFORM_IMAGE` | 源平台容器镜像 | 启动隔离平台的镜像 |
| `E2E_PLATFORM_JAR` | 源容器的 `/app/app.jar` | 替代挂载 `/app/app.jar` |
| `E2E_MIN_FREE_MEMORY_MB` | `0` | 仅隔离平台；见下方说明 |
| `E2E_MYSQL_APP_USER` / `E2E_DORIS_APP_USER` | `dataark` | 应用账号 |
| `E2E_MYSQL_HOST_FOR_PLATFORM` / `E2E_DORIS_HOST_FOR_PLATFORM` | `mysql` / `doris-fe` | 平台容器视角的主机名 |

## 会创建/清理什么

- 创建测试库 `t09_sql`（MySQL 源表 `t09_orders` 与 Doris 目标表 `t09_orders_out`）；
- 启动隔离平台容器 `dataark-sql-e2e-platform`（独立 SQLite 卷 `dataark-sql-e2e-data`，随机管理员口令与主密钥，显式 ETL=true、L4=required）；
- 只操作上述测试库和平台容器，不修改 `ark_demo` 或既有 loop 数据；
- 成功退出时删平台容器/卷并 `DROP DATABASE`；失败时默认清理，`E2E_KEEP=1` 才保留现场供排查。

## 覆盖的断言

本次实测共 97 项 PASS、0 项 FAIL，覆盖：

1. **校验与预览**：登录、ETL/SQL 模式硬闸门、MySQL/Doris 数据源与探测；SQL 静态校验与真实 L4 编译；输出列保持 `SELECT` 顺序；样本试算返回真实数据；
2. **任务与 YAML**：SQL 模式任务保存、版本快照保留原 SQL、服务端重新派生映射列/计算列/过滤 AST、YAML 指向目标表并含 projection/filter/表达式；
3. **真实 CDC**：`RUNNING`；快照 8 行（`WHERE qty > 0` 过滤掉 qty=0 的 9/10）及逐列值（含 `ROUND(amount / 2, 2)`、`UPPER(name)`）；增量 INSERT/UPDATE 重算；过滤跨越出（目标删除）与跨回（重新写入）；被过滤插入不落地且不阻塞后续增量；DELETE 传播；drain/保存点停止；
4. **补数**：先人为破坏目标计算列，再按同一 SQL 补数；8 行写入、每片 `rowsRead == rowsLoaded`，计算列恢复，已删除/被过滤的 id 不复活；
5. **核对**：等待 120 秒写入冷却期后创建核对（不传 `allowWhileWriting`）；两侧各 8 行，缺失/多余/字段差异均为 0，且未截断。

SQL 模式使用：

```sql
SELECT id, ROUND(amount / 2, 2) AS c_half, qty,
       UPPER(name) AS name_upper, status, amount
FROM t09_sql.t09_orders
WHERE qty > 0
```

## 实测注意事项

- **L4 不能用 mock 代替**：真实 L4 编译依赖容器内 `DATAARK_ENGINE_FLINK_CDC_HOME`、`DATAARK_ENGINE_FLINK_HOME` 与 `DATAARK_ENGINE_JARS` 可读；缺少时 SQL 校验会返回 `E200`，不是可忽略的告警。
- **补数 `batchSize` 必须是 100–100000**：本脚本用 100；传 10 会被 API 以 400 拒绝。
- **核对有 120 秒写入冷却期**：CDC 刚停止或补数刚结束时，创建核对默认返回 409；脚本会轮询等待，不绕过保护。
- **隔离平台的 `E2E_MIN_FREE_MEMORY_MB=0`**：平台会从 Flink `/taskmanagers` 取宿主机物理空闲内存做准入。小内存开发机上实际只剩 666 MiB 时，1024 MiB 的门槛会让真实作业停在 QUEUED。T09 不验证容量准入/排队，因此隔离平台显式关闭该内存门槛；这不改变项目默认值 `dataark.engine.min-free-memory-mb`。
- **不要覆盖用来验收的旧 jar**：需要验本轮代码时用 `E2E_PLATFORM_JAR` 指向 `backend/dataark-server/target/dataark-server.jar`；没传时才使用源容器里的 `/app/app.jar`。

## 不验证什么

- slot/内存容量准入、排队与并发调度（见上）；
- 多并行度、大表规模、HDFS 保存点、作业恢复与切换双跑；
- schema 演化、跨表/多表 SQL、白名单之外的表达式。
