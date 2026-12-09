# 载数方舟（DataArk）现场部署手册

> 面向现场交付与运维。**不假设**任何特定项目的 IP、端口、库名——所有现场信息在第 2 章一次填完。
> 适用版本：V0.2.0 起。

**按时间顺序读，不要跳**：打包 → 上线前准备 → 部署 → 上线配置 → 日常运维。

```
 ①打包                ②上线前准备           ③部署              ④上线配置          ⑤日常运维
 开发机               现场（动手前）        现场                现场               现场
┌──────────────┐   ┌────────────────┐  ┌──────────────┐   ┌──────────────┐   ┌─────────────┐
│build-bundle  │ → │ 填信息表        │→ │ 拷包/解包    │→  │ 配数据源     │→  │ 升级        │
│ 产出交付包   │   │ 定容量、定端口  │  │ 体检 install │   │ 建任务跑通   │   │ 备份        │
└──────────────┘   └────────────────┘  │ 装 install   │   │ 验证数据在动 │   │ 排障        │
   第 1 章             第 2 章          │ 验 smoke     │   └──────────────┘   └─────────────┘
                                        └──────────────┘        第 4 章            第 5 章
                                             第 3 章
```

## 谁该看哪一章

| 你的角色 | 只看这些 |
|---|---|
| 开发 / 交付人员（打那个包的人） | 第 1 章 + 附录 A（哪些验证过） |
| 现场运维（装到客户机房的人） | 第 2、3、4 章 |
| 长期维护的人 | 第 2、5 章 |
| 想核对"这东西到底测过没有" | 附录 A、附录 B |

> 另有 `docs/DEPLOY-CROSS-NET.md`，那是**开发自测记录**（跨网实验、故障注入、实测数据），
> 现场不需要看。

---

# 第 1 章 打包

> 这一章在**开发机**上做。现场服务器不需要外网，构建机需要。

## 1.1 一条命令

```bash
bash deploy/onsite/build-bundle.sh
```

产出：`dist-bundle/dataark-offline-<版本>-<架构>.tar`（约 860 MB），
内含平台 + 前端 + Flink CDC 三个镜像，以及安装/升级/自检脚本。

## 1.2 常用参数

| 场景 | 命令 |
|---|---|
| 默认（amd64，含 CDC） | `bash deploy/onsite/build-bundle.sh` |
| ARM 服务器（鲲鹏/飞腾） | `bash deploy/onsite/build-bundle.sh --arch arm64` |
| 只要平台，不要 Flink | `bash deploy/onsite/build-bundle.sh --platform-only` |
| 指定版本与输出目录 | `bash deploy/onsite/build-bundle.sh --tag 0.2.1 --out-dir /d/deliver` |
| CDC 发行版不在默认位置 | `DATAARK_CDC_DIST=/path/to/flink-cdc-3.7.0-1.20 bash deploy/onsite/build-bundle.sh` |

全部参数：`bash deploy/onsite/build-bundle.sh --help`。

## 1.3 交付包里有什么

```
dataark-offline-0.2.0-amd64/
├── images.tar            三个镜像（平台 / 前端 / Flink+CDC 引擎）
├── images.tar.sha256     完整性校验
├── compose.yml           容器编排（不要改，参数走 .env）
├── install.sh            安装（体检 / 安装 / 状态 / 停止）
├── upgrade.sh            无缝升级（停作业取保存点 → 换镜像 → 恢复）
├── smoke.sh              交付前自检（容量 + 端口）
├── README-ONSITE.md      现场一页版（本手册的浓缩）
├── DEPLOY-ONSITE.md      本文件（完整手册）
└── MANIFEST.txt          版本 / 架构 / 镜像清单
```

包里自带脚本和手册，所以现场**不需要再从仓库取任何东西**。

## 1.4 打包机要求

- Docker 已启动（Desktop 或 Engine 都行）
- 能联网：下载 Maven 依赖与基础镜像
- 磁盘：至少 8 GB 空闲（镜像 + 产物）
- 架构要与目标一致（见 2.2）

