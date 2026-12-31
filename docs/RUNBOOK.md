# 载数方舟（DataArk）运维手册（V1.0 / T001–T011 + B 系列）

> 适用范围：本地开发、Compose 联调与**单实例上线**。上线前检查清单、部署/升级/回滚、
> 观察项与已知限制见 §10。手写脚本步骤若未实际执行过，一律标注 **未验证**。
> 部署形态**仅支持单个后端实例**（会话与调度在进程内，见 §10.0）。

最后更新：2026-11-25（B29：新增多余键修复的运维口径）

## 1. 环境要求

| 组件 | 版本 | 检查命令 |
|---|---|---|
| JDK | 21（`JAVA_HOME` 指向 21） | `java -version` / `echo $JAVA_HOME` |
| Maven | ≥ 3.6.3（验证 3.8.8） | `mvn -v` |
| Node.js | ≥ 20.19（验证 24.15.0） | `node -v` |
| pnpm | 11.7.0 | `pnpm -v` |
| Docker + Compose | 可选，用于容器化验证 | `docker version` |

## 2. 本地启动

### 2.1 后端（dataark-server，端口 8080）

```bash
# 构建并运行测试
mvn -f backend/pom.xml -B clean verify

# 运行（Maven 资源过滤后的配置在 target/classes，勿直接用 IDE 未过滤的 application.yml）
java -jar backend/dataark-server/target/dataark-server.jar
```

国内网络无法直连 Maven Central 时：

```bash
mvn -s deploy/config/maven-settings.example.xml -f backend/pom.xml -B clean verify
```

环境变量（可选）：`DATAARK_SERVER_PORT`（默认 8080）、`DATAARK_SERVER_LOG_LEVEL`（默认 INFO）。
数据源密码加密需要主密钥（T002 起）：

```bash
# 生成 32 字节 Base64 主密钥（只保存在本机或密钥服务中，禁止提交）
export DATAARK_MASTER_KEY="$(openssl rand -base64 32)"
export DATAARK_MASTER_KEY_ID=k1
java -jar backend/dataark-server/target/dataark-server.jar
```

未配置主密钥时服务仍可启动（健康检查可用），但保存/读取数据源密码会返回
`MASTER_KEY_MISSING`。SQLite 元数据库默认落在 `./data/dataark.db`，
可用 `DATAARK_STORAGE_PATH` 覆盖；该文件已在 `.gitignore` 中忽略。

### 2.2 前端（dataark-web，端口 5173）

```bash
cd frontend
cp .env.example .env      # 可跳过：默认值即为本机开发配置
pnpm install
pnpm dev
```

浏览器访问 <http://127.0.0.1:5173/>，用管理员账号登录后默认进入**运行总览**；
后端健康信息在「运维中心 → 运行环境」，成功时展示 `UP`、后端版本、profile、Java 版本、traceId
（V0.3.0 起首页已改为运行总览，健康检查页不再是落地页）。

`pnpm dev` 将 `/api` 代理到 `DATAARK_WEB_PROXY_TARGET`（默认 `http://127.0.0.1:8080`）。

## 3. 快速验证（冒烟）

后端启动后：

```bash
bash tests/smoke/health-smoke.sh http://127.0.0.1:8080
```

脚本会校验：HTTP 200、`code=OK`、`data.status=UP`、`data.application=dataark-server`、
版本号格式，以及响应头 `X-Trace-Id` 与响应体 `traceId` 一致。

手工验证：

```bash
curl -sS -D - http://127.0.0.1:8080/api/v1/health
```

## 4. 测试与检查命令

| 范围 | 命令 | 期望 |
|---|---|---|
| 后端测试 + 打包 | `mvn -f backend/pom.xml -B clean verify` | `BUILD SUCCESS`，测试失败为 0 |
| 后端单测明细 | `mvn -f backend/pom.xml -B test` | `Tests run: 56, Failures: 0` |
| 前端类型检查 | `cd frontend && pnpm typecheck` | 无输出错误 |
| 前端单测 | `cd frontend && pnpm test` | `31 passed` |
| 前端生产构建 | `cd frontend && pnpm build` | 生成 `frontend/dist` |
| 冒烟 | 见 §3 | 脚本输出 `SMOKE OK` |

### 4.1 数据源功能验证（隔离环境）

```bash
# 1) 启动后端（需要主密钥，见 §2.1）

# 2) 用临时信息试连（不会落库）
curl -s -X POST http://127.0.0.1:8080/api/v1/datasources/test \
  -H 'Content-Type: application/json' \
  -d '{"type":"MYSQL","host":"127.0.0.1","port":3306,"database":"demo",
       "username":"reader","password":"***"}'

# 3) 新建数据源并再次测试
curl -s -X POST http://127.0.0.1:8080/api/v1/datasources \
  -H 'Content-Type: application/json' \
  -d '{"name":"demo-mysql","type":"MYSQL","host":"127.0.0.1","port":3306,
       "database":"demo","username":"reader","password":"***"}'
curl -s -X POST http://127.0.0.1:8080/api/v1/datasources/<id>/test \
  -H 'Content-Type: application/json' -d '{}'
```

判定：`data.success=true` 且两步（Doris 三步）均为 `PASS`；
数据库不可达时应返回 `success=false` 与失败步骤，而不是 200 假成功。

## 5. 停止与清理

```bash
# 停止后端：前台运行用 Ctrl+C；后台运行按 PID
kill <pid>

# 清理构建产物（不删除 node_modules）
mvn -f backend/pom.xml clean
rm -rf frontend/dist

# 完全重装前端依赖
cd frontend && rm -rf node_modules && pnpm install
```

T001 不产生任何持久化数据（无数据库、无上传文件），无需备份/迁移。
`frontend/dist` 与 `backend/**/target` 均为可重建产物。

## 6. Compose 启动

```bash
# 统一入口：始终使用仓库根 .env（compose 默认只读 compose 文件所在目录的 .env）
bash deploy/scripts/compose.sh up -d --build
bash deploy/scripts/compose.sh ps
curl -s http://127.0.0.1:8080/api/v1/health        # 经 dataark-web(Nginx) 反代
curl -s http://127.0.0.1:8081/api/v1/health        # 直连 dataark-server
bash deploy/scripts/compose.sh down
```

> **必须注意**：直接执行 `docker compose -f deploy/compose/compose.dev.yml ...` 时，
> Compose 以 compose 文件所在目录为项目目录，**不会读取仓库根 `.env`**，
> `DATAARK_MASTER_KEY` 会变成空值，表现为保存数据源返回 `MASTER_KEY_MISSING`。
> 如不使用脚本，请显式传 `--env-file .env`。

约定：`dataark-web`（Nginx）发布到 `DATAARK_COMPOSE_WEB_PORT`（默认 8080），
`/api` 反代到 `dataark-server:8080`；`dataark-server` 直连端口发布到
`DATAARK_COMPOSE_SERVER_PORT`（默认 8081），便于单独探活。
`dataark-server` 带 HEALTHCHECK，`dataark-web` 通过 `depends_on: service_healthy` 等其后端就绪。
元数据库写入命名卷 `dataark-data`（容器内 `/var/lib/dataark`），`down` 后 `up` 仍保留数据；
需要清空时执行 `bash deploy/scripts/compose.sh down -v`（会删除数据源配置与密文）。

**基础镜像拉取（受限网络）**：若 `build` 报
`dial tcp ... registry-1.docker.io:443: connectex ...`，说明无法直连 Docker Hub。
可先通过可用镜像源拉取并重命名本地 tag，再离线构建（Dockerfile 不需修改）：

```bash
MIRROR=docker.m.daocloud.io
for img in maven:3.9-eclipse-temurin-21 eclipse-temurin:21-jdk-alpine alpine:3.21 \
           node:22-alpine nginx:1.27-alpine; do
  docker pull "$MIRROR/library/$img"
  docker tag  "$MIRROR/library/$img" "$img"
done
```

**启动结果（参考）**：

| 项 | 结果 |
|---|---|
| 镜像体积 | `dataark-server` 193 MB（原 560 MB，jlink 定制运行时 59 MB）；`dataark-web` 74 MB |
| 运行用户 | `dataark`（uid/gid 10001，非 root） |
| 健康检查 | server `healthy` 后 web 才启动；`/api` 反代、SPA 回落、traceId 透传正常 |
| 数据持久化 | 命名卷内 SQLite，容器重建后数据源与密文保留 |
| 真实连接 | 容器内 JDBC 测试 MySQL 8.4.13 通过（验证 jlink 模块完整） |
| 构建耗时 | 首次约 8 分钟（下载依赖），后续靠 BuildKit 缓存 + Maven/pnpm 缓存挂载显著加快 |

**jlink 模块维护**：运行镜像只含白名单模块（见 `deploy/docker/server/Dockerfile`）。
新增依赖后若出现 `NoClassDefFoundError`/模块缺失，需把对应模块加入 `--add-modules`
并重新验证，详见 ADR-0005。

停止并清理：

```bash
docker compose -f deploy/compose/compose.dev.yml down
docker compose -f deploy/compose/compose.dev.yml down --rmi local   # 同时删除本地镜像
```

## 6.5 CDC PoC 复现步骤

> 结果（2026-11-24）：Flink 1.20.1 + CDC 3.7.0 + MySQL 8.0.46 → Doris 3.1.4-rc02 全链路通过。
> 全量 2 行落库 → 增量 INSERT/UPDATE/DELETE 逐键一致 → `POST /jobs/{id}/stop`(drain) 生成保存点
> → 停机写入的行在 `-s` 重启后恰好一次到达。详细约束见 ADR-0007「实测修正」。
> Doris 侧只使用自建临时库 `dataark_poc`，验证后已 `DROP DATABASE`；**不要**在任何业务库上重复此流程。

### 6.5.1 版本约束（踩过的坑，务必遵守）

| 组件 | 约束 | 原因 |
|---|---|---|
| MySQL 源 | **8.0.x 与 8.4.x 均支持**；8.4.5 已实测（快照+增量） | 8.4 早期文档说移除了 `SHOW MASTER STATUS` / `binlog_format`，实测均不影响：连接器会先探 `SHOW BINARY LOG STATUS`，`binlog_format` 在 8.4.5 仍然存在（见 ADR-0056） |
| MySQL 账号 | `SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT`；另需 `RELOAD`（或动态权限 `FLUSH_TABLES`）**仅当快照加锁** | 否则读不到 binlog 位点 |
| MySQL 参数 | `--log-bin --binlog-format=ROW --binlog-row-image=FULL --server-id=N` | 全量+增量必需 |
| `server-time-zone` | 必须等于**源库服务器**时区（容器通常是 `UTC`） | 不一致时 CDC 直接拒绝 |
| 驱动 | `mysql-connector-j` 需 `--jar` 随作业分发 | 否则 TM 侧 `ClassNotFoundException` |
| 提交方式 | `-t remote` 提交到独立集群；**不要**用 `--use-mini-cluster` | mini-cluster 下 Doris 连接器类重复加载 |

> **DBA 只卡 RELOAD 时**：在数据源上打开「快照加锁 → 不加锁（免 RELOAD）」，
> 平台会生成 `debezium.snapshot.locking.mode: none`，此时不再需要 `RELOAD`/`FLUSH_TABLES`
> （代价：初始快照不保证时间点一致，见 ADR-0055）。
> 数据源页面的「测试连接」会逐条列出缺哪个权限、binlog 哪项不合格、要不要重启，并给出
> **完整授权 SQL**（`grantScript`，全局基线覆盖该 MySQL 所有库）；DBA 执行一次后重新测试连接即可。

### 6.5.2 本地 PoC 栈

```bash
docker network create dataark-poc

# Flink 1.20.1（JM/TM 都要指定 RPC 地址，默认 localhost 会导致 TM 注册不上）
docker run -d --name poc-jm --network dataark-poc -p 18081:8081   -e JOB_MANAGER_RPC_ADDRESS=poc-jm flink:1.20.1-scala_2.12-java17 jobmanager
docker run -d --name poc-tm --network dataark-poc   -e JOB_MANAGER_RPC_ADDRESS=poc-jm flink:1.20.1-scala_2.12-java17 taskmanager

# MySQL 8.0 源库（binlog ROW + FULL）
docker run -d --name poc-mysql --network dataark-poc   -e MYSQL_ROOT_PASSWORD=... -e MYSQL_DATABASE=dataark_src   -e MYSQL_USER=dataark -e MYSQL_PASSWORD=... mysql:8.0   --server-id=1 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL

# 源库授权（必须）：
# GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'dataark'@'%';
# 快照需要全局读锁时再加：GRANT RELOAD ON *.* TO 'dataark'@'%';  -- 或动态权限 FLUSH_TABLES
# DBA 不给 RELOAD：在数据源上打开「快照不加锁」即可（见 §6.5.1 与 ADR-0055）

# Flink CDC 3.7 CLI（$CDC_HOME，lib/ 需含 mysql/doris pipeline connector 与 mysql-connector-j）
$CDC_HOME/bin/flink-cdc.sh /work/pipeline.yaml --flink-home /opt/flink   -t remote -Djobmanager.rpc.address=poc-jm -Drest.address=poc-jm -Drest.port=8081   --jar $CDC_HOME/lib/mysql-connector-j-8.4.0.jar
```

Doris 单机如自建，数值必须 `replication_num=1`；本次 PoC 目标是**远端公司测试 Doris**，
因此只需要 FE HTTP(8030) 与查询口(9030) 可达，并由 DBA 授予受限账号（见 §6.5.6）。

### 6.5.3 成功信号

```text
Pipeline has been submitted to cluster.
Job ID: ad9d9f05c8d5590c7981738010014feb
Job Description: dataark-poc-sync
```

Flink REST：`GET /jobs/{id}` 能查到作业；源端已进入快照读取并生成
`CreateTableEvent{dataark_poc.orders, columns=..., primaryKeys=id}`。

### 6.5.4 验收结果（已执行）

1. 全量：源端 2 行 → Doris `COUNT(*) = 2` ✅
2. 增量：`INSERT(3,4) / UPDATE(1→99.99) / DELETE(2)` → 10~15s 内一致 ✅
3. 逐键一致性：4 行逐列 diff 无差异 ✅
4. 故障恢复：`POST /jobs/{id}/stop`（drain）→ 停机写入 id=5 → `-s <savepoint>` 重启 → 恰好一次、无重复 ✅
5. UNIQUE KEY 乱序覆盖：**未做实测**，但已确认表结构无 sequence 列且
   `enable_unique_key_merge_on_write=true`，即“按写入顺序覆盖”，切换/补数前必须确认版本策略（T005 待办）。

### 6.5.5 Doris 侧最小授权建议（给 DBA）

```sql
-- 建议：不要用 root；只授权专用库
CREATE DATABASE IF NOT EXISTS dataark_poc;
CREATE USER 'dataark_poc'@'%' IDENTIFIED BY '<临时密码>';
GRANT ALL ON internal.dataark_poc.* TO 'dataark_poc'@'%';
-- CDC 建表/写入还需要 LOAD 权限（Doris 2.x 语法示例）
GRANT LOAD ON internal.dataark_poc.* TO 'dataark_poc'@'%';
```

### 6.5.6 完成后的回填

- 把验证结论与 Flink/Doris/MySQL 版本写入 `docs/DEVELOPMENT-PROGRESS.md`（PRD 不记录交付状态）；
- `docs/ADR-0007`：若 YAML 字段与引擎生成结果有差异，修正生成器与本 ADR；
- 清理：删除 PoC 容器、Doris 测试库（`DROP DATABASE dataark_poc`）与本地临时 YAML。

## 6.6 启用 CDC 引擎并做 T006 端到端验证

> 参考复现：平台容器 + Flink 1.20.1 + CDC 3.7 + MySQL 8.0.46 → Doris 3.1.4。
> 实测结论与两个修复（保存点目录、STOPPING 覆盖）见 PRD §6.5 与 ADR-0009。

### 6.6.1 前置

- Flink CDC 3.7.0（`flink-cdc-3.7.0-1.20-bin.tar.gz`）解压到 `$CDC_HOME`，`lib/` 内含
  `flink-cdc-pipeline-connector-mysql/doris` 与 `mysql-connector-j`；
- Flink 1.20.1 安装到 `$FLINK_HOME`；
- 运行平台进程的用户对上述目录可读、可执行 `bash`；
- MySQL 源与 Doris 目标按 §6.5.1 的版本/权限要求准备。

### 6.6.2 平台配置

```yaml
dataark:
  engine:
    flink-cdc-home: /opt/flink-cdc-3.7.0
    flink-home: /opt/flink-1.20.1
    flink-rest-url: http://127.0.0.1:8081
    jars:
      - /opt/flink-cdc-3.7.0/lib/mysql-connector-j-8.4.0.jar
    client-options:
      - -Drest.address=127.0.0.1
      - -Djobmanager.rpc.address=127.0.0.1
    submit-timeout-seconds: 180
    # 优雅停止的保存点目录；drain=true 时 Flink 要求提供，缺失会返回 HTTP 400
    savepoint-directory: file:///tmp/savepoints
```

