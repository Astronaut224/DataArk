# 载数方舟（DataArk）现场安装说明

本包是**离线交付包**：镜像、配置模板、脚本、手册全在里面，服务器**不需要外网**。

> 完整手册见包内 `DEPLOY-ONSITE.md`。本文是现场版，覆盖 95% 的操作；
> 遇到本文没写的情况，查完整手册对应章节。

**目录**

- [一、三条命令装完](#一三条命令装完)
- [二、部署长什么样（拓扑图）](#二部署长什么样拓扑图)
- [三、装之前确认三件事](#三装之前确认三件事)
- [四、安装](#四安装)
- [五、装完自检](#五装完自检)
- [六、容量怎么调（slot 与内存）](#六容量怎么调slot-与内存)
- [七、端口怎么改](#七端口怎么改)
- [八、配数据源、跑通第一条同步](#八配数据源跑通第一条同步)
- [九、升级](#九升级)
- [十、备份](#十备份)
- [十一、排障速查](#十一排障速查)
- [十二、卸载](#十二卸载)

---

## 一、三条命令装完

```bash
tar -xf dataark-offline-<版本>-<架构>.tar
cd dataark-offline-<版本>-<架构>
bash install.sh --check && bash install.sh && bash smoke.sh
```

装完会打印访问地址和初始密码：

```
访问地址 : http://<本机IP>:8080/
管理员   : admin
初始密码 : ark-xxxxxxxxxxxx
```

**登录后立刻改密码**，并备份 `.env`（见第十节——里面的主密钥丢了，已存的数据源密码全部作废）。

---

## 二、部署长什么样（拓扑图）

装完是 **4 个容器**。先看清它们之间怎么通信，就明白**为什么后端端口不需要对外开放**。

```
浏览器 / 运维
  │
  │ ① 只访问这一个端口：http://<服务器IP>:8080
  ▼
dataark-web（nginx）              宿主 :8080 → 容器 :80    ← 唯一需要对外开放的端口
  │
  │ ② 容器网络内转发，不经宿主、不用开端口
  │    proxy_pass http://dataark-server:8080
  ▼
dataark-server（Spring Boot）     宿主 :8081（可选，仅排障）
  ├─③ JDBC ─────────────────▶ 源端 MySQL
  ├─③ JDBC :9030 ───────────▶ 目标 Doris
  └─④ REST :8081 ───────────▶ ┌────────────────────┐
                              │ flink-jobmanager   │  宿主 127.0.0.1:18083
                              │  容器 :8081 / :6123│  （可选，仅本机排障）
                              └─────────┬──────────┘
                                       │ ⑤ rpc :6123
                              ┌─────────▼──────────┐
                              │ flink-taskmanager  │  无宿主端口
                              │  slot 容量在这里   │
                              └────────────────────┘

数据卷（数据都在卷里，容器重建不丢）：
  <项目>_dataark-data          元数据库：任务、数据源、审计记录
  <项目>_dataark-savepoints    保存点（升级/续跑用）
  <项目>_dataark-checkpoints   检查点
```

### 哪些端口要放行

| 链路 | 走哪条网络 | 防火墙要放行吗 |
|---|---|---|
| ① 浏览器 → web:8080 | 宿主网络（对外） | **要**，且只放这一个 |
| ② nginx → server:8080 | Docker 容器网络（内部） | 不用 |
| ④ server → JM:8081 | Docker 容器网络（内部） | 不用 |
| ⑤ TM → JM:6123 | Docker 容器网络（内部） | 不用 |
| ③ server → MySQL / Doris | 现场网络（出方向） | 按现场策略 |

### 为什么后端端口不用开放

1. **浏览器只和 web 打交道。** 页面里所有 `/api` 请求也发到 web 端口，
   再由 nginx 在**容器网络内部**转给 `dataark-server:8080`——这一跳不出宿主。
   所以宿主上的 8081 开不开，都不影响页面使用。
2. **8081 只是排障通道。** 用来 `curl` 直连后端看 `/api/v1/health`。
   绑成 `127.0.0.1:8081` 即可，不必对整个网络开放。
3. **Flink UI 的 18083 同理。** 它没有鉴权，只绑本机最安全；需要时用
   `ssh -L 18083:127.0.0.1:18083 用户@服务器` 转发到本机浏览器查看。

> 端口怎么改、防火墙怎么放行，见第七节。

---

## 三、装之前确认三件事

| 项 | 怎么确认 | 说明 |
|---|---|---|
| 服务器架构 | `uname -m` → `x86_64` 或 `aarch64` | 必须与包名里的 `amd64`/`arm64` 一致，否则容器报 `exec format error` |
| Docker + Compose | `docker version`、`docker compose version` | 需要 Docker 20.10+、compose v2 |
| 端口空闲 | `ss -ltn \| grep -E '8080\|8081'` | 默认 8080（页面）、8081（后端）；被占就换，见第七节 |

服务器最低 4 核 / 8 GB / 20 GB 可用磁盘；建议 8 核 / 16 GB / 50 GB。
需要 root，或用户已在 `docker` 组（`docker info` 能跑通即可）。

---

## 四、安装

```bash
bash install.sh --check      # 只检查，不改动任何东西（强烈建议先跑）
bash install.sh              # 正式安装
```

`--check` 会核对：Docker 是否可用、compose 版本、包与架构是否匹配、`images.tar` 校验和、
端口是否被占用、磁盘余量。有问题直接给改法，不会装到一半失败。

### 常用参数

| 参数 | 默认 | 用途 |
|---|---|---|
| `--web-port` | 8080 | 浏览器访问端口 |
| `--api-port` | 8081 | 后端直连（排障用，建议写 `127.0.0.1:8081`） |
| `--flink-ui-port` | 自动挑 | Flink Web UI（只绑本机） |
| `--project` | dataark | 同机装多套时用它隔离 |
| `--no-cdc` | — | 不装 Flink（不需要实时同步时） |

例：端口被占用时

```bash
bash install.sh --web-port 18080 --api-port 127.0.0.1:18081
```

安装做的事：校验 → `docker load` → 生成 `.env`（含随机主密钥与管理员密码）→
启动容器 → 等健康检查 → 打印访问地址与初始密码。

---

## 五、装完自检

```bash
bash smoke.sh              # 全部检查（23 项）
bash smoke.sh --verbose    # 顺带打印每条命令的原始输出（排障用）
bash smoke.sh --quiet      # 只打印 FAIL / WARN
```

查三块：容器是否都在跑、**端口**映射与连通性、**容量**（slot/内存是否真的按 `.env` 生效）。
退出码 0 = 通过，1 = 有 FAIL，可直接当发布门禁。

正常输出：

```
================ 自检通过 ================
PASS 23   WARN 2   FAIL 0   SKIP 0
```

常见 FAIL：

| FAIL 信息 | 含义 |
|---|---|
| `TM 容器内 memory.process.size=... 但 .env 是 ...` | 改了 `.env` 但没重建容器 → 再跑一次 `bash install.sh` |
| `总 slot 不一致：.env 期望 N，Flink 实际 M` | 同上 |
| `Flink 里没有 TaskManager` | TM 起不来（多为内存不足），看 `docker logs <项目>-flink-taskmanager-1` |
| `...对 flink 用户不可写` | checkpoint 目录权限不对，作业会一直 checkpoint 失败 |
| `页面 ... 返回 5xx` | 后端没起来，或端口被别的程序占了 |

---

## 六、容量怎么调（slot 与内存）

**两个旋钮都在 `.env` 里，改完 `bash install.sh` 生效（约 10 秒，不动数据）。**

| 配置项 | 默认 | 含义 |
|---|---|---|
| `DATAARK_FLINK_TASK_SLOTS` | `2` | 每个 TaskManager 的 slot 数 |
| `DATAARK_FLINK_TM_MEMORY` | `1728m` | TaskManager 进程总内存 |

```
总 slot = TaskManager 个数 × DATAARK_FLINK_TASK_SLOTS
```

交付包是 1 个 TM × 2 slot = **2 slot**，即同一时刻最多跑 2 个并行度。

### 改法

```bash
cd <交付包目录>

sed -i 's/^DATAARK_FLINK_TASK_SLOTS=.*/DATAARK_FLINK_TASK_SLOTS=4/' .env
sed -i 's/^DATAARK_FLINK_TM_MEMORY=.*/DATAARK_FLINK_TM_MEMORY=4g/' .env

bash install.sh
bash smoke.sh          # 确认真的生效了
```

### 建议配多少

两条原则：

1. **一个 slot 至少留 1 GB 内存**——CDC 做全量快照那一段内存会明显上涨。
2. **slot 数不超过可分配的 CPU 核数**，超了只是多排队。

| 服务器规格 | 每 TM slots | TM 个数 | 总 slot | 建议 TM 内存 |
|---|---|---|---|---|
| 4 核 / 8 GB | 2 | 1 | **2** | 1728m（默认） |
| 8 核 / 16 GB | 4 | 1 | **4** | 4g |
| 16 核 / 32 GB | 4 | 2 | **8** | 4g（每个 TM） |
| 32 核 / 64 GB | 8 | 2 | **16** | 8g（每个 TM） |

实测占用参考（2 slot 时）：TM 871 MiB、JM 811 MiB、平台 397 MiB
——**平台侧固定开销约 2 GB**，剩下才是能给 slot 的。

### ⚠️ 三个容易踩的点

**① TM 内存默认是 1728m，不是 1600m。**
Flink 对 **TaskManager** 的默认是 1728m，对 **JobManager** 才是 1600m。
查 `config.yaml` 时一定看清是 `taskmanager:` 段还是 `jobmanager:` 段。

**② 明明 slot 空闲，提交却报「集群内存余量不足」。**
准入策略里的「内存余量下限」默认 512 MiB，而「集群未分配内存」常在 512 附近，
差 1 MiB 就被拒。处理：运维中心把下限调到 **256**（保存立即生效），
或把 `DATAARK_FLINK_TM_MEMORY` 调大后 `bash install.sh`。

**③ 想限制平台只用几个 slot**——去「运维中心 → 准入策略 → 平台 slot 上限」，
留空=不限。它只是**闸门**，不会增加物理槽位。

---

## 七、端口怎么改

**三个端口全可改，都在 `.env` 里。**

| 配置项 | 默认值 | 宿主 → 容器 | 谁会用 |
|---|---|---|---|
| `DATAARK_COMPOSE_WEB_PORT` | `8080` | `宿主:80` | **用户访问页面就是它**，必须对外放行 |
| `DATAARK_COMPOSE_SERVER_PORT` | `8081` | `宿主:8080` | 后端直连，**只排障用** |
| `DATAARK_COMPOSE_FLINK_UI_PORT` | `127.0.0.1:18083` | `宿主:8081` | Flink Web UI，默认只绑本机 |

> **容器内端口（80 / 8080 / 8081）不用改也不能改**。页面和后端在容器网络内
> 按服务名互访，改宿主映射不影响内部通信——所以换端口很安全。

### 改法

**装的时候指定**（写进 `.env`，以后重装/升级都沿用）：

```bash
bash install.sh --web-port 18080 --api-port 127.0.0.1:18081 --flink-ui-port 18084
```

**装完之后改**：

```bash
cd <交付包目录>
sed -i 's|^DATAARK_COMPOSE_WEB_PORT=.*|DATAARK_COMPOSE_WEB_PORT=18080|' .env
sed -i 's|^DATAARK_COMPOSE_SERVER_PORT=.*|DATAARK_COMPOSE_SERVER_PORT=127.0.0.1:18081|' .env
bash install.sh          # 按新端口重建，不动数据
```

`install.sh` 没指定端口时会沿用 `.env` 里已有的值，不会改回默认。

### 建议

- **后端端口和 Flink UI 端口都绑 `127.0.0.1:`**（写成 `127.0.0.1:18081`）。
  它们只排障用，不需要对整个网络开放；需要时用
  `ssh -L 18081:127.0.0.1:18081 用户@服务器` 转发到本机。
- 换端口后同步**防火墙/安全组**放行（只放 web 端口）：

  ```bash
  firewall-cmd --permanent --add-port=18080/tcp && firewall-cmd --reload   # firewalld
  ufw allow 18080/tcp                                                      # ufw
  ```

- 端口值两种写法都支持：`18080`（绑所有网卡）/ `127.0.0.1:18080`（只绑本机）。

---

## 八、配数据源、跑通第一条同步

### 8.1 源端 MySQL 要满足

| 项 | 要求 |
|---|---|
| 账号权限 | `SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT` |
| `binlog_format` | `ROW` |
| `binlog_row_image` | `FULL` |
| `gtid_mode` | 建议 `ON` |

### 8.2 配数据源

「数据源」→ 新建两个：

- **源（MySQL）**：填主机/端口/库/账号，保存前点「测试连接」。
  失败常见两类原因：账号缺 `REPLICATION CLIENT`、跨网探测超时
  （把 `.env` 的 `DATAARK_PROBE_CONNECT_TIMEOUT_MS` 调大后 `bash install.sh`）。
- **目标（Doris）**：端口是 **9030**（MySQL 协议），不是 8030（HTTP）。

### 8.3 Doris 只有 1 个 BE

Doris 默认建表 `replication_num = 3`，单 BE 环境必须为 1，否则报
`Failed to find enough backend`。两个办法：

1. 平台建表策略选 **lenient**，并确认目标端表已按 1 副本建好；
2. 先在 Doris 手工建表：

```sql
CREATE TABLE ods.orders (
  id BIGINT, customer VARCHAR(64), amount DECIMAL(12,2)
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num" = "1");
```

### 8.4 建任务并验证

「任务」→ 新建 → 选源/目标 → 选表 → 保存为 v1 → 「启动」。

验证：源库改一条数据 → 几秒后 `SELECT * FROM ods.orders` 能在 Doris 看到 →
平台「任务详情」的**实时指标**卡处理量在涨、**Checkpoint 状态**显示「正常」。

---

## 九、升级

在**当前包目录**执行（`.env` 在这里），指向新包：

```bash
# ① 先看计划，不动任何东西（必看「运行中作业: N 个」是否与实际相符）
bash upgrade.sh --images /opt/dataark-offline-0.2.1-amd64 --dry-run

# ② 正式升级
bash upgrade.sh --images /opt/dataark-offline-0.2.1-amd64
```

它做的事：优雅停止作业取保存点 → 换镜像 → **停机备份元数据库** → 替换 compose.yml →
重建容器 → 等平台就绪 → 从保存点恢复作业。
**数据不丢**，作业不会从零重跑。

- 升级会**一并替换 compose.yml**（旧文件留 `compose.yml.upgrade-backup`，并打印 diff）——
  否则新版本对编排的改动（挂载、Flink 参数）会悄悄不生效；
- 元数据库备份落在当前目录 `dataark-meta-pre-<新版本>-<时间戳>.tar.gz`：
  升级会在启动时自动执行数据库迁移，**迁移不可逆**，这份备份是最后的退路。

| 情况 | 命令 |
|---|---|
| 升级后有问题，要回滚 | `bash upgrade.sh --rollback`（`.env` 与 `compose.yml` 都还原） |
| 确认可以丢进度，强行升级 | `bash upgrade.sh --images ... --force` |
| 没有 upgrade.sh 时的兜底 | 解新包 → 把旧 `.env` 拷过来 → `bash install.sh`（作业会被中断） |

> ⚠️ 升级会重建容器，期间**不要**在平台上提交新任务。

### 升级到 0.3.0 要额外确认的三件事

0.3.0 改了编排，这三条**不生效也不会报错**，只会"功能看着有、实际不工作"，请逐条核对：

```bash
PROJ=$(grep -E '^DATAARK_COMPOSE_PROJECT=' .env | cut -d= -f2); PROJ=${PROJ:-dataark}
SRV=$(docker ps --format '{{.Names}}' | grep -m1 'dataark-server')
JM=$(docker ps --format '{{.Names}}' | grep -m1 'flink-jobmanager')

# ① 平台有没有挂上 checkpoint 卷（不挂 → 作业恢复里"从 checkpoint 恢复"必然失败）
docker inspect --format '{{range .Mounts}}{{.Destination}}{{"\n"}}{{end}}' "$SRV" | grep checkpoints
#   期望：/data/dataark/checkpoints

# ② Flink 有没有带上保留策略（没开 → 作业一被取消，checkpoint 文件就被删）
docker exec "$JM" grep -E 'externalized-checkpoint-retention|num-retained' /opt/flink/conf/flink-conf.yaml
#   期望：RETAIN_ON_CANCELLATION 与 3

# ③ 版本与提交对不对得上
curl -s http://127.0.0.1:8081/api/v1/health | grep -E '"version"|"commit"'
#   期望：version=0.3.0，commit 与 MANIFEST.txt 的「代码提交」一致
```

0.3.0 新增的界面：**运维中心 → 作业恢复**（第 4 个页签）。JM 重建后作业丢了，
在这里「创建恢复计划（不提交作业）」→「启动恢复」。详细步骤见包内
`DEPLOY-ONSITE.md` 与 `RUNBOOK` §10.12；排障看 README「十一、排障速查」里
`Cannot find checkpoint or savepoint file/directory` 那一行。

---

## 十、备份

| 备份什么 | 在哪 | 为什么 |
|---|---|---|
| **`.env`** | 交付包目录 | 主密钥丢了，已存的数据源密码**全部作废**，只能重填 |
| 元数据库 | 卷 `<项目>_dataark-data` | 任务、数据源、审计记录 |
| 保存点 | 卷 `<项目>_dataark-savepoints` | 从断点续跑用 |

```bash
# 元数据库备份（先停平台容器，拿到一致的 SQLite 快照；约 2 秒不可用）
PROJ=$(grep -E '^DATAARK_COMPOSE_PROJECT=' .env | cut -d= -f2); PROJ=${PROJ:-dataark}
docker stop ${PROJ}-dataark-server-1
docker run --rm -v ${PROJ}_dataark-data:/d -v "$PWD":/b \
  --entrypoint sh ${PROJ}/dataark-server:$(grep -E '^DATAARK_TAG=' .env | cut -d= -f2) \
  -c 'tar czf /b/dataark-meta-$(date +%F).tar.gz -C /d .'
docker start ${PROJ}-dataark-server-1
```

> 为什么用平台镜像而不是 `alpine`：现场是**离线**的，包里没有 alpine 镜像，
> 用它会卡在 `docker pull`。为什么先停容器：直接 tar 一个正在写的 SQLite（带 WAL）
> 可能拷到写了一半的页，恢复时打开失败。

项目名：`grep DATAARK_COMPOSE_PROJECT .env`，默认 `dataark`。

---

## 十一、排障速查

先跑 `bash smoke.sh`，多数问题它能直接指出。

| 现象 | 常见原因 / 处理 |
|---|---|
| 页面打不开 | web 容器没起（`bash install.sh --status`）；或防火墙没放行 |
| **升级后某些菜单点不开，控制台报 `Failed to fetch dynamically imported module: .../XxxView-<hash>.js`** | 浏览器还拿着升级前的 `index.html`（它引用的是旧版本带 hash 的 chunk，新镜像里已经没有这些文件）。**先 Ctrl+F5 硬刷新**；仍不行就清该站点缓存。0.3.0 起的 web 镜像已给 `index.html` 加 `no-store`，新用户不会再踩；但**升级前就已经缓存了旧页面的浏览器**仍需硬刷新一次 |
| 页面能开、登录 502 | 后端没就绪，等 30 秒；持续则看 `docker logs <项目>-dataark-server-1` |
| 保存数据源报 `MASTER_KEY_MISSING` | `.env` 里主密钥为空，重新生成或从备份恢复 |
| 测试连接超时 | 跨网延迟，调大 `DATAARK_PROBE_CONNECT_TIMEOUT_MS` 后 `bash install.sh` |
| 提交任务报 409「引擎未配置」 | `.env` 缺引擎配置，或当初用了 `--no-cdc` 安装 |
| 作业 RUNNING 但数据不动 | 源库 `binlog_format` 不是 ROW；账号缺 REPLICATION 权限 |
| **checkpoint 一直是 0** | ①`grep CLIENT_OPTIONS .env` 要含 `-Dexecution.checkpointing.interval=30s`；②目录属主须是 `flink`：`docker exec <项目>-flink-jobmanager-1 ls -ld /data/dataark/checkpoints` |
| **从 checkpoint 恢复报 `Cannot find checkpoint or savepoint file/directory`** | ①平台容器没挂 `dataark-checkpoints` 卷（0.3.0 起的 compose 已挂，自己改过 compose 的需补回）；②该 checkpoint 已被新 checkpoint 顶掉（`state.checkpoints.num-retained` 默认 1，本仓 compose 已设 3）；③作业是被取消的且没开 retention。详见 RUNBOOK §10.12 |
| **slot 空闲却报内存不足** | 见第六节「内存余量下限」，调到 256 |
| 提交后一直排队不报错 | 「运维中心 → 准入策略 → 平台 slot 上限」填了数字且已占满，留空=不限 |
| 端口被占用 | 见第七节，改 `.env` 后 `bash install.sh` |
| 容器 unhealthy | JM 探针探 8081 属正常；看 `docker inspect --format '{{.State.Health}}' <容器>` |

取日志：

```bash
docker logs <项目>-dataark-server-1   --tail 200
docker logs <项目>-flink-jobmanager-1 --tail 200
docker logs <项目>-flink-taskmanager-1 --tail 200
```

**报问题时请附上这三样**，能省一轮来回：

```bash
cat MANIFEST.txt              # 包的版本/架构
bash smoke.sh                 # 自检结果
docker logs <项目>-dataark-server-1 --tail 100
```

---

## 十二、卸载

```bash
bash install.sh --down                    # 停容器，保留数据

# 连数据一起删（谨慎）
docker volume rm <项目>_dataark-data \
                 <项目>_dataark-savepoints \
                 <项目>_dataark-checkpoints
```

`<项目>` 默认为 `dataark`；用 `--project` 装过的话换成对应名字
（`grep DATAARK_COMPOSE_PROJECT .env`）。