打包脚本会自检：每个镜像的 `os`/`arch` 必须与 `--arch` 一致，不一致直接失败并说明原因，
不会产出"看着成功、装到现场 exec format error"的包。

---

# 第 2 章 上线前准备

> 这一章在**现场**做，动手安装之前完成。跳过这章的代价是装到一半发现端口被占、库名不对。

## 2.1 现场信息收集表

### 平台本身

| 项 | 示例 | 现场值 |
|---|---|---|
| 服务器 IP | <server-ip> | |
| CPU / 内存 | 8 核 / 16 GB | |
| 页面端口（空闲） | 8080 | |
| 后端端口（仅排障，建议只绑本机） | 127.0.0.1:8081 | |
| Flink UI 端口（仅排障，只绑本机） | 127.0.0.1:18083 | |
| 是否要实时同步（Flink CDC） | 是 / 否 | |
| 需要同时跑几个同步任务 | 3 | |
| 单任务并行度 | 1 | |

> 后两行决定 slot 要开多少，怎么算见 **2.3**；端口怎么定见 **2.4**。

### 源端 MySQL

| 项 | 示例 | 现场值 |
|---|---|---|
| 主机 | <mysql-host> | |
| 端口 | 3306 | |
| 库名 | business | |
| 同步账号 | ark_cdc | |
| 账号权限 | `SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT` | |
| binlog 格式 | `ROW` | |
| `binlog_row_image` | `FULL` | |
| `gtid_mode` | 建议 `ON` | |

### 目标端 Doris

| 项 | 示例 | 现场值 |
|---|---|---|
| FE 主机 | <doris-fe-host> | |
| FE MySQL 协议端口 | 9030 | |
| 库名 | ods | |
| 账号 | root | |
| **BE 数量** | 1 / 3 | |

> **BE 数量决定建表成败**：只有 1 个 BE 时 `replication_num` 必须为 1（详见 4.2）。

## 2.2 服务器与架构要求

| 项 | 最低 | 建议 | 怎么查 |
|---|---|---|---|
| CPU | 4 核 | 8 核 | `nproc` |
| 内存 | 8 GB | 16 GB（含 Flink） | `free -g` |
| 磁盘 | 20 GB 可用 | 50 GB（含 checkpoint/保存点） | `df -h` |
| 系统 | Linux x86_64 或 aarch64 | Ubuntu 20.04+ / CentOS 7+ | `uname -m` |
| Docker | 20.10+ | 24+ | `docker version` |
| Compose | v2 插件 | v2 | `docker compose version` |
| 网络 | **不需要外网** | — | — |

> 需要 root，或用户已在 `docker` 组（`docker info` 能跑通即可）。

**架构必须与包名一致**，否则容器报 `exec format error`：

| `uname -m` | 需要的包 |
|---|---|
| `x86_64` | `-amd64` |
| `aarch64` | `-arm64`（鲲鹏/飞腾） |

`install.sh` 会在安装前拦住架构不符的包，不会让你装到一半才失败。

## 2.3 容量规划（slot 与内存）

「运维中心 → 集群容量」里那几个数字，**平台自己一个都不设置，全部实时读 Flink**。
先把三件事分清，否则容易改错地方：

| 概念 | 界面位置 | 谁决定 | 作用 |
|---|---|---|---|
| **集群 slot 总数** | 集群容量 → slot 总数 | Flink（TM 个数 × 每个 TM 的 slots） | 物理容量：真正能并行跑多少 |
| **平台 slot 上限** | 准入策略 → 平台 slot 上限 | 平台（存库；留空/0 = 不限） | 只给平台**画边界**，多团队共用集群时用；**不增加槽位** |
| **任务并行度** | 任务编辑 → 并行度 | 每个任务各自配置 | 一个作业占几个 slot |

### 怎么算

```
slot 总数 = TaskManager 个数 × 每个 TM 的 numberOfTaskSlots
```

两个旋钮都在 `.env` 里：

| 配置项 | 默认 | 含义 |
|---|---|---|
| `DATAARK_FLINK_TASK_SLOTS` | `2` | 每个 TM 的 slot 数 |
| `DATAARK_FLINK_TM_MEMORY` | `1728m` | TM 进程总内存 |