对应环境变量：`DATAARK_ENGINE_FLINK_CDC_HOME` / `DATAARK_ENGINE_FLINK_HOME` /
`DATAARK_ENGINE_FLINK_REST_URL` / `DATAARK_ENGINE_JARS` / `DATAARK_ENGINE_CLIENT_OPTIONS` /
`DATAARK_ENGINE_SAVEPOINT_DIRECTORY`。
三项关键路径任一为空 = 引擎未配置：保存与试校验仍可用，提交返回 409。

### 6.6.3 验证步骤

```bash
API=http://127.0.0.1:8080/api/v1
TASK=<任务 id>

# 1) 提交
curl -s -X POST $API/tasks/$TASK/submit | jq '.data | {id,status,jobId,message}'
# 期望：status=RUNNING，jobId 为 32 位十六进制

# 2) 状态刷新（等待 Flink 收敛）
RUN=<上一步 data.id>
curl -s -X POST $API/runs/$RUN/refresh | jq '.data.status'

# 3) Doris 落数（在自建测试库内比对，逐键而非只比总数）
# 4) 优雅停止
curl -s -X POST $API/runs/$RUN/stop | jq '.data.status'      # STOPPING
curl -s -X POST $API/runs/$RUN/refresh | jq '.data.status'    # STOPPED

# 5) 从保存点恢复（保存点路径由 Flink 目标目录决定）
curl -s -X POST $API/tasks/$TASK/resume   -H 'Content-Type: application/json'   -d '{"savepointPath":"file:///tmp/savepoints/savepoint-xxxx"}' | jq '.data | {status,trigger,savepointPath}'
```

判定：提交后作业真实出现在 Flink UI/REST；Doris 有数据；停止后作业消失；
恢复后不丢不重（停机期间写入的行恰好一次到达）。

### 6.6.4 常见失败

| 现象 | 原因 | 处理 |
|---|---|---|
| 提交返回 `提交失败（退出码 1）` | CLI 路径/权限、缺少 `--jar`、`-D` 寻址错误 | 看 run 的 `message` 尾部；必要时手工执行同一命令复现 |
| `引擎未配置`（409） | 三个路径未配全 | 补 `dataark.engine.*` 并重启 |
| `server-id 冲突`（409） | 两个任务用同一 server-id 区间 | 在任务里显式指定不同 `serverId` |
| `已有活跃运行`（409） | 上一 run 仍活跃 | 先 stop/cancel，或 refresh 确认已收敛 |
| 提交超时 | 集群慢/网络问题 | 提高 `submit-timeout-seconds`，确认 `flink-rest-url` 可达 |

### 6.6.5 源库时区：CDC 启动即崩溃（2026-12-03 现场事故）

**现象**：提交后作业反复 `RESTARTING`，JobManager 日志出现：

```text
ValidationException: The MySQL server has a timezone offset (28800 seconds ahead of UTC)
which does not match the configured timezone UTC.
```

随后点「停止」拿不到保存点（source 不在运行），平台卡在 `STOPPING` 直到 10 分钟超时。

**原因**：`server-time-zone` 是 Debezium 的强校验项，必须等于源库服务器偏移；
早期版本把它写死成 `UTC`。这是**配置缺陷**，与表结构、补数无关。

**现在的行为**：优先级 **数据源页面配置 > `DATAARK_ENGINE_SOURCE_TIME_ZONE` > 自动探测 > UTC**。
探测语句 `SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(), NOW())`，格式化为 `GMT+08:00`（ADR-0054）。

**推荐做法：在「数据源」页面填「服务器时区」**（不需要登录服务器改环境变量）：

| 位置 | 值 | 说明 |
|---|---|---|
| 数据源 → 编辑 → 服务器时区 | `GMT+08:00` | 留空 = 自动探测；保存时校验，`CST` 会被 400 拒绝 |
| `.env`（可选兜底） | `DATAARK_ENGINE_SOURCE_TIME_ZONE=GMT+08:00` | 数据源没填时生效 |

**自查源库真实偏移**：

```sql
SELECT @@global.time_zone, @@system_time_zone, TIMEDIFF(NOW(), UTC_TIMESTAMP());
-- 08:00:00 → GMT+08:00；不要填 CST（Java 会解析成美国中部时间）
```

**验证**：提交后 `jobs/overview` 应为 `RUNNING`；JM 日志不再出现 `timezone` 关键字。

> 补数不受该缺陷影响（走 JDBC 会话时区），修复前可以先用补数把数据同步过去。

### 6.6.6 停止卡在 STOPPING：用「强制取消」

**什么时候发生**：作业处于失败重启中，`POST /jobs/{id}/stop`（drain）要触发保存点，
但 source 任务没在跑 → `CheckpointException: Not all required tasks are currently running`。
保存点失败后平台**不会**把 run 判死（作业还在），状态保持 `STOPPING`，10 分钟后才超时判 `FAILED`。

**处理（平台内完成，不必登录服务器）**：

1. 任务列表 / 任务详情 / 运行面板点「强制取消」；
2. 等价 API：`POST /api/v1/runs/{runId}/cancel`（`STOPPING` 也允许，这是较新行为）；
3. 平台走 Flink `PATCH /jobs/{id}?mode=cancel`（**不生成保存点**），巡检 30 秒内收敛为 `CANCELED`；
4. 若作业已不在 Flink（404），直接收敛为 `CANCELED`，不用等超时。

**代价**：没有保存点 → 不能 `resume`，下次「启动」会重新做全量快照。

**不要再点一次「停止」**：会重复要保存点，后端直接 409 并提示改用强制取消。

### 6.6.7 Flink Web UI 访问（默认只绑本机）

Flink UI 没有鉴权，部署默认映射到 `127.0.0.1:18083`，从外部打不开是**预期行为**。
三种访问方式：

```bash
# 1) SSH 隧道（推荐）
ssh -L 18083:127.0.0.1:18083 <user>@<服务器>
#    浏览器打开 http://127.0.0.1:18083

# 2) 服务器本机（不开端口）
curl -s http://127.0.0.1:18083/overview
docker exec <flink-jm容器> curl -s http://localhost:8081/jobs/overview
```

**确实需要浏览器直连时**（仅内网可信环境）：

```bash
# .env：去掉主机前缀即绑 0.0.0.0
DATAARK_COMPOSE_FLINK_UI_PORT=18083
# 或安装时：bash install.sh --flink-ui-public
docker compose --profile cdc up -d --force-recreate flink-jobmanager
```

> 重建 JobManager **会杀掉正在跑的作业**；请在没有作业运行时操作。
> 平台侧的「强制取消」已能覆盖停机场景，UI 仅用于排障。

### 6.6.8 结构体检与区间探测（建任务/补数/核对必看）

**建任务前：检查表结构**（任务弹窗底部「检查表结构」）逐表比对源表（MySQL）与目标表（Doris），
把这些"提交后才炸"或"静默错数据"的问题提前暴露：

| 级别 | 编码 | 含义 / 处理 |
|---|---|---|
| ERROR | `SINK_COLUMN_MISSING` | 目标表少列 → 在 Doris `ALTER TABLE ADD COLUMN`，或取消该列映射 |
| ERROR | `SINK_TYPE_MISMATCH` | 目标列更窄（`varchar(10)<varchar(64)`、`bigint→int`、`text→varchar`）→ 改宽/改类型 |
| ERROR | `SINK_NOT_UNIQUE_KEY` | 目标不是 UNIQUE KEY → 重建表；否则更新/删除落不了库、重跑会翻倍 |
| ERROR | `SINK_KEY_MISMATCH` | 目标 Key 列 ≠ 源主键 → 不同源行会被当成同一行覆盖 |
| ERROR | `SOURCE_NO_PRIMARY_KEY` | 源表无主键 → CDC 无法定位 UPDATE/DELETE，需加主键或改同步方式 |
| WARN | `SINK_EXTRA_NOT_NULL_NO_DEFAULT` | 目标多出 NOT NULL 无默认列 → 写入会失败 |
| INFO | `SINK_EXTRA_COLUMN` | 目标多余列，保持默认值/NULL |

> 目标表少列**并非一定不能同步**：把缺失列从映射里取消（并开启部分列更新）也能跑，
> 但那几列在 Doris 里就永远是默认值——要数据完整还是建议补列。

**补数/核对前：探测区间**（弹窗里「探测区间」/「探测边界」）让平台跑一次
`SELECT MIN(col), MAX(col)`，直接填好**左闭右开**的起止值（整数 +1、时间 +1 秒），
不用再去数据库写 SQL 查 `max(id)` / `max(create_date)`。
非数字/非时间列只回原始 MIN/MAX，不给建议值——避免给出错区间。

### 6.6.9 作业「在重启 / 已失败」怎么一眼看到原因

2026-12-03 现场：源库账号缺 `REPLICATION CLIENT`，作业在 Flink 侧无限 `RESTARTING`，
平台状态却是「运行中」——只能登服务器翻 JobManager 日志才发现。

现在平台做了两件事：

1. **单独标出「重启中」**：运行记录里除「运行中」外多一个黄色「重启中」标签
   （`flinkState=RESTARTING`）；此状态下「强制取消」直接可用（重启中的作业取不到保存点）。
2. **根因写进「说明」列**：重启/失败时平台会拉 Flink 的 `/jobs/{id}/exceptions`，
   把最内层 `Caused by` 写进运行记录，例如：

   ```
   集群侧重启中（Flink: RESTARTING）：java.sql.SQLSyntaxErrorException:
   Access denied; you need (at least one of) the SUPER, REPLICATION CLIENT privilege(s)
   ```

常见根因与处置：

| 说明里出现 | 处置 |
|---|---|
| `Access denied ... REPLICATION CLIENT` | 源库账号补权限：`GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO ...`（页面「测试连接」会自动列出缺失项与语句） |
| `Cannot read the binlog filename and position` | 同上（多为缺权限或 `log_bin=OFF`） |
| `Access denied ... RELOAD` | 给 `RELOAD` 或动态权限 `FLUSH_TABLES`；DBA 都不给时在数据源上打开「快照不加锁」 |
| `server has a timezone offset ... does not match` | 数据源填「服务器时区 = GMT+08:00」 |
| `Table ... doesn't exist` | 目标表没建，或表名/库名配错 |

> 附加观察：`flinkState` 只在作业活跃时有值；进入终态后清空（避免历史记录误导）。

### 6.6.10 混合大小写列名（`plan_finish_Time` 这类）

**现象**：作业一启动就 `RESTARTING`，JobManager 里反复出现

```
CalciteContextException: Column 'plan_finish_Time' not found in any table
Suppressed: Referenced column plan_finish_Time is not present in original table.
```

**原因**：Flink CDC 3.7 把 `transform.projection` 交给 Calcite 校验，且 `TransformParser`
显式设了 `SqlParser.Config.withCaseSensitive(true)`（实测字节码 `iconst_1`）。
所以列名**大小写必须逐字一致**；混合大小写的列名在源库不允许改名时就会卡死在这里。
注意：这不是 Doris 缺列（`information_schema` 两侧 `HEX(COLUMN_NAME)` 往往是相同的），
也不是权限问题。

**平台侧的处理（0.2.2 起）**：当某张表是「全列直通 + 不改名」时，平台**不再生成
`transform.projection`** —— Flink CDC 直接透传源表 schema，不经过任何 SQL 解析，问题消失。
只有「部分列」或「列改名」才保留 projection。

> **验证状态（按 AGENTS.md 铁律如实标注）**：
> - **已验证**：Flink CDC 3.7 的 `TransformParser` 反编译可见 `SqlParser$Config.withCaseSensitive` 调用；
>   现场真实报错 `Column 'plan_finish_Time' not found in any table`，且两侧 `HEX(COLUMN_NAME)` 相同；
>   「全列直通省略投影」的判定逻辑有 6 个单测覆盖；含该修复的全量构建 652 用例通过。
> - **未验证**：该修复在**现场集群**的实际效果（需部署 0.2.2 后启动作业确认）。
>   若仍报同一错误，多半是映射列顺序与源表不一致，见下方自检表。

**自检**：

| 你的配置 | 是否受影响 |
|---|---|
| 选全部列、不改名 | 不受影响（自动省略投影） |
| 只选部分列（含混合大小写列） | 仍可能报错 → 先取消该列，或等 Flink CDC 修复 |
| 列改名（含混合大小写） | 同上 |

排查时先看异常栈里有没有 `TransformParser`/`PostTransformOperator`：
有 → 就是这个问题；没有 → 看是不是 Doris 缺列或权限。

### 6.6.11 数据核对的分片方式（主键区间 / 时间区间）

多分片核对时平台要把表切成互不重叠的区间，切分依据由「分片方式」决定：

| 分片方式 | 范围列 | 起止写法 | 适用 |
|---|---|---|---|
| **主键区间**（默认） | 整数列，如 `id` | 整数，如 `1` → `1000000`；**都留空**则由平台按两侧极值自动推导 | 大表按 id 并行，最常用 |
| 时间区间 | 时间列，如 `create_date` | **必须**显式填，ISO 格式 `2026-01-01T00:00:00` | 按「月/日」分段核对 |

要点：

- **单片核对（分片数=1）不需要范围**，直接整表比对；
- 分片数 > 1 时必须填范围列，否则 400：「分片核对必须指定范围列」；
- 时间区间不提供自动推导（各库时间文本格式不一致，猜格式会静默切错）；
- 点「探测边界」会按列类型填好左闭右开区间，并**自动切换**到匹配的分片方式
  （整数列 → 主键区间，时间列 → 时间区间）。

> 历史坑（0.2.2 及更早）：核对弹窗把分片方式写死为「时间」，填 `id` 会被
> 「开始时间格式必须是 ISO」拦住。0.2.3 起可选择，属界面缺陷修复。

### 6.6.12 「修复多余键（删除）」为什么会拒绝

这是**删除生产数据**的入口，平台有三道闸，报错都对应明确原因：

| 报错 | 含义 | 处置 |
|---|---|---|
| 该核对达到扫描上限（未完整核对） | 核对本身没覆盖全表，只知道一部分多余键 | 用范围/分片把核对做完整再修 |
| 复核时扫描达到上限（N 个键） | 复核时键集仍不完整 | 缩小核对范围或分批 |
| 本次复核发现多余键 N 个，超过单次修复上限 M 个 | 数量超过 `dataark.repair.max-keys`（默认 1000） | 分批删，或调整该配置 |
| 该任务已有待确认的修复（rep_xxx，依据核对 rec_yyy） | 同一任务只允许一条待确认计划，上一份还没确认/取消 | 点「载入待确认计划」把那一份调出来确认或取消；**同一核对作业的重复提交是幂等的**（返回既有计划，不再报错），见 §6.6.16 |

要点：

- **扫描面**取「核对作业的扫描上限」与「全局默认」的较大者——所以 3.5 万行的表也能正常复核出 19 个多余键；
- **删除规模**仍受全局默认（1000）约束，避免一次删太多；
- 生成计划**不会删任何数据**：先出计划+删除前快照，确认后才分批执行；
- 需要线下核对时，用差异区的「**导出多余键 CSV**」（UTF-8 BOM，Excel 直接打开不乱码；
  单次最多 1000 条，超过会提示按范围/分片缩小后再导）。

> 历史坑（0.2.3 及更早）：复核扫描被全局默认 1000 卡住，超过 1000 行的表一律报
> 「键集合不完整，不能删」，多余键修复对大表实际不可用。

### 6.6.13 点「启动」提示超时，但任务其实起来了

**现象**：点「启动」后提示"启动请求超时"（0.2.4 及更早是**红色错误**），过 1 分钟内运行记录里
却出现了 RUNNING 的运行。

**原因**：提交要读源/目标表结构、探测源库时区、再让 Flink 接受作业，现场实测常超过
前端 8 秒的全局超时；但后端并未失败，只是没在超时时间内返回。

**处置**：
- 0.2.5 起：提交请求单独放宽到 60 秒；真的超时也走**中性提示**并自动刷新列表，不再误报失败；
- 看到"超时"提示时**不要连点启动**——先看运行记录（30 秒内刷新一次）；
- 若 2 分钟后仍无运行记录，再按 §6.6.9 查 Flink 侧真实状态。

### 6.6.14 核对报「部分分片未完成 / NullPointerException」

**现象**：多片核对里个别分片失败，`首个失败原因：NullPointerException`，结论标「不完整」。

**原因（0.2.5 及更早）**：平台组装扫描行时用了 `List.copyOf(...)`，它**拒绝 null**；
只要该分片范围内某行的**键或比对列**有 NULL，这一片就抛 NPE。
其余分片正常，所以"3 片 0 差异 + 1 片失败"是典型特征。

**处置**：
- 0.2.6 起已修复（NULL 是正常值，按"两侧同为 NULL 不算差异；NULL 与空串算差异"处理）；
- 升级前若遇到：把分片数改成 1 重跑一次，或用范围缩小到没有 NULL 的区间，可绕过；
- 注意「结论不完整」不能当通过——必须让所有分片成功。

### 6.6.15 预检说「缺少 SELECT / SHOW DATABASES」，但库里明明能查

先看预检表格的**判定依据**列，现在会写明授权范围：

| 依据文本 | 含义 | 要不要处理 |
|---|---|---|
| `全局授权 ON *.*` | 最省事，全部可见 | 不用 |
| `库级授权 ON db.*` | 覆盖整库 | 不用 |
| **`仅表级授权（N 张表；新增表需补授权）`** | 只覆盖已列出的表 | 现有表能用；页面会生成完整全局授权 SQL，新增表/其它库前执行它 |
| `库级授权 ON db.*` | 只覆盖默认库 | 当前库能用；页面会生成完整全局授权 SQL，其它库前执行它 |
| `SHOW GRANTS 未列出` | 真的没有 | 按完整授权 SQL 补授权 |

要点：

- `db.table` 形式的**表级授权算有效授权**（0.2.7 起；此前会被误报为"缺失"）；
- `SHOW DATABASES` 不是逐条授予的权限，MySQL 语义是"列出有权限的库"，
  有全局或库级/表级授权即可见；完整脚本会显式授予全局 `SHOW DATABASES`，保证覆盖所有库，
  不再使用“仍看不到库再补 SHOW DATABASES”的旧兜底；
- 实测（MySQL 8.0.46）：仅全局 `REPLICATION SLAVE` / `REPLICATION CLIENT` 并不会让
  `SHOW DATABASES` 看到无权限库；看不到其它库时应执行完整脚本的全局 `SHOW DATABASES` 授权；
- `RELOAD` 是**全局权限，无法按库/表授予**——它缺失只能：给 RELOAD/FLUSH_TABLES，
  或在数据源上开「快照不加锁」（见 §6.6.12 与 ADR）。
- 完整授权 SQL（`grantScript`）只在 `CURRENT_USER()` 可读且（必需权限缺失/未知或缺少全局 SELECT）时生成；
  当前默认库的表级/库级 SELECT 仍判为已具备，但页面会提示范围不足并给出完整脚本。
  脚本固定授予全局 `SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.*`；
  快照加锁时另含 `RELOAD`（注释给出 `FLUSH_TABLES` 二选一替代），快照不加锁时两者都不含。
- 平台**不会自动执行 GRANT**；只提供可复制的单段脚本，DBA 执行后回到数据源重新测试。
- 完整脚本采用全局 SELECT，会读取该 MySQL 上所有业务库，范围大于按库最小权限；
  需要严格最小权限的现场应由 DBA 审批并另行设计库清单，不能把全局脚本当作“最小权限”。
- binlog 问题（`log_bin` / `binlog_format` 等）与授权脚本分开处理；全局基线已满足但仅 binlog 阻断时
  不会生成 GRANT 脚本。

### 6.6.16 「复核并生成计划」提示超时，再点就报 409「该任务已有待确认的修复」

**现象**：点「复核并生成计划（不删除）」后提示超时/失败；再点一次报
`409 CONFLICT：该任务已有待确认的修复（rep_xxxxxxxx）；请先确认或取消它`，
但界面上看不到那份计划，也没法确认或取消。

**原因**：这一步要**重新扫两侧全表取差集**（核对只存抽样差异，用抽样删等于"修一部分、假装修完"），
几十万行的表远超前端 8 秒的全局超时。超时的是**前端**，后端仍在算，
算完就把计划落成 `PENDING` —— 于是第二次请求撞上"同一任务只允许一条待确认"的硬约束。
旧版本（0.2.7 及更早）把这种重试当成冲突，界面上又没有入口去调出那份计划，等于把人堵死。

**处置**（0.2.8 起）：

1. 打开「修复多余键」弹窗时会**自动载入**后端已有的待确认计划（同一次核对的直接进入"确认/取消"；
   来自另一次核对的会明确提示是哪一份）；
2. 同一核对作业重复提交是**幂等**的：返回已有计划（HTTP `200`），不重新复核、不会多出第二条记录；
3. 计划请求单请求超时放宽到 120 秒，Nginx `/api` 读超时放宽到 180 秒；
4. 仍然超时：等后端算完后点「载入待确认计划」，**不要连点生成**（连点不会产生第二份，只会等得更久）。

**排障**（升级前或接口直连）：

```bash
# 看该任务有没有待确认的计划
curl -s -H "Authorization: Bearer $T" "$API/tasks/$TASK/repairs" | jq '.data[]|{id,status,reconcileJobId,plannedKeys}'
# 取消它（不删任何数据），再重新生成
curl -s -X POST -H "Authorization: Bearer $T" "$API/repairs/$REP/cancel" | jq '.data|{id,status}'
```

> 注意：`cancel` 只对 `PENDING` 有效；`confirm` 才是删除，且执行前会再复核一次。

## 6.7 历史补数使用与验证

### 6.7.1 使用顺序（重要）

1. **先停实时任务**（或确认该表当前无 CDC 写入）——补数与实时并发写会互相覆盖（DEVELOPMENT-PROGRESS.md 附录 A B07）；
2. 在任务页打开「补数」，**表可以多选**（一次把多张表排进队列），再填模式、分片列、区间、分片数；
3. 「创建并执行」：每张表各建一个作业；**第一个立即执行，其余排队**（`PLANNED`/排队中），
   前一个结束后由调度器（3 秒一轮）自动拉起下一个——不用再"跑完一张、回来建下一张"；
4. 进度看分片表：状态/尝试次数/读写行数/错误；
5. 部分失败时点「重试失败分片」，已成功分片不会重跑（label 幂等，不会重复写）。

> 队列规则：同一任务同时只允许 **一条 RUNNING**；**同一张表**不允许有两条未结束的补数
> （重复建会把同一段数据灌两遍，DUPLICATE KEY 表直接翻倍）。
> 前一个作业失败不会卡住队列，后面的表继续跑，失败的留在 `FAILED` 等你决定是否重试。
>
> 平台进程在补数中途重启时，作业可能停在 `RUNNING`：先「取消」（未执行分片置 SKIPPED），
> 队列即恢复推进；需要的话再对该作业「重试失败分片」。

### 6.7.2 参数经验值

| 场景 | 分片数 | batchSize | 说明 |
|---|---|---|---|
| 小表（< 100 万行） | 2–4 | 2000 | 一次跑完即可 |
| 中等表（千万级） | 8–16 | 2000–5000 | 每片独立可重试 |
| 大表（亿级） | 32–64 | 5000 | 建议业务低峰、分批排期 |

### 6.7.3 验证步骤（G14，尚未完成）

```bash
API=http://127.0.0.1:8080/api/v1
TASK=<任务 id>

# 1) 创建（KEY 模式，1..100001 切成 4 片）
curl -s -X POST $API/tasks/$TASK/backfills -H 'Content-Type: application/json' -d '{
  "tableName":"orders","mode":"KEY","rangeColumn":"id",
  "rangeStart":"1","rangeEnd":"100001","shardCount":4,"batchSize":2000,"maxAttempts":3
}' | jq '.data | {id,status,totalShards}'

# 2) 执行
JOB=<上一步 id>
curl -s -X POST $API/backfills/$JOB/start | jq '.data | {status,succeededShards,failedShards,rowsLoaded}'

# 3) 分片明细
curl -s $API/backfills/$JOB/shards | jq '.data[] | {shardIndex,status,rowsRead,rowsLoaded}'

# 4) 逐键核对（不要只比总数）
#    SELECT COUNT(*), MIN(id), MAX(id) 以及按 id 分桶比对源/目标
```

判定：分片全部 SUCCEEDED；目标行数与源区间一致；抽检字段一致；
人为让某片失败后「重试失败分片」能收敛为 SUCCEEDED 且**总数不变**（验证 label 幂等）。

### 6.7.4 常见失败

| 现象 | 原因 | 处理 |
|---|---|---|
| `分片数过多：主键区间只有 N 个取值` | 区间比片数小 | 减少分片数或放宽区间 |
| `表 X 不在任务配置的同步表里` | 选错表 | 先在任务里加表并保存新版本 |
| 分片 FAILED 且 `Status=Fail ... too many filtered rows` | 目标表结构不匹配/脏数据被过滤 | 看 `ErrorURL`，先对齐列类型 |
| 全部分片成功但目标行数偏少 | 目标表 UNIQUE KEY 覆盖或过滤 | 核对 B05 版本策略与 column 映射 |
| 重试后总数翻倍 | **不应发生**（label 幂等） | 立即停止并排查 label 是否被改；上报缺陷 |

## 6.8 集群容量不足时的排队（B01）

### 6.8.1 现象与预期

提交任务时若集群 slot 不够，run 会进入 **`QUEUED`（排队中）**，而不是直接失败：

```bash
curl -s $API/engine/capacity | jq '.data'
# {"configured":true,"slotsTotal":1,"slotsAvailable":0,"slotBudget":0,
#  "slotsInUse":1,"queuedRuns":2,"message":"ok"}

curl -s -X POST $API/tasks/$TASK/submit | jq '.data | {status,message}'
# {"status":"QUEUED","message":"已排队：集群 slot 不足：需要 1 个，当前可用 0 个"}
```

资源释放后由定时器（默认 20s）按 FIFO 推进；也可手动：

```bash
curl -s -X POST $API/engine/queue/drain | jq '.data'        # 返回本次提交数
curl -s -X POST $API/runs/$RUN/retry   | jq '.data.status'  # 单条手动重试
```

### 6.8.2 语义要点

| 行为 | 说明 |
|---|---|
| 排队顺序 | 按**插入顺序**（FIFO，不插队：队首进不去则整体等待） |
| 排队是否占资源 | 不占；但占用「该任务一个活跃 run」的位置，所以同一任务不能既跑又排 |
| 取消排队 | 直接 `POST /runs/{id}/stop` → `CANCELED`（不触碰集群） |
| 提交撞资源不足 | 自动退回 `QUEUED` 并记录原因，**不记 FAILED** |
| 关闭排队 | `DATAARK_ENGINE_QUEUE_ENABLED=false`：容量不足直接 409（含需要/可用数字） |
| 配额 | `SLOT_BUDGET` 限制平台总量；`MAX_PARALLELISM_PER_TASK` 限制单任务（超了 400） |

### 6.8.3 排障

| 现象 | 检查 |
|---|---|
| 一直 QUEUED | `GET /engine/capacity` 的 `slotsAvailable`；确认 TM 数量与 slot 配置；检查 `slot-budget` 是否被占满 |
| QUEUED 但集群明明有空 | 平台 `slotsInUse` 是否偏大（有 STOPPING 未收敛的 run）；必要时 refresh 让终态收敛 |
| 提交 409 说超出配额 | `slotsInUse + 并行度 > slot-budget`，调大预算或降低并行度 |
| 队列不推进 | 调度器每 20s 一次；看日志 `排队推进失败`（集群不可达时本轮停止） |

## 6.9 乱序写入与 sequence 列（B05）

### 6.9.1 为什么会回退

Doris UNIQUE KEY 在没有 sequence 列时**按到达顺序覆盖**。CDC 或补数一旦乱序（旧事件后到），
目标表就会留下旧值，而且**不报错**。真实 Doris 3.1.4 实测：

| 写入顺序 | 无 sequence | 有 sequence |
|---|---|---|
| v1 → v2 → v1(迟到) | `v1`（回退） | `v2`（保留新值） |

### 6.9.2 什么时候必须配

| 源表情况 | 建议 |
|---|---|
| 有单调整型版本列（如 `update_version`/自增版本） | **配** `sequenceColumn` |
| 有 `update_time` 且时钟可信、不被回拨 | 可配（注意批量补历史时时间必须单调） |
| 只有主键、无更新时间 | 不能配（没有可信序列），依赖 T008 核对发现回退 |

配置位置：任务编辑弹窗「sequence 列」，填**目标列名**，且该列必须在字段映射里。

### 6.9.3 验证方法（小表）

```sql
-- 目标表应带这个属性
SHOW CREATE TABLE ods.orders;
-- PROPERTIES("function_column.sequence_col" = "ver", ...)
```

按「新 → 旧」顺序写两次同主键，确认最终值是新值：
```bash
# 用平台补数或 CDC 制造乱序，然后
SELECT id, ver, updated_at FROM ods.orders WHERE id = 1;   -- 应保留较大 ver
```

### 6.9.4 补数 Stream Load 协议（T007 已修正）

真实 Doris 要求：**PUT** + `Expect: 100-continue`（并真的等待）+ 跟随 **307** 到 BE。
用 POST 会被拒绝（`Request method 'POST' is not supported`）；不带握手会被拒绝
（`There is no 100-continue header`）。平台客户端已按此实现，改协议时以本文为准。

## 6.10 补数与实时同步并发（B07）

### 6.10.1 现象

| 场景 | 写入序列 | 最终值 |
|---|---|---|
| 无 sequence 列 | CDC 写 v10 → 补数迟到写 v5 | `v5`（旧值覆盖新值） |
| 有 sequence 列 | ver 10 → 5 → 11 → 6 交替 | `ver=11`（收敛到最新） |

两种情况下 Doris 都返回 `Success`，不报错——所以必须靠平台拦截与核对。

### 6.10.2 平台规则

| 另一侧 | 未配 sequence | 已配 sequence |
|---|---|---|
| 实时在跑 | 补数 **409** | 允许 |
| 补数未结束 | 提交实时 **409** | 允许 |
| 空闲 | 正常 | 正常 |

被拒时按提示二选一：先停另一侧，或给任务配 sequence 列（目标列名，须在字段映射里）。

### 6.10.3 排障

| 现象 | 处理 |
|---|---|
| 补数报 409「正在实时同步」 | 任务页停止运行后再补数；或配 sequence 列 |
| 提交报 409「有进行中的补数」 | 等补数结束，或在补数弹窗点「取消」 |
| 配了 sequence 仍然数据回退 | 检查该列在源端是否真的单调（时钟回拨/回填历史会破坏单调） |
| 怀疑历史并发写脏了数据 | T008 核对要按「同键字段回退」比对，不只比数量 |

## 6.11 数据核对使用与解读（T008）

### 6.11.1 怎么跑

任务页 →「核对」→ 选表、填组合键（目标列名，逗号分隔）→ 可选填范围（按月/日）→「创建并核对」。

```bash
API=http://127.0.0.1:8080/api/v1; TASK=<任务 id>
curl -s -X POST $API/tasks/$TASK/reconciliations -H 'Content-Type: application/json' -d '{
  "tableName":"orders","keyColumns":["id"],
  "rangeMode":"TIME","rangeColumn":"created_at",
  "rangeStart":"2026-11-01T00:00:00","rangeEnd":"2026-12-01T00:00:00"
}' | jq '.data.id'
curl -s -X POST $API/reconciliations/$JOB/start | jq '.data | {status,missingKeys,extraKeys,fieldDiffs,truncated}'
curl -s "$API/reconciliations/$JOB/diffs?kind=FIELD&limit=20" | jq '.data'
```

### 6.11.2 怎么解读（关键）

| 结果 | 含义 | 下一步 |
|---|---|---|
| `truncated=true` | **未完整核对**（到扫描上限） | 加 `maxKeys` 或按时间/主键缩小范围重跑，**不能当作一致** |
| `missingKeys>0` | 源端有、目标端没有 | 对该键/区间发起补数；检查过滤条件 |
| `extraKeys>0` | 目标端有、源端没有 | 可能源端删除未同步（`sink.enable-delete`）或曾用别的任务写入 |
| `fieldDiffs>0` | 同键不同内容 | 看样本的列与两侧值：类型/精度问题（B22）还是乱序回退（ADR-0013） |
| `sequenceProtected=false` | 未配 sequence 列 | 差异可能来自历史并发/乱序写入，先看 ADR-0013/0014 再下结论 |

### 6.11.3 常见误判

| 现象 | 原因 |
|---|---|
| 全表 `COUNT(*)` 一样但有 `missingKeys` | 数量相等 ≠ 内容一致（PRD 原则） |
| 差值里全是小数 | 精度归一已处理 `1.50==1.5`；仍有差异说明真的不同或列类型不一致 |
| 差异键都是最近几分钟的数据 | 实时同步还没写完 / 与补数并发写（B07） |
| 大表核对很慢 | 全量扫描、单线程（B21）；用范围缩窄 |

## 6.12 真实环境复现记录

环境：MySQL 8.0 容器（隔离库 + 5000 行）+ 真实 Doris 3.1.4（隔离库）+ 平台 jar。

| 项 | 结果 |
|---|---|
| 补数（KEY 模式 4 片） | 全部 SUCCEEDED，`rowsLoaded=5000`，18.2s |
| 全量核对 | 5000/5000 行、5000/5000 键，0 差异，1.0s |
| 注入差异后核对 | 精确报 `missing=1 extra=1 field=1`，样本含键/列/两侧原值 |
| 截断核对（maxKeys=100） | `truncated=true`，前缀内真实差异精确报 1 条 |
| 单日范围核对 | 2026-11-02 当天 631 行一致 |

### 排障经验（都是真实踩到的）