交付包默认 1 个 TM × 2 slot，所以装出来就是 **2 slot**，平台侧不用改任何配置。

### 建议配置多少

两条原则：

1. **一个 slot 至少留 1 GB 内存**——CDC 做全量快照那一段内存会明显上涨，
   按稳态数字算会在首次全量时 OOM。
2. **slot 数不超过可分配的 CPU 核数**，超了只是多排队，不会更快。

| 服务器规格 | 每 TM slots | TM 个数 | 总 slot | 建议 TM 内存 | 适合场景 |
|---|---|---|---|---|---|
| 4 核 / 8 GB | 2 | 1 | **2** | 1728m（默认） | 1~3 个小表任务，交付包默认值 |
| 8 核 / 16 GB | 4 | 1 | **4** | 4g | 中小规模，10 张表以内 |
| 16 核 / 32 GB | 4 | 2 | **8** | 4g（每个 TM） | 多任务并发 |
| 32 核 / 64 GB | 8 | 2 | **16** | 8g（每个 TM） | 大规模、多任务 |

实测占用参考（8 核 / 62 GB 的机器，跑 2 slot 时的真实值）：

```
flink-taskmanager-1  871 MiB
flink-jobmanager-1   811 MiB
dataark-server-1     397 MiB
```

即：**平台侧固定开销约 2 GB**，剩下的才是可以给 slot 的内存。

### 怎么设置

**首次安装时**直接写进 `.env`（推荐做法是先装再改，见下一段；也可以装完立刻改）：

```bash
# 装完之后调整（最常用）
cd <交付包目录>

sed -i 's/^DATAARK_FLINK_TASK_SLOTS=.*/DATAARK_FLINK_TASK_SLOTS=4/' .env
sed -i 's/^DATAARK_FLINK_TM_MEMORY=.*/DATAARK_FLINK_TM_MEMORY=4g/' .env

bash install.sh          # 按新配置重建，约 10 秒；不动数据
```

`.env` 里没有这两行时（老版本装的），`install.sh` 会自动补上默认值，可以直接编辑。

**加 TaskManager**（总容量翻倍）：

```bash
cd <交付包目录>
PROJ=$(grep -E '^DATAARK_COMPOSE_PROJECT=' .env | cut -d= -f2-)
docker compose -p "$PROJ" --env-file .env -f compose.yml \
  --profile cdc up -d --scale flink-taskmanager=2
```

总容量 = 2 个 TM × 每 TM slots。注意**每个 TM 默认要 1.7 GB 内存**，加 TM 前先确认内存够。

> `DATAARK_FLINK_TM_MEMORY` 默认 **1728m**，这是 Flink 1.20 对 **TaskManager** 的官方默认。
> 别和 **JobManager 的 1600m** 记混——两者在 `config.yaml` 里是两个独立配置，
> 查的时候一定看清是 `taskmanager:` 段还是 `jobmanager:` 段（实测踩过这个坑）。
> 常见取值：`1728m`（默认）、`2g`、`4g`、`8g`。

### ⚠️ 内存余量下限（最容易踩的坑）

准入策略里有个「内存余量下限（MiB）」，默认 **512**。
平台拿它和「集群未分配内存」比：**剩余 < 下限** 就拒绝提交、任务进排队。

这个「集群未分配内存」是 Flink 上报的 TM `hardware.freeMemory`（TM 进程内存扣掉已用之后
剩的那部分），**恰好经常落在 512 附近**：

```
剩余 512 MiB、下限 512 MiB  → 512 < 512 不成立，能过（但已在边界上）
剩余 511 MiB、下限 512 MiB  → 拒绝，报「集群内存余量不足」
```

现象：**明明 slot 是空闲的，提交却提示内存不足。**

处理办法（任选）：

- 把「内存余量下限」调到 **256**（小集群推荐），保存立即生效、不用重启；
- 或把 `DATAARK_FLINK_TM_MEMORY` 调大后 `bash install.sh`，余量自然变多。

### 怎么验证改对了

装完跑一次自检即可（它会同时核对 slot 与内存，见 3.5）：