| 现象 | 根因 | 处理 |
|---|---|---|
| `rowsRead > rowsLoaded`，总数偏少 | Stream Load label 按分片复用，第 2 批起被 Doris 去重丢弃 | 已修：label 带批次序号 + 读取按分片列排序 |
| 目标时间比源端多 8 小时 | 补数 JDBC URL 硬编码 `serverTimezone=UTC` | 已修：统一 `MysqlJdbcUrls`（按会话时区渲染墙上时间） |
| 核对报 `Unknown database '`db`'` | JDBC URL 里给库名加了反引号 | 已修：URL 只做百分号编码 |
| 截断核对报大量缺失/多余 | 两侧未排序，各取任意 N 行 | 已修：按组合键排序，两侧同一键前缀 |

> 结论：这 4 个问题都**不会**被假实现的单元测试发现（桩每次都返回成功）。
> 详见 ADR-0016。

### 6.12.1 复现方式（一键）

上面这套环境已脚本化，发版前请直接跑：

```bash
export DORIS_HOST=??? DORIS_PWD=???      # 只从环境变量读，不要写进文件
bash tests/e2e/run.sh                    # 全绿 rc=0；有失败会逐条列出并 rc=1
```

脚本会自动起隔离 MySQL、造 5000 行、建 Doris 库表、起平台、跑补数 + 四轮核对、断言、清理
（失败也清理）。详见 `tests/e2e/README.md`。

## 6.13 Kettle 迁移使用与排障（T009）

### 6.13.1 怎么用

页面：顶部导航「Kettle 迁移」→ 上传 `.kjb` / `.ktr` / `.zip` → 看报告与草稿 → 按草稿到「同步任务」建任务。

```bash
API=http://127.0.0.1:8080/api/v1
curl -s -F 'file=@./orders.ktr' $API/migrations | jq '.data[] | {id,file:.fileName,migratable,unsupported}'
curl -s $API/migrations/<id> | jq '.data.report.warnings'
```

### 6.13.2 报告怎么读

| 现象 | 含义 | 处理 |
|---|---|---|
| `migratable=false` | 有脚本/命令/HTTP 步骤，或映射不全 | 看 `steps[].reason`：脚本类需人工改写为平台步骤 |
| `sourceTable=null` | SQL 含 JOIN/UNION/子查询 | 人工拆成单表，或先在源端建视图再迁 |
| `warnings` 有「通配符列」 | `SELECT *` | 手工补全列映射 |
| `warnings` 有「多个写入步骤」 | 一个转换写多张表 | 拆成多个任务（B25 会做自动拆分） |
| KJB 上传后只有条目 | 作业编排不迁移 | 对其中每个 `.ktr` 单独上传 |

### 6.13.3 被拒怎么办

| 错误信息 | 原因 | 处理 |
|---|---|---|
| `文件未通过安全检查：...DOCTYPE...` | 含 DTD（XXE 风险） | 用 Kettle 重新导出（标准导出不含 DOCTYPE），或手工删掉 DOCTYPE |
| `压缩包条目包含上级目录穿越（Zip Slip）` | zip 里有 `../` | 重新打包，确保条目是相对路径 |
| `条目 ... 解压后超过 5MB` / `解压后超过 20MB` | 包过大或疑似炸弹 | 只打包需要的 `.kjb/.ktr` |
| `不允许嵌套压缩包` | zip 里还有 zip | 先解开再打包 |
| `只接受 .kjb / .ktr / .zip` | 扩展名不对 | 改扩展名或重新导出 |

> 记住：**平台从不执行文件内容**。被拒不是「不支持你」,而是文件里存在不安全结构。

## 6.14 核对差异 → 补数（B20）与迁移草稿 → 建任务（B27）

### 6.14.1 差异直接补数

核对弹窗里点「按差异键补数」。等价 API：

```bash
API=http://127.0.0.1:8080/api/v1; TASK=<任务>; REC=<核对 id>
curl -s -X POST $API/tasks/$TASK/backfills/from-reconcile \
  -H 'Content-Type: application/json' \
  -d "{\"reconcileJobId\":\"$REC\"}" | jq '.data | {mode,status,message}'
```

返回 message 会写明「覆盖 N 个键」以及未修复项。**补数完成后要再核对一次**，别把「补数成功」当「数据已一致」。

| 情况 | 行为 |
|---|---|
| 只有多余键 | 拒绝：补数不删除目标端多出的行（需要人工处理，见 B29） |
| 核对被截断 | 拒绝：差异只覆盖已扫描前缀，先加大 maxKeys 重跑核对 |
| 组合键 / 非整数主键 | 拒绝：请改用区间补数（B28） |
| 差异数 > 样本数 | 允许，但 message 会提示还有多少键未覆盖 |

### 6.14.1.1 真实闭环复现记录

`bash tests/e2e/run.sh` 内含该闭环，跑一次即可复核：

| 断言 | 期望 |
|---|---|
| 补数模式 | `KEYS`，覆盖 2 个差异键 |
| 说明（`notes`） | 含「覆盖 2 个键」「多余键 … 无法通过补数修复」 |
| 补数后复核 | 缺失 0 / 字段 0 / **多余 1**（多余键补数删不掉） |
| 键级校验 | id=20 金额回源、id=10 补回 |
| 人工删除多余键后 | 三类差异全归零 |

> 注意：该接口是「创建 + 启动」，返回时是 `RUNNING`；断言前必须轮询到终态。
> 说明在 `notes`，`message` 只有执行状态 —— 前端展示请优先用 `notes`。

### 6.14.2 迁移草稿建任务

迁移页 →「按草稿建任务」→ 跳到任务页并打开新建弹窗，已预填数据源（按 host 匹配）、表名、列映射。

弹窗顶部的「这是从 Kettle 迁移草稿预填的」提示**必须逐条核对**：草稿只是建议，数据源与表映射要以实际为准。
匹配不到数据源时该字段为空，需要手动选择（平台不猜）。

## 6.15 断点续跑与 Stream Load 严格模式

### 6.15.1 断点续跑（真实演练结论）

演练场景：目标表 `note VARCHAR(8)` 比源表 `VARCHAR(64)` 窄，`id=1300` 放一条 24 字符的 note
→ 第 2 片 Stream Load 失败 → 作业 `PARTIAL`。

| 步骤 | 结果 |
|---|---|
| 首次补数 | `PARTIAL`，成功 3 片 / 失败 1 片（失败片正是含坏数据的区间） |
| 修复数据后 `retry-failed` | 只重跑失败片 → `SUCCEEDED`，成功片的 attempts/rowsLoaded 不变 |
| 终态 | 目标 4000 行 = 源端 4000 行 |

```bash
curl -s -X POST $API/backfills/<job>/retry-failed | jq '.data | {status,succeededShards,failedShards}'
curl -s $API/backfills/<job>/shards | jq '.data[] | {shardIndex,status,attempts,rowsLoaded,lastError}'
```

### 6.15.2 排障：补数失败先看分片

| `lastError` 关键字 | 含义 | 处理 |
|---|---|---|
| `被过滤` / `too many filtered rows` | 数据质量问题（类型/长度/精度不匹配） | 按 `ErrorURL` 看被过滤的行，修源数据后 `retry-failed` |
| `Label Already Exists` | 该批已成功过（幂等跳过），不是错误 | 无需处理 |
| `Publish Timeout` | 已入库但暂不可见 | 视为成功；稍后核对确认 |
| 连接/超时 | 网络或 BE 不可用 | 网络恢复后 `retry-failed` |

### 6.15.3 关于 attempts 字段

`attempts` 表示**本轮尝试次数**，不是累计：

- `retry-failed` 会把失败分片的 `attempts` 归零，否则 `maxAttempts` 已用尽时重试一次都不会执行；
- 想确认「重试过几次」请看审计日志（`BACKFILL_RETRY` 记录）或分片状态变化；
- 累计次数不可见已登记 B31。

### 6.15.4 strict_mode 已固定开启

补数写入使用 `strict_mode: true`：类型/长度/精度不匹配的行会让该批**整体失败**，而不是被静默改坏。
若现场遇到「以前能过现在报错」，多半是源数据与目标列定义不一致——那正是需要修的地方。

## 6.16 本机全栈一键复现（含 slot 规划）

> 用途：在一台机器上把 **MySQL 8.0 → Flink CDC 3.7 → Doris 3.1.4 + 平台** 全套跑起来，
> 用来验收功能、复现问题、给新同事演示。**不是生产部署方式**。
>
> 参考复现（本机 Docker Desktop，清空状态目录后从零开始）：
> `up --slots 8 --seed --start` 全程 **2 分 21 秒**，结束时 CDC 作业已 `RUNNING`，
> 源库插 2 行后 25 秒内目标端可见；平台容量显示 `slotsTotal=8 / available=7 / inUse=1`。

```bash
# 首次（会构建镜像、下载 Flink CDC 约 20MB、生成随机口令）
mvn -f backend/pom.xml -B -DskipTests package
bash deploy/scripts/loop-stack.sh up --slots 8 --seed

# 常用
bash deploy/scripts/loop-stack.sh status          # 容器 + Flink 概览
bash deploy/scripts/loop-stack.sh logs doris-fe   # 看某个服务日志
bash deploy/scripts/loop-stack.sh down            # 停（数据卷保留）
bash deploy/scripts/loop-stack.sh down --purge    # 停并删数据卷
```

产物与口令都在仓库根 `.loop/`（已 gitignore）：

| 路径 | 内容 |
|---|---|
| `.loop/secrets.env` | MySQL / Doris 口令、`DATAARK_MASTER_KEY`（优先复用仓库根 `.env` 的同名值） |
| `.loop/data/dataark.db` | 平台元数据库（数据源、任务、审计） |
| `.loop/data/initial-admin-password.txt` | 首次部署的管理员初始密码 |
| `.loop/flink-cdc/` | Flink CDC 发行版 + mysql/doris 连接器 + JDBC 驱动 |
| `.loop/app.jar` | 平台 jar（挂载进容器，改代码后重新 package + `up` 即可） |

### 6.16.1 slot 怎么定

```
需要的 slot ≈ 同时运行的同步任务数 × 各自并行度
并行度按 slot 规划（已验证 1~4；>4 会被平台拒绝）
```

| 档位 | 并发任务 | 建议 slot | 命令 |
|---|---|---|---|
| 最小 | 2 | 4 | `up --slots 4`（1 TM × 4 或 2 TM × 2） |
| 推荐 | 4 | 8 | `up --slots 8`（2 TM × 4） |
| 高吞吐 | 8 | 16 | `up --slots 16 --per-tm 4`（4 TM × 4） |

内存按 **2–4 GB / slot** 给（`--tm-mem` 是该 TM 的进程内存，除以 `--per-tm` 即每 slot 内存）：
`up --slots 8 --per-tm 4 --tm-mem 8192` = 2 个 8GB 的 TM，每 slot 约 2GB。

> 依据与边界见 [SIZING-onepage.md §Flink](SIZING-onepage.md)：作业 slot = 并行度【实测（代码）】、
> TM 内存 2–4 GB/单元【判断，未验证】。加 slot 不会让**同一个**任务更快，只影响能同时跑几个任务。

### 6.16.2 脚本替你做掉的四件事（都是踩过的坑）

1. **Flink CDC 发行版**：官方 bin 包 `lib/` 里**只有** `flink-cdc-dist-*.jar`，
   不含 `mysql`/`doris` pipeline 连接器；不补的话 CLI 报
   `Cannot find factory with identifier "mysql" in the classpath`。
   脚本会补 `flink-cdc-pipeline-connector-{mysql,doris}-3.7.0-1.20.jar` 与 `mysql-connector-j`。
2. **Doris FE 起不来**：镜像默认 `-Xmx8192m` 且开启容器探测，JDK17 在 cgroup v2 下会抛
   `CgroupInfo.getMountPoint() ... anyController is null`。脚本生成一份 `fe.conf`，
   改成 2g 堆并加 `-XX:-UseContainerSupport`。
3. **平台镜像必须有 bash**：仓库生产镜像（`deploy/docker/server`）是 alpine + jlink 精简运行时，
   没有 bash，执行不了 `flink-cdc.sh`；本栈用 `deploy/docker/loop-server/Dockerfile`
   （temurin:21-jre + 从 flink 镜像拷 `/opt/flink`）。
4. **MySQL 版本**：8.0.x 与 8.4.x 都可跑 CDC（8.4.5 已实测，见 ADR-0056）。
   本栈的 `mysql:8.0` 只是"够用且镜像小"的选择，不是硬性要求。
   > **2026-12-04 修正**：此前这里写过"8.4 拿不到位点"，**是错的**——连接器会先探
   > `SHOW BINARY LOG STATUS` 并自动回落，8.4 上走新语法。

### 6.16.3 端口与账号（默认值）

| 组件 | 地址 | 账号 |
|---|---|---|
| 平台 API | `http://127.0.0.1:8081` | `admin`（密码见 `.loop/data/initial-admin-password.txt`） |
| 前端（`--web`） | `http://127.0.0.1:8080` | 同上；`/api` 由 Nginx 反代 |
| Flink UI | `http://127.0.0.1:18081` | — |
| Doris FE | `127.0.0.1:9030`（HTTP 8030） | `dataark`（专用账号，口令见 `.loop/secrets.env`） |
| MySQL | `127.0.0.1:13306` | `dataark`（同上） |

> Flink 用 **18081** 而不是 8081：8081 留给平台直连端口，而 Flink 官方默认 REST 端口也是 8081，
> 两者必须错开（踩过：端口冲突导致平台容器起不来）。
>
> Doris 的 `root` 在本栈里**没有口令**：实测这版 Doris 上 `SET PASSWORD FOR 'root'`
> 执行不报错但不生效，所以平台一律用专用账号 `dataark`（只授权 `ark_demo`）。

### 6.16.4 与 compose.dev.yml 的分工

| 文件 | 内容 | 适用 |
|---|---|---|
| `deploy/compose/compose.dev.yml` | 平台 + 前端，连你自己的 MySQL/Doris/Flink | 接真实环境、接近生产形态 |
| `deploy/compose/compose.loop.yml` | 自带 MySQL + Doris + Flink + 平台 | 本机复现闭环、演示、回归 |

### 6.16.5 常见问题

| 现象 | 处理 |
|---|---|
| `up` 卡在构建镜像 | 首次要把 Flink 发行版拷进镜像（约 500MB），耐心等；后续走缓存 |
| Flink slot 数不对 | `up --slots N` 会 `--scale taskmanager=M`；若之前手工起过 TM，先 `down` |
| 平台报「CDC 引擎未配置」 | 检查 `.loop/flink-cdc/lib/` 四个 jar 是否齐全；`logs dataark-server` 看挂载 |
| 重建后任务在跑但没数据 | 重建 Flink 集群会中断作业，需在界面上重新「启动」 |
| 页面菜单比预期少 / 版本号很旧 | 本地同名前端镜像可能是旧构建。`--web` 会**每次重建**前端镜像；浏览器还要强刷（Ctrl+Shift+R） |
| 想复用旧环境的数据 | 把旧的 `data/dataark.db` 与 `initial-admin-password.txt` 拷进 `.loop/data/`，并保证 `DATAARK_MASTER_KEY` 与旧的一致 |

## 7. 排错

| 现象 | 原因 | 处理 |
|---|---|---|
| 页面显示「无法连接后端服务」 | 后端未启动 / 端口不一致 / 代理目标错误 | 先 `curl http://127.0.0.1:8080/api/v1/health`；核对 `frontend/.env` 的 `DATAARK_WEB_PROXY_TARGET` |
| 保存数据源报 `MASTER_KEY_MISSING` | 未配置主密钥 | 按 §2.1 生成并设置 `DATAARK_MASTER_KEY` 后重启 |
| 报 `SECRET_DECRYPT_FAILED` | 密文被篡改、AAD 不匹配或更换了主密钥 | 编辑该数据源重新录入密码；生产环境应走密钥轮换流程 |
| 连接测试提示「认证失败」 | 账号密码错误 | 核对账号；`code=1045` 表示 Access denied，不区分账号或密码错误 |
| 连接测试提示「端口不可达」 | 网络不通 / 端口错误 / 服务未起 | 从**运行后端的机器**上测试端口连通性，不是从浏览器所在机器 |
| 创建数据源提示「禁止连接云元数据地址」 | 填写了 169.254.x 地址 | 使用真实数据库地址；该限制用于防止 SSRF |
| 创建数据源提示「主机不在允许列表内」 | 配置了 `DATAARK_ALLOWED_HOSTS` | 把主机加入白名单或清空该配置 |
| 状态显示「未测试」并持续存在 | 从未测试，或修改过连接信息后状态被重置 | 点击「测试」重新探测，UP 仅代表连接可用 |
| 后端启动即失败，提示端口占用 | 8080 被占用 | `DATAARK_SERVER_PORT=8081 java -jar ...`，同步修改前端代理目标 |
| Maven 卡在下载/连接超时 | 全局 settings 指向不可达内网仓库 | 使用 `-s deploy/config/maven-settings.example.xml`，或改用可达的镜像 |
| `pnpm install` 报 `ERR_PNPM_IGNORED_BUILDS` | pnpm 11 默认禁止依赖安装脚本 | 已由 `frontend/pnpm-workspace.yaml` 的 `allowBuilds` 放行 esbuild/vue-demi；新增依赖需评估后加入 |
| `vue-tsc` 报版本不匹配 | Node/pnpm 版本过旧 | 使用 Node ≥ 20.19 + pnpm 11 |
| 健康接口 `version` 显示 `@project.version@` | 直接用 IDE 运行未经过 Maven 资源过滤 | 先 `mvn package`，再 `java -jar`；或在 IDE 中启用 Maven 资源处理 |
| Docker 命令报 `failed to connect to the docker API` | Docker Desktop 未启动 | 启动 Docker Desktop 后重试（本机未验证项） |