```bash
bash smoke.sh
```

手工核对：

```bash
# Flink 实际报的容量
docker exec <项目名>-flink-jobmanager-1 sh -c 'curl -s http://localhost:8081/overview'
# 期望看到 "slots-total":<新值>

# TM 容器内实际生效的配置
docker exec <项目名>-flink-taskmanager-1 sh -c \
  'grep -A1 numberOfTaskSlots /opt/flink/conf/config.yaml'
```

再回界面点「集群容量 → 刷新」，slot 总数应同步变化。

## 2.4 端口规划

**三个端口全都能改，都写在 `.env` 里。**

| 配置项 | 默认值 | 宿主 → 容器 | 谁会用 |
|---|---|---|---|
| `DATAARK_COMPOSE_WEB_PORT` | `8080` | `宿主:80` | **用户访问页面就是它**，必须对外放行 |
| `DATAARK_COMPOSE_SERVER_PORT` | `8081` | `宿主:8080` | 后端直连口，**只排障用**；页面访问不经过它 |
| `DATAARK_COMPOSE_FLINK_UI_PORT` | `127.0.0.1:18083` | `宿主:8081` | Flink Web UI，默认**只绑本机** |

### 先说清：改的是"宿主侧映射"，容器内端口不动

| 容器内端口 | 是什么 | 能改吗 |
|---|---|---|
| `80` | 前端 nginx | 不改（镜像里写死，也不需要改） |
| `8080` | 后端 Spring Boot | 不改 |
| `8081` | Flink REST / Web UI | 不改 |

页面之所以能和后端通信，是 nginx 在**容器网络内部**按服务名
`proxy_pass http://dataark-server:8080` 转发的，跟宿主端口无关。
所以把宿主端口从 8080 改成 18080，**内部通信完全不受影响**。

端口值两种写法都支持：`18080`（绑所有网卡）或 `127.0.0.1:18080`（只绑本机）。

### 怎么设置

**安装时指定**（会写进 `.env`，以后重装/升级都沿用）：

```bash
bash install.sh --web-port 18080 --api-port 127.0.0.1:18081 --flink-ui-port 18084
```

**装完之后改**：

```bash
cd <交付包目录>

sed -i 's|^DATAARK_COMPOSE_WEB_PORT=.*|DATAARK_COMPOSE_WEB_PORT=18080|' .env
sed -i 's|^DATAARK_COMPOSE_SERVER_PORT=.*|DATAARK_COMPOSE_SERVER_PORT=127.0.0.1:18081|' .env

bash install.sh          # 按新端口重建（不动数据）
```

`install.sh` **没指定端口时会沿用 `.env` 里已有的值**，所以上面这条不会把端口改回默认：

```
[dataark] 沿用 .env 里的页面端口：18080
[dataark] 沿用 .env 里的后端端口：127.0.0.1:18081
```

只想动某一个容器、不想整体重建时：

```bash
PROJ=$(grep -E '^DATAARK_COMPOSE_PROJECT=' .env | cut -d= -f2-)
docker compose -p "$PROJ" --env-file .env -f compose.yml up -d --no-build
```

### 建议

1. **`DATAARK_COMPOSE_SERVER_PORT` 建议绑 `127.0.0.1:`**。页面只和 web 端通信，
   后端口没必要对整个网络开放；排障时用 `ssh -L` 转发即可。
2. **`DATAARK_COMPOSE_FLINK_UI_PORT` 保持 `127.0.0.1:` 前缀**。共享服务器上
   18083 这类端口很容易被别人占用（实测遇到过），而且 Flink UI 没有鉴权，
   暴露到网络上不合适。
3. **端口冲突时脚本会提前拦住**并给出改法，不会"装到一半失败"：

   ```
   [错误] 端口 8080 已被占用（不是本平台的容器）。
      → 换端口重跑：bash install.sh --web-port 18080 --api-port 18081
   ```

4. 换端口后记得同步**防火墙/安全组**放行（只放 web 端口即可）：

   ```bash
   # firewalld
   firewall-cmd --permanent --add-port=18080/tcp && firewall-cmd --reload
   # ufw
   ufw allow 18080/tcp
   ```