## 8. 日志与追踪

- 日志模板包含 `traceId`：`INFO [traceId=...] ...`；
- 页面展示的 traceId 与响应头 `X-Trace-Id`、后端日志一致，报障时请提供该值；
- 后端日志默认输出到 stdout，容器部署由 Docker 收集；本地如需落盘请自行重定向。

## 10. 上线交付（T011）

> 这一节是**上线操作手册**：按顺序执行即可。所有步骤都在真实环境演练过（备份恢复见
> `tests/backup-restore/run.sh`，性能见 `docs/PERF.md`）。

### 10.0 部署形态：**仅支持单实例**（必须知道）

**本平台只支持单实例部署，不支持多实例/水平扩展。**

原因（不是配置问题，是当前设计的一部分）：

| 组件 | 为什么不能多实例 |
|---|---|
| 登录会话（B12） | `SessionStore` 保存在**进程内存**里，没有共享存储。多实例时负载均衡把用户下一个请求打到另一台 → 随机 401「掉登录」，且极难复现 |
| 排队推进（B01） | `RunQueueScheduler` 每 20s 从元数据库读队列并推进；多实例会**同时推进同一批队列**，抢着提交 |
| 运行状态巡检（B02） | 同上，多个实例会重复刷新同一批作业状态 |
| 补数/核对执行 | 作业状态在进程内驱动（分片调度、Stream Load），没有跨实例的分布式锁与租约 |

**因此：**

- 不要用负载均衡把流量分发到两个以上 dataark-server 实例；
- 不要用「多副本 + 共享一个 SQLite 文件」的方式扩容 —— SQLite 也不支持多进程并发写；
- 需要更高可用性时，正确路径是**先**做 B37（会话换 Redis 共享存储）+ 调度加分布式锁，
  而不是直接起两个副本；
- 前端静态资源与后端同源部署（Nginx + 单个后端），这一层可以起多个 Nginx。

当前明确的部署形态：**一个 dataark-server 进程 + 一个 Nginx + 一个 SQLite 元数据库**。
会话在进程内存里，因此**重启即所有用户需重新登录**，这是可接受且已记录的行为。

### 10.1 上线前检查清单

| 检查项 | 怎么确认 | 不通过的后果 |
|---|---|---|
| 主密钥已生成并安全保存 | `openssl rand -base64 32`，记录在密钥管理系统 | 没有它，数据源密码无法加密/解密 |
| 主密钥**不在**代码库/镜像里 | `git grep` + 镜像 inspect | 泄漏后所有数据源凭据失守 |
| 主密钥**单独**备份（不与数据库备份放一起） | 参见 10.4 | 备份泄露 = 凭据泄露 |
| **管理员密码**已设定（`DATAARK_ADMIN_PASSWORD`） | 见 10.2 | 未设定时平台随机生成并写文件，需人工取走 |
| 初始密码文件已删除 | `ls data/initial-admin-password.txt` | 留在磁盘上等于备用后门 |
| 所有调用方脚本都会带 token | 见 10.6.1 | 未带 token 的脚本会 401 |
| Doris 账号可写目标库 | `SHOW GRANTS` + 一次测试写入 | 补数/CDC 会失败 |
| Doris 建表权限（如需自动建表） | 与 DBA 确认 | CDC 首启失败 |
| 源库 CDC 权限（REPLICATION SLAVE/CLIENT） | `SHOW GRANTS` | 实时同步起不来 |
| 磁盘余量 ≥ 10 倍元数据库大小 | `df -h` | 备份/恢复时空间不足 |
| **容器日志有上限**（见 10.11） | `docker compose config \| grep -A3 logging` | 默认 json-file 不轮转，长期运行写满磁盘 → 平台整体停摆 |
| **版本可追溯**（见 10.11） | `curl -s :8080/api/v1/health` 看 `version` / `commit` | 出问题时分不清现场跑的是哪个包、哪个提交 |
| **知道 JM 重建后怎么恢复**（见 10.12） | `运维中心 → 作业恢复`；确认候选与恢复源 | 无 HA 时 JM 重建=作业全丢且不自愈，表从那一刻停止更新 |
| 已确认目标表 key 模型（UNIQUE/DUP） | `SHOW CREATE TABLE` | DUP 模型下补数会重复 |
| **是否配置 sequence 列**（乱序业务必备） | 任务页确认 | 迟到数据覆盖新值（ADR-0013） |
| **部署为单个后端实例**（见 10.0） | `ps`/容器编排确认只有 1 个 dataark-server | 多实例会随机掉登录、重复推进队列 |
| 审计保留期已与业务方确认 | 见 10.8 | 保留过短会断掉追责链，过长会拖慢查询 |
| **机器规格按 `docs/SIZING.md` 算过**，不是拍脑袋给的 | 用「最大表行数 ÷ 2774」与「单次核对 ≤ 50 万键」核算 | 规格不足会表现为补数超窗口、核对被截断 |

### 10.2 部署步骤

> 机器规格先按 [docs/SIZING.md](SIZING.md) 算（三档：最小 2–4C/4G、推荐 4–8C/8G、高吞吐 8–16C/16G）；
> 下面命令里的 `-Xmx` 就是该文档 §2 给出的值。


```bash
# 1) 准备元数据目录与密钥（密钥不要写进脚本）
export DATAARK_STORAGE_PATH=/opt/dataark/data/dataark.db
export DATAARK_MASTER_KEY='<32 字节 base64>'
export DATAARK_MASTER_KEY_ID=k1

# 2) 启动（首次启动自动建表并执行迁移 V001..V012）
java -jar dataark-server.jar --server.port=8080

# 3) 健康检查（公开接口，不需要 token）
curl -s localhost:8080/api/v1/health | jq '.data | {status,version,uptimeSeconds}'

# 3.1) 登录拿 token（B12：此后所有接口都要带）
TOKEN=$(curl -s -X POST localhost:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<管理员密码>"}' | jq -r '.data.token')
curl -s -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/auth/me | jq '.data | {username,role}'

# 3.2) 首次登录后**立即改密并删除初始密码文件**
curl -s -X POST localhost:8080/api/v1/auth/password \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"oldPassword":"<初始密码>","newPassword":"<新密码>"}'
rm -f data/initial-admin-password.txt

# 4) 冒烟：建一个数据源并做连接测试
curl -s -X POST localhost:8080/api/v1/datasources -H 'Content-Type: application/json' -d '{...}' | jq '.data.id'
curl -s -X POST localhost:8080/api/v1/datasources/<id>/test | jq '.data.success'
```

启动自检要点：
- 日志出现 `Started DataArkServerApplication` 且无 `ERROR`；
- `sync_schema_history` 的 `MAX(version)` 等于构建里最新的迁移版本；
- 「运维中心 → 运行环境」显示引擎/集群/存储与后端健康状态（首页是运行总览）。

### 10.3 升级步骤

1. **先备份**（10.4 的第 1 步）；
2. 停止服务（`kill` 后等 `shutdown: graceful` 完成，别用 `kill -9`）；
3. 替换 jar / 镜像；
4. 启动；迁移会**自动按版本顺序执行**（只前滚，不回滚）；
5. 健康检查 + 冒烟；
6. 若迁移失败：不要反复重启，直接按 10.5 回滚。

> 迁移是有校验和的历史表（`sync_schema_history`）。**不要手改已应用的迁移文件**——
> 校验和不匹配会导致启动失败，这是有意的保护。

### 10.4 备份与恢复

```bash
# 备份（在线，无需停机；含 WAL 中已提交数据）
DATAARK_MASTER_KEY_ID=k1 bash deploy/scripts/backup.sh \
  --db /opt/dataark/data/dataark.db --out /opt/dataark/backups

# 恢复（**必须先停服务**；脚本会检测库是否仍被占用）
bash deploy/scripts/restore.sh /opt/dataark/backups/dataark-20261124-120000.db \
  --db /opt/dataark/data/dataark.db
```

**恢复的关键前提**：备份里**不含主密钥**。恢复时必须使用同一把 `DATAARK_MASTER_KEY`，
否则服务能起来、数据也在，但所有数据源的连接测试都会失败，错误为：

```
SECRET_DECRYPT_FAILED: 密文使用的密钥版本(k1)与当前主密钥(k2)不一致，请重新录入密码
```

这条演练在 `tests/backup-restore/run.sh` 里是固定断言（含「错误主密钥必须失败」的负向验证）。

备份频率建议：每日一次 + 每次升级/批量操作前一次；保留至少 7 天。

### 10.5 回滚

| 场景 | 做法 |
|---|---|
| 新版本启动失败 | 停服务 → 恢复上一版备份（10.4）→ 启动旧 jar |
| 新版本运行异常 | 停服务 → 换回旧 jar → 启动（若新版本已执行迁移，**必须**恢复备份，因为迁移不回滚） |
| 误操作导致数据错误 | 停服务 → 恢复备份 → 启动 → 用核对确认数据（ADR-0015） |

**重要**：数据库迁移只前滚。跨大版本回滚必须连元数据库一起恢复，只换 jar 会因 schema 不匹配失败。

### 10.6 上线后 24 小时观察项

| 观察项 | 正常表现 | 异常处理 |
|---|---|---|
| 健康检查 | 持续 UP | 见 §7 排错 |
| CDC 作业状态 | RUNNING，无反复重启 | 看 `/runs` 与 savepoint（B03/B14） |
| 补数作业 | SUCCEEDED；失败分片可单独重试 | 按 §6.15 排障 |
| 核对结果 | 无差异；有差异按 §6.14 联动补数 | 注意 `truncated` 不能当通过 |
| 日志体积 | 稳定 | 检查是否有人开了 DEBUG |
| 元数据库大小 | 增长平缓 | 若暴涨看 `sync_task_run` 保留策略 |

### 10.6.1 鉴权上线要点（B12）

- 所有接口（除 `/health` 与 `/auth/login`）都要 `Authorization: Bearer <token>`；
- 会话**存在服务端内存**：重启后所有人需重新登录；**多实例部署前必须解决共享会话（B37）**；
- token 有效期 12 小时，无滑动续期（B38）；
- 角色三种：ADMIN / OPERATOR / VIEWER；VIEWER 不能写，但可以登出与改自己密码；
- 自动化脚本/监控探活请用 `/health`（公开），不要塞固定 token 进脚本。

### 10.6.2 操作者归属（B41）

审计与任务版本记录**真实操作者**，排查事故时按 `actor` 直查即可（当前无查询界面，见 B11）：

```sql
-- 谁删了任务（任务行已没了，删除记录里保留了任务名）
SELECT created_at, actor, detail FROM sync_audit_log
 WHERE action = 'TASK_DELETE' ORDER BY id DESC;

-- 某个补数作业的完整链路：谁发起 → 何时完成
SELECT created_at, actor, action, detail FROM sync_audit_log
 WHERE object_id = '<补数作业 id>' ORDER BY id;
```

- `actor = system` 表示**平台后台动作**（调度/异步线程），不是「没人负责」：
  对应的 `*_CREATE` 记录里有发起人，两者 `object_id` 相同；
- `actor = anonymous` 只应出现在 `auth-disabled=true` 的环境，**生产上看到就是配置错了**；
- 顺带核查用这两条：`SELECT COUNT(*) FROM sync_audit_log WHERE actor='system';`
  （应只有后台动作）、`SELECT COUNT(*) FROM sync_user WHERE lower(username) IN ('system','anonymous');`（必须为 0）。

### 10.7 已知限制（上线前必须让业务方知道）

| 限制 | 影响 | 编号 |
|---|---|---|
| 保存点已按 path 登记并可删除（B03），但**不自动清理**；HDFS/S3 端到端恢复**未验证** | 磁盘可能被历史保存点占满，需按清单人工处理；跨文件系统恢复需按 §10.9 现场验证 | B03 / B14 |
| 单 slot 集群不宜跑多任务 | 会失败或排队 | B01（已有准入+排队） |
| 未配 sequence 列时补数与实时互斥 | 补数会被拒绝（有提示） | B07 |
| 核对只比**映射列**的 schema，不比索引/键模型/分区 | `UNIQUE` vs `DUP` 语义仍需人工确认（ADR-0013） | B22（已收窄） |
| 多表 Kettle 转换需人工拆分 | 迁移不自动拆 | B25 |
| 性能基线仅 20 万行 | 500 万行未验证 | B34 |
| 会话在进程内存 | **只支持单实例部署**（见 10.0）；重启需重新登录 | B37 |
| 无 token 续期 | 12 小时后需重新登录 | B38 |
| 越权留痕为**采样聚合**（60 秒窗口 1 行 + 计数），且不自动封禁 | 行数少于实际尝试次数是正常的；封号需人工决定 | B42（已实现） |
| 审计不自动清理 | 需按保留期手工执行 `audit-retention.sh` | B11（已提供脚本） |

### 10.9 HDFS/S3 保存点：配置与验证（B14）

**这是一份尚未在真实 HDFS/S3 上跑过的验证清单**（开发环境无相应存储）。平台侧逻辑
（scheme 校验、路径捕获、落库、预检提示）已有测试覆盖，但**端到端写/读保存点必须按下面步骤实测**。

#### 1) Flink 侧准备

```bash
# HDFS
cp $FLINK_HOME/opt/flink-fs-hadoop-*.jar $FLINK_HOME/plugins/   # 或解压到 plugins/fs-hadoop/
# S3（二选一）
mkdir -p $FLINK_HOME/plugins/s3-fs-hadoop && cp flink-s3-fs-hadoop-*.jar $FLINK_HOME/plugins/s3-fs-hadoop/
# 在 flink-conf.yaml 里配 S3 凭据（平台不接触这些凭据）
#   s3.endpoint: http://minio:9000
#   s3.access-key: ...
#   s3.secret-key: ...
#   s3.path.style.access: true   # MinIO 必须
```

重启集群后，平台的预检会看到插件目录（只检查本机 `$FLINK_HOME/plugins`）。

#### 2) 平台侧配置

```yaml
dataark:
  engine:
    flink-home: /opt/flink                  # 用于插件预检
    savepoint-directory: hdfs://nn:8020/flink/savepoints   # 必须是带 scheme 的绝对路径
    savepoint-wait-seconds: 15              # 大状态可调到 60
```

#### 3) 验证步骤（按顺序，每步都要看结果）

| 步骤 | 操作 | 期望 |
|---|---|---|
| 1 | 启动一个任务 | run 状态 RUNNING |
| 2 | `POST /api/v1/runs/{id}/stop` | 返回 `STOPPING`，且 `savepointPath` 是 `hdfs://.../savepoint-*` 或 `s3://...` |
| 3 | 到存储上确认目录存在 | `hdfs dfs -ls <savepointPath>` 能看到 `_metadata`；S3 用 `aws s3 ls` |
| 4 | `POST /api/v1/tasks/{id}/resume`，`savepointPath` 用第 2 步的路径 | 201，run 消息里**没有**「预检」提示（分布式路径会有一句"由 Flink 校验"，属正常） |
| 5 | 观察作业是否真的从断点继续 | Flink UI 的 checkpoint/savepoint 恢复记录；业务侧确认没有重放或漏数 |
| 6 | 故意写错 scheme（如 `s3//bucket/x`） | 400，消息指出必须是 `s3://<authority>/<path>` |
| 7 | 故意删掉插件目录后重启一个任务 | run 消息里出现「Flink 缺少 … 插件」提示（**不会阻断**，这是有意的） |

> 第 2 步如果 `savepointPath` 为空且消息是「仍在生成」：说明保存点还没写完。
> 把它当成正常态——**B02 的运行巡检会每 30 秒凭 `savepoint_trigger_id` 把路径补回来**
> （成功记 `TASK_SAVEPOINT_READY`，失败记 `TASK_SAVEPOINT_FAILED`）；也可以手动
> `POST /api/v1/runs/{id}/refresh` 立刻再查一次。大状态（GB 级）常见。

#### 4) 已知限制

- 超时后**不需要人工干预**：B02 的巡检会在下个周期（默认 30 秒）补回路径；
- 平台只记录路径，**不读取保存点内容**（没有 FS 客户端），所以"路径存在但文件损坏"
  只能由 Flink 在恢复时报错；
- 保存点的清理不自动做：按 §10.10 的清单人工删除（删了就是删掉一个回滚点）。

### 10.8 审计查询与保留期（B11）/ 越权留痕（B42）

**查什么、在哪查**：页面「审计日志」（仅 ADMIN 可见，「运维中心 → 审计日志」，`/ops/audit`；旧地址 `/audit` 会重定向），或直接调
`GET /api/v1/audit-logs`（见 `docs/API.md` §13）。