### 怎么验证改对了

```bash
docker ps --filter name=<项目名> --format '{{.Names}} -> {{.Ports}}'   # 映射对不对
curl -s http://127.0.0.1:18081/api/v1/health                          # 后端
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18080/      # 页面，应 200
```

浏览器打开 `http://<服务器IP>:18080/` 能登录就说明改对了。同样可以交给 3.5 的自检脚本。

---

# 第 3 章 部署

## 3.1 拷包

```bash
scp dataark-offline-0.2.0-amd64.tar <ssh-user>@<server-ip>:/opt/
```

用 `scp`/`rsync`，**不要**用文本方式（FTP ASCII、聊天工具传文件）传，会损坏大文件。

## 3.2 解开

```bash
cd /opt
tar -xf dataark-offline-0.2.0-amd64.tar
cd dataark-offline-0.2.0-amd64
```

## 3.3 安装前体检

```bash
bash install.sh --check
```

只做检查，**不改任何东西**。核对：Docker 是否可用、compose 版本、包与架构是否匹配、
`images.tar` 校验和、端口是否被占用、磁盘余量。

有问题会直接给出改法，例如：

```
[错误] 端口 8080 已被占用。
   → 换端口重跑：bash install.sh --web-port 18080 --api-port 18081
```

## 3.4 安装

按 2.3 / 2.4 定好的容量与端口执行：

```bash
bash install.sh --web-port 8080 --api-port 127.0.0.1:8081
```

| 参数 | 默认 | 用途 |
|---|---|---|
| `--web-port` | 8080 | 浏览器访问端口 |
| `--api-port` | 8081 | 后端直连（排障用） |
| `--flink-ui-port` | 自动挑 | Flink Web UI 端口（只绑本机） |
| `--project` | dataark | 同机装多套时用它隔离 |
| `--no-cdc` | — | 不启动 Flink（不需要实时同步时） |

脚本做的事：校验 → `docker load` → 生成 `.env`（含随机主密钥与管理员密码）→
`compose up` → 等健康检查 → 打印访问地址与初始密码。

装完 `.env` 里会有容量两行，可以直接编辑后再 `bash install.sh`（见 2.3）。

## 3.5 部署后自检（smoke.sh）

**装完必跑**。它把第 2 章规划的东西逐项核对一遍：

```bash
bash smoke.sh              # 全部检查
bash smoke.sh --verbose    # 顺带打印每条命令的原始输出（排障用）
bash smoke.sh --quiet      # 只打印 FAIL / WARN
```

检查 23 项，分三块：

| 块 | 查什么 |
|---|---|
| 前置 | `.env` 存在、docker / compose 可用 |
| 容器 | server / web / Flink JM / TM 四个都在跑 |
| **端口** | 映射值与 `.env` 一致；端口真的在监听；页面 200；nginx 反代 `/api/v1/health` 200；后端健康 UP |
| **容量** | Flink `slots-total` = TM 数 × `.env` 的 slot 数；**TM 容器内实际生效的** slot 与内存和 `.env` 一致；内存余量是否贴近准入门槛；checkpoint/保存点目录对 `flink` 用户可写 |

**退出码 0 = 全过（可能带 WARN），1 = 有 FAIL**，可以直接当发布门禁用。

正常的样子：

```
3. 容量（slot 与内存）是否与 .env 一致
  [PASS] Flink 报容量：TM 1 个 × 2 slot = 期望 2，实际 slots-total=2，空闲 2
  [PASS] TM 容器内 numberOfTaskSlots=2（与 .env 一致）
  [PASS] TM 容器内 memory.process.size=1728m（与 .env 一致）
  [WARN] 内存余量 512 MiB 已接近准入门槛（默认 512 MiB）...
  [PASS] /data/dataark/checkpoints 对 flink 用户可写

================ 自检通过 ================
PASS 23   WARN 2   FAIL 0   SKIP 0
```

FAIL 基本就这几类：

| FAIL 信息 | 含义 |
|---|---|
| `TM 容器内 memory.process.size=... 但 .env 是 ...` | 改了 `.env` 但没重建 TM |
| `总 slot 不一致：.env 期望 N，Flink 实际 M` | 同上，或加了 TM 但没等它注册 |
| `Flink 里没有 TaskManager` | TM 起不来（内存不足最常见），看 `docker logs <项目>-flink-taskmanager-1` |
| `...对 flink 用户不可写` | checkpoint/保存点目录权限不对，作业会一直 checkpoint 失败 |
| `页面 ... 返回 5xx` | 后端没起来，或端口被别的程序占了 |

> 也可以指向别的部署（不用把脚本拷过去）：
>
> ```bash
> DATAARK_ENV_FILE=/path/.env DATAARK_COMPOSE_FILE=/path/compose.yml bash smoke.sh
> ```

## 3.6 首次登录

```bash
bash install.sh --status                                  # 看容器状态
curl -s http://127.0.0.1:<后端端口>/api/v1/health         # 看后端健康
```

浏览器打开 `http://<服务器IP>:<页面端口>/`，用 `admin` + 安装结束时打印的密码登录。

登录后**立刻改管理员密码**，并备份 `.env`（里面是加密主密钥，丢了旧数据源密码全作废）。

接下来进入第 4 章配置数据源、跑通第一条同步。

---

# 第 4 章 上线配置与验证

## 4.1 配置数据源

「数据源」→ 新建两个：

**源（MySQL）**：填 2.1 的信息。保存前点「测试连接」。
失败时最常见两类原因：账号权限不足（缺 `REPLICATION CLIENT`）、
以及跨网探测超时（把 `.env` 里 `DATAARK_PROBE_CONNECT_TIMEOUT_MS` 调大后 `bash install.sh`）。

**目标（Doris）**：填 2.1 的信息。注意端口是 **9030**（MySQL 协议），不是 8030（HTTP）。

## 4.2 Doris 只有 1 个 BE

Doris 默认建表 `replication_num = 3`。单 BE 环境必须为 1，否则任务失败：

```
Failed to find enough backend (need 3, available 1)
```

两个办法（任选）：

1. 平台建表策略选 **lenient**，并确认目标端表已按 1 副本建好；
2. 先在 Doris 手工建表：

```sql
CREATE TABLE ods.orders (
  id BIGINT, customer VARCHAR(64), amount DECIMAL(12,2)
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ("replication_num" = "1");
```

## 4.3 跑通第一条同步

「任务」→ 新建 → 选源/目标 → 选表 → 保存为 v1 → 「启动」。

## 4.4 验证数据在动

1. 源库改一条数据；
2. 几秒后查目标：

```sql
SELECT * FROM ods.orders ORDER BY id;
```

3. 平台「任务详情」的**实时指标**卡：处理量在涨、CDC 延迟在正常范围，
   **Checkpoint 状态**显示「正常」。

> 若 Checkpoint 一直显示「未采集」或一直 0，见 5.4 排障。

---

# 第 5 章 日常运维

## 5.1 升级（推荐：不停数据的无缝升级）

在**旧包目录**里执行（因为 `.env` 在那里），指向新包：

```bash
cd /opt/dataark-offline-0.2.0-amd64          # 旧包目录

# ① 先看计划，不动任何东西
bash upgrade.sh --images /opt/dataark-offline-0.2.1-amd64 --dry-run

# ② 正式升级
bash upgrade.sh --images /opt/dataark-offline-0.2.1-amd64
```

它按这个顺序做（顺序不能颠倒）：

```
① 优雅停止每个运行中的作业，取回保存点
② 导入新镜像
②.5 停机备份元数据库（dataark-meta-pre-<新版本>-<时间戳>.tar.gz）
③ 替换 compose.yml（旧文件留 compose.yml.upgrade-backup）、更新 .env、重建容器
④ 等平台就绪
⑤ 从保存点逐个恢复作业
```

**为什么必须先停作业再换容器**：直接重建的话，正在跑的作业会被 Flink 判为 FAILED，
只能靠猜一个 checkpoint 去恢复；优雅停止会写出**完整保存点**并告诉我们路径。