常用排查路径：

```bash
# 某个对象上发生过的所有动作（谁建的、谁改的、谁删的）
curl -s -H "Authorization: Bearer $TOKEN" \
  "localhost:8080/api/v1/audit-logs?objectId=<对象 id>&size=100" | jq '.data.items[] | {createdAt,actor,action,result}'

# 某个用户最近做了哪些写操作
curl -s -H "Authorization: Bearer $TOKEN" \
  "localhost:8080/api/v1/audit-logs?actor=zhangsan&size=100" | jq '.data.total'

# 只在某段时间内发生了什么（闭区间，UTC）
curl -s -H "Authorization: Bearer $TOKEN" \
  "localhost:8080/api/v1/audit-logs?from=2026-11-24T00:00:00Z&to=2026-11-25T00:00:00Z"
```

**保留期策略**：

- 默认建议保留 **180 天**；具体天数由合规/业务方确认后写进上线记录；
- 平台**不自动清理**，也**不提供**任何删除审计的接口 —— 清理只能由运维用带外脚本执行：

```bash
# 1) 先看会删多少（默认 dry-run，不删除）
bash deploy/scripts/audit-retention.sh --days 180

# 2) 确认后先备份元数据库
bash deploy/scripts/backup.sh

# 3) 真正执行（脚本拒绝 --days 小于 30，避免手误把审计史一次抹光）
bash deploy/scripts/audit-retention.sh --days 180 --apply
# 把输出记入运维变更记录（清理动作本身无法留在这张表里）
```

- 需要定期清理时用 cron / 系统定时器调用上面的 `--apply`，并把输出重定向到日志留存；
**越权排查（B42）**：

```bash
# 谁在尝试越权（按时间倒序）
curl -s -H "Authorization: Bearer $TOKEN" \
  "localhost:8080/api/v1/audit-logs?action=ACCESS_DENIED&size=50" \
  | jq '.data.items[] | {createdAt,actor,objectId,detail}'
```

- `detail` 里的 `count=N` 是**该窗口内的尝试次数**（60 秒窗口），不是历史总数；
- 同一人同一接口在窗口内只落一行，所以「行数远少于日志里的 403 次数」是正常且预期的；
- 若看到 `count` 很大（几十上百），说明是脚本/暴力尝试，优先查该账号是否泄露；
- 注意 `objectId` 只记录方法与路径，**不含 query string**；
- 平台**不会自动封禁**：只留证，是否锁号由人决定（误封代价高于漏记）。

调参（`application.yml`）：`dataark.audit.denied-window-seconds`（默认 60）、
`dataark.audit.denied-max-keys`（默认 1000，超限丢弃并告警）、
`dataark.audit.denied-enabled`（默认 true）。

- 查询性能依赖 `V012` 建的三个索引（`created_at` / `actor` / `action`）。
  若审计表增长到百万级且翻页明显变慢，再考虑归档冷表，而不是调大 `size`。



### 10.10 运行治理：状态巡检 / 保存点 / 排队 / 编排（B02/B03/B16/B18）

这一节是上线后日常运维的"手边命令 + 该看什么"，设计理由见 ADR-0027/0028/0031/0032。

#### 1) 状态巡检（B02）

平台每 30 秒巡检**活跃** run（`SUBMITTING`/`RUNNING`/`STOPPING`），终态不查。
Flink 侧失败或被外部取消会自动收敛，失败只在**状态变化**时写一条 `TASK_RUN_FAILED`
（不是每轮都写）。

| 配置 | 默认 | 说明 |
|---|---|---|
| `dataark.engine.status-poll-enabled` | `true` | 关闭后只能手动 `POST /runs/{id}/refresh` |
| `dataark.engine.status-interval-seconds` | `30` | 状态最长滞后一个周期 |

排障：run 一直停在 RUNNING 时，先看后端日志是否有 `巡检` 相关 `ERROR`（单条查询失败只记日志、
不中断整轮）；确认 `dataark.engine.status-poll-enabled` 没被配置成 false。

#### 2) 保存点清单与删除（B03）

```bash
# 某任务的保存点（含 inUse）
curl -s -H "Authorization: Bearer $T" $API/tasks/$TASK/savepoints | jq '.data'
# 所有 ACTIVE 保存点（清理评估用）
curl -s -H "Authorization: Bearer $T" $API/savepoints | jq '.data[]|{id,path,inUse}'
# 删除（由 Flink /savepoint-disposal 执行）
curl -s -X DELETE -H "Authorization: Bearer $T" $API/savepoints/$ID | jq '.data|{status,message}'
```

- `inUse=true` **不能删**（被活跃运行引用，删了下次升级无法回滚）；
- `file://` 删除后平台会**复查目录**：目录仍在返回 409 且不标 `DELETED`——
  这种时候不要绕过平台手工删，先查为什么目录还在（可能 Flink 写到了子目录）；
- 分布式路径平台只接受 Flink 的结果并如实写「无法复查」；
- **没有自动清理**：磁盘告警时按上面清单人工判断，删掉哪个等于放弃哪个回滚点。

#### 3) 容量与排队（B01/B16）

```bash
curl -s -H "Authorization: Bearer $T" $API/engine/capacity | jq '.data'
# 手动推进队列（正常情况下由 20 秒轮询推进，不必手工调用）
curl -s -X POST -H "Authorization: Bearer $T" $API/engine/queue/drain | jq '.data'
```

| 配置 | 默认 | 说明 |
|---|---|---|
| `dataark.engine.min-free-memory-mb` | `512` | 准入内存下限，0 表示不限制 |
| `dataark.engine.queue-timeout-seconds` | `3600` | 排队超时，超时标 `FAILED` + `TASK_QUEUE_TIMEOUT` 审计，0 表示不超时 |

看容量时**不要只看 slot**：`memoryKnown=false` 表示内存维度未评估（`/taskmanagers` 取不到），
此时平台只按 slot 放行，界面上显示「未评估」而不是 0。排队中的 run 带 `queueSeq`（越小越先）。

#### 4) 「暂停实时 → 补数 → 恢复」编排（B18）

```bash
# 1) 创建（PENDING，不发任何请求）
curl -s -X POST -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  $API/tasks/$TASK/orchestrations \
  -d '{"tableName":"orders","mode":"KEY","rangeColumn":"id","rangeStart":"1","rangeEnd":"1000001"}'
# 2) 确认（这一步才会停实时）
curl -s -X POST -H "Authorization: Bearer $T" $API/orchestrations/$ORC/confirm | jq '.data.status'
# 3) 进度
curl -s -H "Authorization: Bearer $T" $API/orchestrations/$ORC | jq '.data|{status,message,active}'
```

- 只有 `FAILED_RESUME` 需要**立刻**人工介入：消息里会写「实时同步当前未运行」，
  处理后在界面点「重试恢复」或 `POST /orchestrations/{id}/retry-resume`；
- `FAILED_BACKFILL` 表示补数没成功但**实时已经恢复**（同步没断），按需重跑补数即可；
- 编排由 10 秒巡检推进（`dataark.orchestration.enabled` / `interval-seconds`），进程重启后可继续；
- 取消也会补偿恢复实时；**同一任务同时只允许一条活跃编排**（409）。

#### 5) 配置升级「先起后停」切换（B04）

改完任务配置（产生新版本）后，不要「先停再起」——用切换让新版本先接上，旧作业继续跑：

```bash
# 1) 创建（PENDING，不启动作业）
curl -s -X POST -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  $API/tasks/$TASK/switchovers -d '{"settleSeconds":120}'
# 2) 确认（这一步才启动新版本；旧作业不动）
curl -s -X POST -H "Authorization: Bearer $T" $API/switchovers/$SW/confirm | jq '.data|{status,newRunId}'
# 3) 观察：RUNNING_BOTH → DRAINING_OLD → SUCCEEDED
curl -s -H "Authorization: Bearer $T" $API/switchovers/$SW | jq '.data|{status,message}'
```

**上线前必须知道的四条**：

1. 任务**必须配置 `sequenceColumn`**，否则切换直接 409（没有版本保护的双跑会让旧值覆盖新值）；
2. 双跑期间集群资源与该表写入量**翻倍**，容量紧张时新作业会排队，切换会更慢（但旧作业一直在同步）；
3. 失败只会往安全侧倒：`ABORTED` = 新作业没起来、**旧作业还在跑**；
   只有 `FAILED` 需要立刻处理——那意味着旧作业停不下来、两个作业可能同时写；
4. `DRAINING_OLD` 之后**不要试图取消**（接口会拒绝）：那时旧作业已经在停，
   取消会把两个都停掉，等于主动断流。要回退等切换完成后再切一次。

| 配置 | 默认 | 说明 |
|---|---|---|
| `dataark.switchover.default-settle-seconds` | `120` | 新作业稳定多久才停旧作业（下界，不是精确追平证明） |
| `dataark.switchover.old-stop-timeout-seconds` | `180` | 开始停旧作业后多久没停净就判 `FAILED` |
| `dataark.switchover.interval-seconds` | `10` | 巡检推进间隔 |
| `dataark.switchover.enabled` | `true` | 关闭后切换停在原地（仅排障用） |

> 未验证：真实集群上的「双跑期间持续写入、切换后逐键无缺失无回退」尚未执行（本机无集群），
> 不要据此对业务方承诺"零风险升级"。

#### 6) 多余键修复（B29）——**删生产数据，按清单执行**

核对发现「多余 3」这类差异时，多余键意味着源端删过、Doris 还留着。清理必须走修复流程，
**不要手工连库 DELETE**（没有快照、没有复核、没有审计）。

```bash
# 1) 建计划：只复核 + 留快照，不删任何数据
curl -s -X POST -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  $API/tasks/$TASK/repairs -d '{
    "reconcileJobId":"rec_xxx",
    "reason":"<为什么删：进审计，写清楚>",
    "acknowledgeDestructive":true}' | jq '.data|{id,status,plannedKeys,snapshotSample}'
# 2) 逐条确认要删的键与行（快照样本），再执行
curl -s -X POST -H "Authorization: Bearer $T" $API/repairs/$REP/confirm \
  | jq '.data|{status,deletedRows,skippedKeys,message}'
```

**执行前必读**：

1. **只有整数主键能用**：字符串/UUID/组合字符串键会被拒（B28 未关闭，不做拼接转义）；
2. **单次最多 1000 键**：更多就先按时间/主键区间缩小核对范围，分多次修；
3. **中间会再复核一次**：源端已经补回来的键**不会被删**（计入 `skippedKeys`）；
   `deletedRows=0` 且 `SUCCEEDED` 是正常结果，表示"没有需要删的了"；
4. **不可自动回滚**：删除前快照在 `sync_repair_job.snapshot_json`，需要回补就按快照人工处理；
5. **失败不要重试**：`FAILED` 会记录已删行数；重试前请重新核对并重新建计划（不要复用旧计划）。

排障用查询：

```sql
-- 谁的修复、删了多少、依据哪次核对
SELECT id, task_id, status, planned_keys, deleted_rows, skipped_keys, reason, message
  FROM sync_repair_job ORDER BY created_at DESC LIMIT 20;
-- 审计流水
SELECT created_at, actor, action, detail FROM sync_audit_log
 WHERE action LIKE 'REPAIR_%' ORDER BY created_at DESC LIMIT 50;
```

| 配置 | 默认 | 说明 |
|---|---|---|
| `dataark.repair.max-keys` | `1000` | 单次最多处理多少个键（超出拒绝，不是自动分批） |
| `dataark.repair.chunk-size` | `500` | 每批 DELETE 的键数 |

> **已验证（2026-12-08，真实 Doris 3.1.4 单 BE）**：平台生成的两种 DELETE 形态
> （单键 `IN (...)`、组合键 `(a = x AND b = y) OR (...)`）语法可用、影响行数与实际删除数一致；
> 500 / 1000 键的批量语句无长度问题；键不存在时返回 0 行且不报错。
>
> **仍然未验证**：删除与实时写入并发时的相互影响、带 `sequenceColumn` 表的删除行为、
> 全平台两步确认流程在真实 Doris 上的端到端（API 层有 16 例，走的是 MockMvc + 假扫描器）。
>
> **一个统计口径的坑（B68，2026-12-08 已修复）**：目标表是 `UNIQUE KEY` 但
> `enable_unique_key_merge_on_write=false`，或开了 `enable_mow_light_delete=true` 时，
> Doris 的 `DELETE` 会真的删掉行，却返回 `0 rows affected`。
> 平台现在会在修复开始时读一次目标表 DDL：这类表改用「删除前 `SELECT COUNT(*)` 匹配行数」统计，
> **记录与审计里的删除行数依然是真实值**；日志会写明 `匹配 N 行 / Doris 自报 0 行`。
> 建表体检会给出 WARN `SINK_DELETE_COUNT_UNRELIABLE`（不阻断同步，但建议改建为
> merge-on-write 且关闭 light delete 的表，让口径回到原生影响行数）。
> 排障时确认目标表口径：`SHOW CREATE TABLE db.tbl` 里看这两个属性。

### 10.11 容器日志上限与构建标识核对（2026-12-08）

**为什么单列一节**：这两条都属于「平时完全没感觉、出事时才发现」的基础设施缺口——
一个会悄悄把磁盘写满，另一个会让你在排障时对着一个自称 `0.2.0` 的 0.2.9 实例。

#### 10.11.1 容器日志必须有上限

Docker 默认的 `json-file` 日志驱动**不轮转**：`docker run` 起一个长期运行的容器，
`/var/lib/docker/containers/<id>/*-json.log` 会一直长。平台每 30 秒一轮巡检、每个请求一行日志，
现场跑几个月后根分区被写满，表现为「数据库写入失败 / 进程被杀 / 平台整体停摆」，
而且**没有任何前置告警**。

三份 compose（`deploy/compose/compose.images.yml`、`compose.dev.yml`、`compose.loop.yml`）
已统一加上限：`max-size=50m`、`max-file=5`（单容器最多 250MB）。

```bash
# 确认生效（应能看到 driver: json-file + max-size: 50m / max-file: "5"）
docker compose -f compose.yml config | grep -A4 logging
# 看实际占用
docker ps -q | xargs -r docker inspect --format '{{.Name}} {{.LogPath}}' | while read n p; do
  [ -n "$p" ] && [ -f "$p" ] && echo "$(du -h "$p" | cut -f1)  $n"
done
```

要集中采集时改成 `syslog` / `journald` / `fluentd` 驱动，但**任何驱动都要有上限**；
宿主机层面的 docker 日志清理（`deploy/scripts/audit-retention.sh` 只管审计表，不管容器日志）不要混为一谈。

##### 到达上限时会发生什么

`json-file` 驱动按 `max-size` 轮转，**不是**"到 50MB 就停止写"：

1. 正在写的 `…-json.log` 写满 50MB → 改名成 `…-json.log.1`，同时新建一个空的 `…-json.log` 继续写；
2. `max-file: 5` 限制的是**总文件数（含正在写的那个）**，即 1 个当前 + 4 个历史；
3. 再轮转一次时，**最旧的那个（数字最大的 `.4`）被直接删除**。

所以单容器日志总量封顶 **50MB × 5 = 250MB**（本仓 `compose.images.yml` 里 4 个服务、
`compose.dev.yml` 2 个、`compose.loop.yml` 7 个都是这套值）。超出部分**永久丢失**，
不会自动转存——这正是"加限制"的代价，用磁盘确定上界换日志无限增长。

##### 轮转后日志怎么看

`docker logs` 的**可见范围与 `--tail` 取值有关**：moby 源码里只有 tail 路径会打开轮转文件
（`loggerutils/logfile.go` 的 `tailFiles`/`openRotatedFiles`），其余情况只读当前文件。
**这一条本机未实测**（写这段时 Docker Desktop 未运行），所以排障时以"直接读文件"为准，
不要假设 `docker logs` 一定能覆盖轮转前的日志。

```bash
# 1) 当前视野：只在这个范围里能按时间过滤
docker logs --since 2h dataark-server | tail -100
docker logs --since "2026-12-09T08:00:00" --until "2026-12-09T09:00:00" dataark-server

# 2) 确定能拿到历史的做法：直接读宿主机上的文件（需要 root；Docker Desktop 在它的 VM 里）
docker inspect --format '{{.LogPath}}' dataark-server
#   → /var/lib/docker/containers/<id>/<id>-json.log          ← 当前在写
#     同目录下还有 …-json.log.1、…-json.log.2 … 这些轮转文件（编号随轮转递增，最旧的先被删）
#     不确定哪份更旧时，读文件里第一行/最后一行的 "time" 字段判断（见下面纪律 2）

# 3) 这些文件是「每行一个 JSON」，不是纯文本；要可读文本得解出 log 字段
sudo cat /var/lib/docker/containers/<id>/<id>-json.log.1 | jq -r '.log' | grep '构建标识'
# 没有 jq 时用 python 兜底
sudo python3 -c "import json,sys;[print(json.loads(l)['log'],end='') for l in sys.stdin]" \
  < /var/lib/docker/containers/<id>/<id>-json.log.1
```

> 官方文档提醒：`json-file` 的这些文件是**给 daemon 独占访问**的，用外部工具读属于"能用但不推荐"，
> 只读、别改写；要长期可靠地检索历史，应该改成集中采集（见上一段）。

**两条操作纪律**：

1. **出问题先导出**：`docker logs --since ... > 现场-$(date +%H%M).log`。
   轮转随时可能发生，最旧的一份会被静默删掉，别等排完障再回头找。
2. **跨轮转时间点排查别只靠 `--since/--tail`**：先按上面第 2 步确认 `.N` 文件的时间范围
   （文件里的 `time` 字段），再决定读哪个，否则容易误判成"那段时间没有日志"。

> 与本平台的关系：容器日志只是**运维日志**。业务侧的"谁在什么时候做了什么"在
> `sync_audit_log` 表里（`运维中心 → 审计日志`，按 `audit-retention.sh` 的保留策略管理），
> 不受容器日志轮转影响。排数据问题看审计，排进程问题才看容器日志。

#### 10.11.2 版本/提交必须能从运行实例读出来

`GET /api/v1/health` 自 0.3.0 起返回三个构建标识：

| 字段 | 含义 | 取值 |
|---|---|---|
| `version` | 交付包标签（`build-bundle.sh` 的 `--tag`） | 如 `0.3.0`；未注入的本地构建回落 Maven 版本 |
| `commit` | git 提交短 SHA | 如 `3594e67`；工作区不干净时带 `+dirty`；未注入为 `unknown` |
| `buildTime` | 构建时间 | UTC ISO-8601；未注入为 `unknown` |

```bash
curl -s http://127.0.0.1:8080/api/v1/health \
  | grep -o '"version":"[^"]*"\|"commit":"[^"]*"\|"buildTime":"[^"]*"'
# 容器内一行日志里也有（启动时打印一次，不必调接口）
docker logs dataark-server 2>&1 | grep '构建标识'
# 镜像 label 同源
docker inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' dataark/dataark-server:0.3.0
```

判读规则：

- `commit=unknown` → 这个包不是由 `build-bundle.sh` 打的，**不能当作可复现的发版产物**；
- `commit` 带 `+dirty` → 构建时工作区有未提交改动，现场复现问题前先确认那部分改动是否已合并；
- `version` 与 `MANIFEST.txt` 的 `版本` 不一致 → 镜像/安装脚本版本串了，按 10.3 重新升级。

### 10.12 JobManager 重建后的作业恢复（B69 / ADR-0057）

**症状**：JM 容器被重建、OOM 或节点重启后，Flink UI 里作业全没了；平台的任务列表显示
`FAILED`，运行记录的消息是「作业在 Flink 中已不存在（JobManager 可能被重建，需重新提交）」。
数据不会自己续上——**表从那一刻起停止更新**。

本项目**没有启用 Flink HA**，所以这属于"必须人工触发一次恢复"的场景。

**操作（`运维中心 → 作业恢复`）**：

1. 确认集群已恢复：`docker ps` 里 JM/TM 都在，Flink UI 能打开（JM 没起来就先别点恢复，
   否则会得到一串提交失败）；
2. 打开「作业恢复」页，核对**候选清单**：任务、丢失时间、恢复源（checkpoint / 保存点 / 无）；
   版本列出现 `v1 → v2` 说明任务在丢失后被改过，恢复会按新版本提交，先确认映射没变；
3. 点「创建恢复计划（不提交作业）」——**这一步不会启动任何作业**；
4. 检查计划明细，确认没问题再点「启动恢复」；
5. 看进度：`已提交` 表示提交成功，`排队中` 表示容量不足等调度，`跳过` 看说明，
   `需人工决定` 表示该任务没有恢复源（见下）；
6. 恢复完成后跑一次数据核对（`POST /tasks/{id}/reconciliations`），用核对结果确认已追平——
   **不要用"作业 RUNNING"当同步完成的证据**。

**「需人工决定」怎么处理**：这类任务既没有 checkpoint 也没有同版本保存点，唯一的路是**全量重扫**
（重读整张表，期间该表数据滞后）。在明细行点「确认全量重扫」并**填写原因**（会写进审计）。
大表要先评估窗口：5M 行约 1 分钟量级，上亿行的耗时**未实测**，务必放在低峰。

**注意事项**：

- 同一时刻只允许一个恢复会话；有遗留会话时先「取消」再重建（平台重启会把遗留会话标成"已中断"，可直接继续）；
- 恢复期间该任务**不能建补数**（会与全量重扫抢同一张表，接口返回 409）；
- 恢复只负责"把作业拉起来"，**不保证数据已经一致**——一致与否用核对回答。

**从 checkpoint 恢复的前提（2026-12-08 实测，ADR-0057 B1）**：

- `file://` 的 checkpoint 由**提交端**读取（CLI 要读 `_metadata`），所以**平台容器必须挂
  `dataark-checkpoints` 卷**。0.3.0 起的 compose 已挂（只读）；若你手工部署/自行改了 compose 却没挂，
  恢复会失败并报 `FileNotFoundException: Cannot find checkpoint or savepoint file/directory`——
  这时不是"checkpoint 坏了"，是平台看不到它。
- 集群需开 `execution.checkpointing.externalized-checkpoint-retention: RETAIN_ON_CANCELLATION`，
  否则作业被**优雅取消**时 checkpoint 文件会被删掉，平台记录的路径变成死路径。
- 集群需配 `state.checkpoints.num-retained: 3`（默认 1）。平台每 30 秒轮询一次 `external_path`，
  与 checkpoint 间隔相同；只留 1 个时，记录的路径可能已被新 checkpoint 顶掉。
  **这个参数必须写进集群配置**（本仓 compose 的 `FLINK_PROPERTIES` 已写），
  实测用 `flink run -Dstate.checkpoints.num-retained=3` 传下去**不生效**。
- 外部 Flink 集群（不走本仓 compose）由现场的 `DATAARK_ENGINE_CLIENT_OPTIONS` 带 retention；
  `num-retained` 需要现场在 flink-conf.yaml 里加。

**恢复失败的常见原因对照**：

| 报错 | 原因 | 处理 |
|---|---|---|
| `Cannot find checkpoint or savepoint file/directory` | 平台容器没挂 checkpoints 卷；或该 checkpoint 已被新 checkpoint 顶掉（`num-retained` 太小）；或作业被取消且未开 retention | 补挂卷 / 调大 `num-retained` / 开 retention；实在没有可用状态就走「确认全量重扫」 |
| 提交时报连接被拒 / `0.0.0.0:8081` | 客户端从集群配置取到了 `rest.address: 0.0.0.0` | 确认 `.env` 的 `DATAARK_ENGINE_CLIENT_OPTIONS` 里有 `-Drest.address=flink-jobmanager` |

**平台会自动兜住"状态文件没了"这种情况**（B2）：提交前先预检 `file://` 路径，失效则自动改用
同版本保存点；保存点也没有就记成**需人工决定**（不会静默改成全量重扫）。所以明细里出现
「恢复源已失效」的 `NEED_DECISION` 时，说明平台已经试过能试的，剩下的只有全量重扫或修好状态文件。

### 10.13 升级后某些菜单点不开（前端 chunk 404）

**症状**：升级到新版本后，点某个入口（如「运维中心」）页面不跳转，浏览器控制台报：

```
TypeError: Failed to fetch dynamically imported module:
  http://<host>/assets/OpsEnvironmentView-<旧hash>.js
```

**原因**：浏览器手里是**升级前**的 `index.html`。SPA 的路由是按需加载（懒加载），
`index.html` 里记着上一版构建的 chunk 文件名（带 hash）；新镜像里那些文件已经不存在了，
于是动态 import 失败。注意 `<旧hash>` 可以去旧镜像里核对：

```bash
docker run --rm --entrypoint sh dataark/dataark-web:<旧版本> \
  -c 'ls /usr/share/nginx/html/assets/ | grep -i opsenvironment'
```

**处理**：

1. **立刻**：让用户 `Ctrl+F5` 硬刷新（或清该站点缓存）。这是一次性的，刷新后即恢复。
2. **根因**：0.3.0 之前的 web 镜像没给 `index.html` 设缓存头，nginx 不返回 `Cache-Control`，
   浏览器按启发式规则即使用缓存、不回来问。0.3.0 起已修（`Cache-Control: no-store`），
   并让 `/assets/` 缺失时返回**真 404** 而不是回落成 `index.html`（回落会让报错看起来像代码 bug）。

**验证修复已生效**：

```bash
curl -sI http://<host>/index.html | grep -i cache-control     # 期望：no-store, must-revalidate
curl -sI http://<host>/assets/不存在的文件.js | head -1        # 期望：404 Not Found（不是 200）
```

**注意**：即使装上了带修复的镜像，**升级前就缓存过旧页面的浏览器仍要硬刷新一次**——
`no-store` 管的是"以后不再缓存"，已经存下的旧副本要浏览器主动丢弃。

## 11. 发布产物

| 产物 | 路径 | 说明 |
|---|---|---|
| 后端可执行 JAR | `backend/dataark-server/target/dataark-server.jar` | 由 `spring-boot-maven-plugin` repackage |
| 前端静态资源 | `frontend/dist/` | 由 `deploy/docker/web/Dockerfile` 拷入 Nginx |
| 容器镜像（未验证） | `dataark/dataark-server`、`dataark/dataark-web` | `deploy/compose/compose.dev.yml` 构建 |

## 6.17 统一登录（SSO）对接与排障（ADR-0058）

### 6.17.1 对接步骤（五步）

1. **身份源侧注册**：在 znws「设置 → 外部系统接入」新增一条，`auth_mode` 选 `ticket`，
   `home_url` 填本系统前端地址，**回调路径填 `/sso/landing`**（不是服务端接口，见 ADR-0058 决策一）；
2. **复制两项**：页面上「验票地址」与「共享密钥」当场复制（密钥保存后不再显示）；
3. **本系统配置**（二选一，**推荐走界面**）：

   **① 界面（推荐，保存即生效、不用重启）**：管理员登录本系统 →「运维中心 → 统一登录」→
   勾选「启用统一登录」、填入验票地址、粘贴共享密钥、按需勾选自动建号 → 保存。
   页面上会显示当前配置来源：`界面配置生效` / `环境变量生效`。

   **② 环境变量（首次批量部署或不便登界面时）**：

   ```bash
   DATAARK_SSO_ENABLED=true
   DATAARK_SSO_VERIFY_URL=http://<身份源地址>/api/sso/verify
   DATAARK_SSO_SHARED_SECRET=<第 2 步复制的密钥>
   # 可选：DATAARK_SSO_AUTO_PROVISION=true|false、DATAARK_SSO_DEFAULT_LANDING_PATH=/overview
   ```

   > **优先级只有一条规则**：界面保存过就以界面为准，**不再看环境变量**（判据是库里的
   > `sso_setting.ui_saved_at`，不是"值是否等于默认值"）。所以「界面把开关关掉」是有效的，
   > 环境变量里的 `true` 不会把它救回来。两边都配时，以界面显示的来源为准。

4. **验证连通性**：

   ```bash
   curl -sS -X POST "http://<身份源地址>/api/sso/verify" \
     -H "authorization: Bearer <密钥>" -H 'content-type: application/json' \
     -d '{"ticket":"probe"}'
   # 期望 401 {"detail":"invalid or expired ticket"} —— 说明地址与密钥的通道是通的，只是票据无效
   # 若返回 404：地址写错；若 400 ticket required：body 没带 ticket（正常）
   ```

5. **放行账号**：管理员登录本系统 →「运维中心 → 用户管理」→ 对需要免登的账号勾选
   **「允许统一登录」**。**新用户**若开了自动建号，首次进入会自动建成 `VIEWER`，无需预先建号。

### 6.17.2 上线前置检查

| 检查 | 说明 |
|---|---|
| 主密钥 | 已有（数据源密码加密用）。SSO 的 PSK 走环境变量，**不落库**，因此不依赖主密钥 |
| 网络 | 本系统后端必须能访问 `验票地址`（容器部署时注意：容器内访问宿主机需 `host.docker.internal` 之类） |
| 内网明文 | 内网多为 `http://`：PSK 明文过网即等于"可替任意用户开登录态"。要求：① 仅内网可达；② PSK 泄露后**立即**在身份源重生成并更新本系统；③ 跨网段时升级为 https |
| 角色预期 | 免登**不改变**本地角色。管理员的免登需要管理员先给自己勾放行，且要明白"身份源里同名账号若被人使用，就等于用这个身份进来了" |

### 6.17.2.1 实测确认的两条事实（2026-12-09，真实身份源）

| 事实 | 影响 |
|---|---|
| **claims 里不带 `landing_path`** | 落地页只能由 `DATAARK_SSO_DEFAULT_LANDING_PATH`（默认 `/overview`）决定。身份源条目界面上的「落地页」字段在 ticket 模式下**不会**传过来——不要指望改那边就能改本系统的落点 |
| **claims 里带 `role`（小写如 `admin`），且 `username` 可能与本地账号同名** | 本实现**不采信** `role`：角色一律取本地账号原值 + 白名单放行。同名不会被自动认领——这正是 6.17.3 里「该账号未开通统一登录」那条的由来，**属预期行为，不是故障** |

### 6.17.2.2 容器化部署时容易踩的两个环境问题（已实测）

1. **数据目录属主**：镜像以 `dataark` 用户（uid/gid `10001`）运行。宿主目录必须 `chown -R 10001:10001`，
   否则启动即失败并报 `Failed to initialize pool: opening db ... Permission denied`。
2. **宿主机不需要 JDK**：若该机已有 `dataark/dataark-server` 镜像（内含 Temurin 21 JRE），
   可以直接挂新 jar 覆盖，不必装 Java：

   ```bash
   docker run -d --name dataark-sso-test -p 18100:8080 \
     -v /opt/sso-live/dataark-server.jar:/app/dataark-server.jar:ro \
     -v /opt/sso-live/data:/var/lib/dataark \
     -e DATAARK_SSO_ENABLED=true \
     -e DATAARK_SSO_VERIFY_URL=http://<idp>:19119/api/sso/verify \
     -e DATAARK_SSO_SHARED_SECRET=<PSK> \
     dataark/dataark-server:<已存在的 tag>
   ```

   注意镜像内 `DATAARK_STORAGE_PATH=/var/lib/dataark/dataark.db`，改挂载点时别忘了一起改。

3. **compose 必须显式透传 SSO 变量**（2026-12-10 实测踩到）。`compose.images.yml` 里
   `dataark-server` 的 `environment:` 是**白名单式**的：`.env` 里写了 `DATAARK_SSO_*` 并不会自动进容器。
   必须在 compose 里加：

   ```yaml
   DATAARK_SSO_ENABLED: ${DATAARK_SSO_ENABLED:-false}
   DATAARK_SSO_VERIFY_URL: ${DATAARK_SSO_VERIFY_URL:-}
   DATAARK_SSO_SHARED_SECRET: ${DATAARK_SSO_SHARED_SECRET:-}
   DATAARK_SSO_AUTO_PROVISION: ${DATAARK_SSO_AUTO_PROVISION:-true}
   DATAARK_SSO_DEFAULT_LANDING_PATH: ${DATAARK_SSO_DEFAULT_LANDING_PATH:-/overview}
   ```

   症状：升级后日志里没有任何 `[sso]`，点入口提示「统一登录未启用」（503 `SSO_DISABLED`）。
   自查命令：`docker compose --env-file .env -f deploy/compose/compose.images.yml config | grep SSO`。

### 6.17.2.3 升级后仍然"跳到登录页"的两个典型原因（都实测过）

| 现象 | 原因 | 处理 |
|---|---|---|
| 跳转后停在登录页，URL 形如 `/login?redirect=/overview?ticket=...` | **回调路径填错**。`ticket` 落在一个受保护路由上，前端守卫把它当未登录处理，于是带 `redirect` 跳登录页，票据就这么丢了 | 把条目的回调路径改成 **`/sso/landing`**（必须与前端路由一致），`home_url` 指向本系统前端地址 |
| 落地页显示「该账号未开通统一登录」 | 本地已有同名账号但**未放行**（`sso_login_allowed=0`，升级时的默认值） | 管理员在「运维中心 → 用户管理」勾选「允许统一登录」；普通用户（本地无账号）会自动建成只读，不需要放行 |

### 6.17.3 排障表

| 现象 | 最可能原因 | 处理 |
|---|---|---|
| 落地页显示「统一登录未启用」 | `DATAARK_SSO_ENABLED` 未开，或缺 URL/密钥 | 补齐三项后重启 |
| 「票据无效或已过期」 | 票据已被用过一次、或超过有效期、或回调路径配错 | 从身份源重新点入口；核对回调路径是 `/sso/landing` |
| 「统一登录服务暂时不可用」 | 后端访问不到验票地址（网络/端口/容器 DNS）、或上游超时 5 秒 | 用 6.17.1 第 4 步的 curl **在服务器上**验证连通性 |
| 「该账号未开通统一登录」 | 白名单未放行（**这是设计行为**，防同名冒名） | 管理员在用户管理里勾选 |
| 「本系统还没有你的账号」 | 自动建号被关（`AUTO_PROVISION=false`） | 管理员先建号并放行，或打开自动建号 |
| 「请求过于频繁」 | 触发全局令牌桶 | 等一分钟；确属业务高峰可调大 `DATAARK_SSO_RATE_LIMIT_*` |
| 每次都跳回登录页 | 前端落地页未部署/路由未回落（Nginx 需 `try_files ... /index.html`） | 核对静态托管配置 |