**为什么升级要换 compose.yml**（2026-12-09 修）：脚本一直用**当前目录**的编排文件，
早期版本只改 `.env` 里的镜像 tag 就重建。于是新版本里对编排的改动会在"就地升级"时
**悄悄不生效**——0.3.0 正是这种版本（平台要补挂 checkpoint 卷、Flink 要加保留策略）。
现在升级会一并替换并打印 diff；回滚时连编排一起还原。

> ⚠️ **升级前必看** `--dry-run` 输出里的「运行中作业: N 个」。
> 如果那里是 `0 个`，但平台上明明有任务在跑，说明脚本读不到作业列表——
> 这时升级会跳过所有作业直接换镜像，数据会被中断且没有保存点。先别升级，报给开发方。

升级结束会打印恢复了几个、几个需要人工处理。验收看两点：

- 任务详情页「Checkpoint 状态」为**正常**，且「从检查点恢复」次数 ≥ 1
- Doris 数据量与升级前一致

### 安全保证（已实测）

| 场景 | 行为 |
|---|---|
| 作业取不到保存点 | **中止升级**，平台完全不改动（版本、`.env`、`compose.yml`、容器都不变） |
| 确认可以接受丢进度 | 加 `--force` 继续（需人工判断从哪个 checkpoint 重跑） |
| 升级中途失败（磁盘满等） | 进度记在 `.upgrade-state`，修好后**重跑会沿用已拿到的保存点**，不会重新开始 |
| 升级后发现问题 | `bash upgrade.sh --rollback` 回到升级前的版本（`.env` 与 `compose.yml` 都会还原） |
| 同一版本重打 | 会提示"新旧版本号相同"，确认后照常执行 |
| 元数据库备份失败 | 不中止，但会打印真实报错；**迁移不可逆**，建议手工备份后重跑 |

### 升级到 0.3.0 的额外核对

0.3.0 改了编排，升级后请**额外确认这三条真的生效**（不生效不会报错，只会"功能看着有、实际不工作"）：

```bash
# 先在旧包目录（有 .env 的地方）确认项目名，默认 dataark
PROJ=$(grep -E '^DATAARK_COMPOSE_PROJECT=' .env | cut -d= -f2); PROJ=${PROJ:-dataark}
SRV=$(docker ps --format '{{.Names}}' | grep -m1 'dataark-server')
JM=$(docker ps --format '{{.Names}}' | grep -m1 'flink-jobmanager')

# ① 平台是否挂上了 checkpoint 卷（0.3.0 新增；不挂则"从 checkpoint 恢复"必然失败）
docker inspect --format '{{range .Mounts}}{{.Destination}}{{"\n"}}{{end}}' "$SRV" | grep checkpoints
#   期望看到：/data/dataark/checkpoints

# ② Flink 是否带上了保留策略（否则作业一被取消，checkpoint 文件就被删）
docker exec "$JM" grep -E 'externalized-checkpoint-retention|num-retained' \
  /opt/flink/conf/flink-conf.yaml
#   期望看到：RETAIN_ON_CANCELLATION 与 3

# ③ 版本与提交是否对得上（0.3.0 起健康接口回显）
curl -s "http://127.0.0.1:$(grep -E '^DATAARK_COMPOSE_SERVER_PORT=' .env | cut -d= -f2 || echo 8081)/api/v1/health" \
  | grep -E '"version"|"commit"'
#   期望：version=0.3.0，commit 与 MANIFEST.txt 的「代码提交」一致
```

## 5.2 手工升级（没有 upgrade.sh 时的兜底）

```bash
tar -xf dataark-offline-0.2.1-amd64.tar
cd dataark-offline-0.2.1-amd64
cp /opt/dataark-offline-0.2.0-amd64/.env .     # 保住主密钥
bash install.sh
```

`.env` 已存在时不会覆盖主密钥和管理员密码。

> 这条路会**直接重建容器**，正在跑的作业会被判失败、只能从 checkpoint 恢复。
> 有实时同步在跑时，优先用 5.1。

## 5.3 备份