### 6.17.4 日志与审计

- 日志：`[sso]` 前缀，只打票据**前 8 位**与状态码，**不打** PSK、完整票据；
- 审计：`SSO_LOGIN_SUCCESS`（含 role 与 path=existing/provisioned）、`SSO_LOGIN_FAILED`
  （`reason=NOT_ALLOWED|DISABLED|NOT_PROVISIONED|USERNAME_*`、`RATE_LIMITED`）。
  **匿名票据失败不写审计**（避免公开接口被刷灌满表），与 401 不落审计的既有约定一致。

## 6.18 Flink SQL 流式任务（路线 3 / R3-T01–R3-T06）

> 独立的新任务类型与执行通道：同一个 MySQL 数据源的**两张表 INNER JOIN → 人工预建的 Doris
> UNIQUE KEY 表**，不是批次 S 的扩展，也不复用 CDC pipeline/YAML 提交路径。范围见
> [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)、
> [ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)；接口见 [API.md §5.6](API.md)。
> **生产默认关闭**：`dataark.flink-sql.enabled=false`；生产/预发开启前必须完成验收与审批。
> 管理员可在**运维中心 → 功能开关**运行时开启/关闭（ADR-0066，立即生效、无需重启、写审计）。

### 6.18.1 开关、镜像与前置

| 项 | 要求 / 默认 |
|---|---|
| 功能开关 | 默认值来自 `DATAARK_FLINK_SQL_ENABLED=true`（`dataark.flink-sql.enabled`，默认 `false`；与 ETL 独立）。**推荐路径**：管理员在「运维中心 → 功能开关」开启/关闭（立即生效、无需重启、写审计 `FEATURE_SWITCH_UPDATE`，ADR-0066）；环境变量只作为默认值。关闭时前端 Flink SQL 页签隐藏、`/api/v1/flink-sql/**` 返回 `403 FLINK_SQL_DISABLED`；已运行作业不会被开关自动终止 |
| 执行集群 | **只允许每运行专属 Flink 集群**：`DATAARK_ENGINE_DEDICATED_ENABLED=true`（默认 `false`）。关闭或容量不足返回 409，不排队、不降级到共享集群 |
| 容量参数 | `DATAARK_ENGINE_DEDICATED_MAX_CLUSTERS`（默认 4）、`DATAARK_ENGINE_DEDICATED_MEMORY_BUDGET_MB`（默认 8192）、`DATAARK_ENGINE_DEDICATED_JM_MEMORY_MB` / `TM_MEMORY_MB`（默认各 1024）；按宿主机/容器可用内存调整 |
| 引擎镜像与类路径 | 镜像需包含 **Flink 1.20.1** 的 `sql-client.sh`、**Flink CDC 3.7.0-1.20**（`flink-cdc-pipeline-connector-mysql.jar`、`flink-cdc-pipeline-connector-doris.jar`、内嵌 Doris connector 25.1.0）及 `mysql-connector-j-8.4.0.jar`；L4 与提交读取 `DATAARK_ENGINE_FLINK_HOME` / `DATAARK_ENGINE_FLINK_CDC_HOME`。缺失时校验为 `L4_UNAVAILABLE`，不得保存/启动 |
| Compose 透传 | `deploy/compose/compose.images.yml` 与 `compose.dev.yml` 已提供开关与专属集群参数（默认均关闭，集群状态目录在 `/var/lib/dataark/clusters`）；`compose.loop.yml` 可用 `DATAARK_LOOP_FLINK_SQL_ENABLED=true` 与 `DATAARK_LOOP_DEDICATED_ENABLED=true`。**开启前先核对实际镜像包含上述引擎** |
| MySQL 源 | 同一 MySQL 数据源、两张表、每张表有主键；CDC 前置条件（`log_bin=ON`、`binlog_format=ROW`、`binlog_row_image=FULL`、复制账号权限）与现有 CDC 一致 |
| Doris 目标 | **人工预建**的 UNIQUE KEY 表；平台**不会自动建表/改列/改键/清空**；目标表必须未被其它 CDC/ETL/SQL/Flink SQL 任务占用。Flink SQL 独占由 `flink_sql_target_claim` 持久化声明；CDC/ETL 只读检查，CDC/ETL 之间仍按共享写确认策略 |
| 类型与键 | 仅 `INT / BIGINT / DECIMAL(p,s) / VARCHAR(n)`；目标 Unique Key 列集合必须与左表主键集合一一对应（直接列/列别名映射，允许复合主键/多列键，不允许表达式变换键列）；右表 ON 列必须覆盖右表主键/唯一键全部列 |

> 目标写入声明（V042）：身份为“目标数据源 + 库.表”；只有 Flink SQL 创建声明，任务当前版本或任一活跃运行绑定的旧版本均可持有。
> CDC/ETL 保存或启动写被声明目标时返回 `409 FLINK_SQL_TARGET_CONFLICT`，共享写确认、部分列确认与严格模式均不能绕过；
> Flink SQL 保存/启动也检查 CDC/ETL 当前版本与活跃旧版本。历史多写入者迁移为冲突占位，不自动选赢家，需人工处理。
> 声明只用于平台治理，不自动建表、改列、清空或重写 Doris 数据。

### 6.18.2 操作步骤（UI / API）

1. 由 ADMIN 在「运维中心 → 功能开关」打开 **Flink SQL 流式任务**（开关关闭时无此页签，不新增顶部导航）。
2. 在“同步任务”页的任务类型切换中选择 **Flink SQL 流式**。
3. 选择源 MySQL、两张源表、目标 Doris 与已存在目标表，填写受控 SELECT。能力清单与禁止项来自
   `GET /api/v1/flink-sql/capabilities`（当前阶段 `R3-T05`：开放直通列/别名、受限投影表达式、可选
   WHERE、BIGINT 与四种列类型；函数白名单仍为空）。
4. 点击“校验”：`PASSED` 才允许保存；`FAILED` 看问题码/字段/建议；`L4_UNAVAILABLE` / `UNVERIFIED`
   是“未验证”，不能保存或启动。预览展示本次校验的完整执行计划（运行时 SET、Doris 删除语义、专属集群
   checkpoint 保留数说明）；版本里的预览是保存时历史快照，启动前会按当前设置重新校验。保存时先确认目标声明，再生成不可变版本
   （独立表 `flink_sql_task` / `flink_sql_task_version` / `flink_sql_run`）。
5. 启动：重验元数据/结构指纹/L4 → 目标表独占（含 CDC/ETL 当前版本与活跃旧版本）与 server-id 复核 → 申请专属集群 → 提交并等待
   `RUNNING`；运行视图展示平台状态、Flink 原始状态（`RESTARTING` 显示“Flink 重启中”与根因）、
   jobId/作业名。运行状态由后台巡检推进，列表/详情只读；停止请求进入 `STOPPING`，终态后回收专属集群。
6. 停止：等于**取消**（不生成保存点）；请求进入 `STOPPING`，终态后回收专属集群；终态再次停止幂等返回当前记录。
7. 需要升级时重新校验并保存新版本；历史版本只读。**禁止**用手工改版本表或绕过指纹校验来“修复”漂移。

> 专属集群的 checkpoint 保留数由执行计划交给集群 `flink-conf`（`execution.checkpointing.num-retained`）；
> Flink 1.20.1 实测 SQL `SET` 与 SQL Client `flink-conf` 均不生效，不要把它们当作保留数生效依据。

### 6.18.3 可复现的真机验收与证据

在 Git Bash 中加载 `.loop/secrets.env`，设置 `E2E_ENGINE_SOURCE_CONTAINER`、`E2E_MYSQL_CONTAINER`、
`E2E_DORIS_CONTAINER`、`E2E_MYSQL_APP_PASSWORD`、`E2E_DORIS_APP_PASSWORD`、`E2E_PLATFORM_JAR` 后执行：

```bash
bash tests/e2e-flink-sql/run.sh                  # 默认 t03：直通列 + TM 丢失恢复（R3-T03/T04）
E2E_SCENARIO=t05 bash tests/e2e-flink-sql/run.sh # 表达式/WHERE/BIGINT（R3-T05）
E2E_SCENARIO=t06 bash tests/e2e-flink-sql/run.sh # 复合主键 + 目标表独占/无自动 DDL/结构漂移（R3-T06）
E2E_CAPTURE_SQL=1 E2E_R06_EXTRA=1 E2E_R06_WAIT_SECONDS=900 \
  bash tests/e2e-flink-sql/run.sh                # T03 + R3-R06 补充（约 20 分钟）
E2E_CAPTURE_SQL=1 E2E_R06_ONLY=1 E2E_R06_WAIT_SECONDS=900 \
  bash tests/e2e-flink-sql/run.sh                # 仅 R3-R06 补充（t03 平台/源表，跳过主断言；约 15 分钟）
```

脚本启动隔离平台容器（新 jar、独立 SQLite 卷、随机管理员与主密钥、显式开启 Flink SQL 与专属集群），
只操作测试库 `t03_flink_sql` / `t05_flink_sql` / `t06_flink_sql` 并清理；不会触碰 `ark_demo` 或既有 loop 作业。
真机证据、原始输出哈希与边界见 [docs/evidence/README.md](evidence/README.md)。本次 T03–T06 证据使用
MySQL 8.0.46、Doris 3.1.4-rc02、Flink 1.20.1、Flink CDC 3.7.0-1.20；T06 额外验证 TM 丢失 + 复合键追平、
目标表独占、无自动 DDL 与结构漂移拒绝。

`E2E_R06_EXTRA=1` 复用 t03 平台追加 `verify-r06.py`，`E2E_R06_ONLY=1` 使用同一 t03 平台/源表但跳过主断言；
补充脚本归一化运行期作业名/标签前缀后与版本脱敏预览逐字比对、CDC/Flink SQL
双向保存冲突、活跃旧版本 v1 目标冲突、checkpoint 保留 3 个、停止超时与失败收敛；`E2E_CAPTURE_SQL=1`
仅在隔离平台临时挂载 SQL Client 包装器捕获提交 SQL，退出时删除。停止超时为停止请求受理后暂停专属 JM、
等待运行自身 10 分钟超时的受控场景，不是生产操作建议。

### 6.18.4 常见拒绝与治理

| 现象/错误码 | 原因 | 处理 |
|---|---|---|
| `403 FLINK_SQL_DISABLED` 或页签不显示 | 功能开关关闭 | 属预期；需开启时按 §6.18.1 配置，不能只改前端 |
| `409 FLINK_SQL_DEDICATED_DISABLED` | 专属集群开关关闭 | 开启 `DATAARK_ENGINE_DEDICATED_ENABLED`；首期不降级共享集群 |
| `409 FLINK_SQL_DEDICATED_CAPACITY` | 专属集群数量/内存预算不足 | 释放运行中作业或调大预算；不排队 |
| `409 FLINK_SQL_TARGET_CONFLICT` | 目标 Doris 表已被其它 Flink SQL 当前版本/活跃旧版本、或 CDC/ETL/SQL 当前版本/活跃旧版本占用 | 解除占用或换目标表；不要并发写同一表；历史多写入者冲突占位需人工处理 |
| `409 FLINK_SQL_STRUCTURE_CHANGED`（复验 `FAILED + F180`） | 源/目标表结构指纹与保存时不一致 | 重新校验并保存新版本；旧版本不自动改写 |
| `409 FLINK_SQL_TASK_ACTIVE_RUN` | 同一任务已有活跃运行 | 等待停止或先停止旧运行 |
| `L4_UNAVAILABLE` / `UNVERIFIED` | Flink/CDC 类路径缺失或元数据不可用 | 修依赖/元数据后重新校验；不能保存/启动 |
| 运行 `RUNNING` + Flink `RESTARTING` | TM 丢失，专属集群巡检自动拉起新 TM 并从 checkpoint 恢复 | 等待恢复为 `RUNNING`；不要把它当终态失败，也不要手工杀 JobManager 来“重试” |
| 凭据/排查 | 口令只出现在提交内存与 0600 临时 SQL，提交后删除；版本/API/审计/日志不含口令或 SQL 原文 | 若怀疑泄露按安全事件处理，不把口令贴入工单 |

> 目标冲突拒绝审计：保存写 `TASK_SAVE_REJECT` / `FLINK_SQL_TASK_REJECT`，启动写 `TASK_RUN_REJECT` / `FLINK_SQL_RUN_REJECT`；
> 只记录任务、版本、目标等治理信息，不含 SQL 原文或凭据。

### 6.18.5 首期边界（不要外推）

- **并行度固定 1**；不承诺长稳/吞吐/大规模与 exactly-once；停止=取消，不提供保存点/停止保存点；
  JobManager 丢失恢复与保存点恢复不在首期。
- 函数白名单为空；不支持聚合/窗口/LEFT/RIGHT/FULL/CROSS JOIN/第三张表/子查询/CTE/UNION/DISTINCT/
  ORDER BY/LIMIT/`*`/UDF/表函数/注释/多语句/DML/DDL。
- 不提供首期批式回填、核对、编排、切换双跑或自动 DDL；目标表由人工预建并独占。
- 复合主键/多列键按 D4 集合一一映射支持（T06 真机覆盖）；`INT/BIGINT/DECIMAL(p,s)/VARCHAR(n)` 之外的
  日期时间、浮点、布尔、TEXT/JSON、枚举等拒绝。
- 生产默认 `dataark.flink-sql.enabled=false`；开启需另行审批并复核镜像/容量/备份。

## 6.19 ETL 运行时功能开关（CDC 任务）

> 正式规格见 [ETL-RUNTIME-FEATURE-SWITCH-SPEC](ETL-RUNTIME-FEATURE-SWITCH-SPEC.md) 与
> [ADR-0066](ADR/ADR-0066-runtime-feature-switch.md)。ETL 与 Flink SQL 是两个独立开关。

### 6.19.1 默认值与开关位置

- 默认值来自 `dataark.etl.enabled`（默认 `false`）；环境变量 / yml 只作为默认值。
- 管理员在**运维中心 → 功能开关**打开或关闭「ETL 数据转换（CDC 任务）」
  （key=`etl`），下一次请求立即生效、无需重启，写审计 `FEATURE_SWITCH_UPDATE`；
  非 ADMIN 只读。
- 与默认值相同的写入会删除 `feature_switch` 覆盖行，恢复跟随配置文件。
- L4 校验器装配不依赖启动开关；启动时 ETL 关闭、页面随后打开，仍会使用真实 L4 校验器
  （或依赖缺失时如实 `L4_UNAVAILABLE`）。`dataark.etl.l4-mode=required` 下不得绕过。

### 6.19.2 关闭语义（不是运行期 kill switch）

关闭 `etl` 后：

- `/api/v1/etl/**` 返回 `403 ETL_DISABLED`，提示指向运维中心「功能开关」；
- 新建或修改带 ETL 配置的任务被拒绝；
- **当前版本已启用 ETL 的任务禁止修改**：即使请求体去掉 ETL，`PUT /api/v1/tasks/{id}` 也返回
  `403 ETL_DISABLED`，当前版本号与任务内容不变；任务编辑弹窗显示明确说明并禁用保存；
- 非 ETL 的 CDC 任务创建/编辑不受影响；
- 已保存 ETL 任务的列表/详情/版本/运行记录仍可读，停止/取消/删除仍按既有生命周期规则；
- 不自动终止已运行作业；不新增对提交、恢复、切换、队列推进、补数/核对的开关闸门。

重新开启后，已存在的 ETL 任务可再次修改并生成新版本。若产品需要“关闭后已有 ETL 任务也不能启动
或继续补数”，必须另立规格，逐一覆盖提交、排队、恢复、切换、补数与核对入口。

### 6.19.3 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| `403 ETL_DISABLED`（能力清单/试算/转换） | 运行时开关 `etl` 关闭 | 管理员在运维中心 → 功能开关开启；无需改配置重启 |
| 编辑已有 ETL 任务提示“ETL 当前关闭……”且保存禁用 | 当前版本已启用 ETL，关闭状态下禁止修改 | 由管理员开启 `etl` 后重试；不要用旧前端或接口提交去 ETL 版本 |
| 开启后仍 `L4_UNAVAILABLE` | 未配置/缺少 Flink CDC 依赖或首次编译失败 | 核对 `DATAARK_ENGINE_FLINK_CDC_HOME` / Flink 目录；这是依赖不可用，不是开关未生效 |
| `dataark.etl.enabled=true` 但页面仍显示关闭 | 存在库覆盖把 `etl` 关了 | 在功能开关页恢复默认，或检查 `feature_switch` 的 `etl` 覆盖行 |