| 要备份什么 | 在哪 | 为什么 |
|---|---|---|
| `.env` | 交付包目录 | 主密钥丢了，已存的**数据源密码全部作废** |
| 元数据库 | 卷 `<项目>_dataark-data` | 任务、数据源、审计记录 |
| 保存点 | 卷 `<项目>_dataark-savepoints` | 需要从断点续跑时用 |

```bash
# 元数据库备份（不停服务）
docker run --rm -v <项目>_dataark-data:/d -v /backup:/b alpine \
  sh -c 'tar czf /b/dataark-meta-$(date +%F).tar.gz -C /d .'
```

## 5.4 排障速查

| 现象 | 先看 | 常见原因 |
|---|---|---|
| 页面打不开 | `bash smoke.sh` | web 容器没起；或端口没放行 |
| 页面能开、登录 502 | `docker logs <项目>-dataark-web-1` | 后端没就绪；等 30 秒或看 server 日志 |
| 保存数据源报 `MASTER_KEY_MISSING` | `grep MASTER_KEY .env` | `.env` 里主密钥为空 |
| 测试连接超时 | `.env` 的两个 PROBE 超时 | 跨网/高延迟，调大后 `bash install.sh` |
| 提交任务 409「引擎未配置」 | `grep ENGINE .env` | `.env` 缺引擎配置，或用了 `--no-cdc` 装 |
| 作业 RUNNING 但数据不动 | 源库 binlog、账号权限 | binlog 非 ROW；账号缺 REPLICATION 权限 |
| **checkpoint 一直是 0 / 显示「未采集」** | 下面「checkpoint 专项」 | 提交参数缺 checkpoint 配置；或目录权限不对 |
| **slot 空闲却报「集群内存余量不足」** | 2.3 末尾「内存余量下限」 | 「集群未分配内存」低于准入下限（默认 512 MiB，常在边界上）。调到 256 或调大 TM 内存 |
| 提交后一直排队，不报错 | 运维中心 → 准入策略 | 平台 slot 上限填了数字且已占满；留空=不限 |
| 想加并发但 slot 不够 | 2.3 | 改 `DATAARK_FLINK_TASK_SLOTS` 或加 TM；改完不用动平台配置 |
| 端口被占用 / 想换端口 | 2.4 | 改 `.env` 的三个 `*_PORT` 后 `bash install.sh`；别忘了放行防火墙 |
| 容器 `unhealthy` | `docker inspect --format '{{.State.Health}}' <容器>` | JM 探针探的是 8081；TM 关掉了探针 |

### checkpoint 专项

最容易误判成"平台坏了"的一条。checkpoint 目录写在集群配置里没错，
但**作业级 checkpoint 必须随提交参数下发**。`install.sh` 已把它写进
`DATAARK_ENGINE_CLIENT_OPTIONS`，先确认这行没被删：

```bash
grep CLIENT_OPTIONS .env
# 应包含 -Dexecution.checkpointing.interval=30s、-Dstate.checkpoints.dir=...
# 以及 -Dexecution.checkpointing.externalized-checkpoint-retention=RETAIN_ON_CANCELLATION
# （没有 retention 时，作业被取消后 checkpoint 文件会被删掉，平台记录的路径变成死路径）
```

缺了就补回，然后 `bash install.sh`（会重建容器，作业需重新提交）。

另一个常见原因：checkpoint 目录属主不对（Flink 以 `flink` 用户运行）。
镜像入口脚本已自动 `chown`，如果手工改过卷权限需自查：

```bash
docker exec <项目>-flink-jobmanager-1 ls -ld /data/dataark/checkpoints
# 属主应为 flink flink
```

### 取日志

```bash
docker logs <项目>-dataark-server-1   --tail 200
docker logs <项目>-dataark-web-1      --tail 100
docker logs <项目>-flink-jobmanager-1 --tail 200
docker logs <项目>-flink-taskmanager-1 --tail 200
```

项目名从 `.env` 取：`grep DATAARK_COMPOSE_PROJECT .env`。

---

# 附录 A 验证记录

交付包与现场安装的验证过程、已实测项与未验证边界，统一维护在
[DEVELOPMENT-PROGRESS.md 附录 B.2](DEVELOPMENT-PROGRESS.md)。
