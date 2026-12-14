# 载数方舟（DataArk）—— 跨网测试环境部署手册（C 方案）

> 面向第一次部署的同学：**照着抄命令就行**，每一步都写了「敲什么」「看到什么算成功」「失败怎么办」。
> 本手册描述的拓扑是：**MySQL 在一台机器、Doris 和平台在另一台机器**，也就是真实项目里最常见的跨网络场景。

最后更新：2026-12-01

---

## 0. 这个手册在做什么

绝大多数真实项目里，业务库（MySQL）和数仓（Doris）不可能在同一台机器上，中间隔着网段甚至机房。
所以要用这套环境回答一个问题：**跨网的时候，同步还准不准、快不快、断了能不能自己接上。**

```
┌────────────────────────────────┐              ┌──────────────────────────────────────┐
│  你的 Windows 本机              │              │  服务器  <server-ip>                  │
│  局域网地址 <dev-machine-ip>         │              │                                      │
│                                │              │   ┌───────────────────────────────┐  │
│  ┌──────────────────────────┐  │   跨网络     │   │ DataArk 平台（Docker）         │  │
│  │ MySQL 8.0（Docker 容器）  │  │  10.1 ⇄ 10.2 │   │  dataark-server  18099        │  │
│  │ 端口 13306               │◄─┼──────────────┼───┤  dataark-web     18098        │  │
│  │ 库 ark_demo / 表 orders  │  │              │   └───────────────┬───────────────┘  │
│  └──────────────────────────┘  │              │                   │ 本机回环          │
│        （源库 / 跨网）          │              │   ┌───────────────▼───────────────┐  │
└────────────────────────────────┘              │   │ Doris FE  9030（查询）/ 8030（写入）│
                                                │   └───────────────────────────────┘  │
                                                │        （目标库 / 同机）              │
                                                └──────────────────────────────────────┘
```

三个角色一句话记住：

| 角色 | 在哪 | 干什么 |
|---|---|---|
| **MySQL** | 你的本机 | 被同步的**源库**，跨网访问 |
| **平台** | 服务器 | 管理界面 + 调度同步（容器里跑） |
| **Doris** | 服务器 | 同步**落到的地方**，平台走本机网络访问它 |

---

## 1. 先认识几个名词

看到这些词别慌，先用大白话理解，细节后面自然就懂了：

| 名词 | 大白话 |
|---|---|
| **数据源** | 平台里登记的「一个数据库的地址+账号」，分成 MySQL 和 Doris 两种 |
| **同步任务** | 一条规则：「把 A 库的 orders 表，同步到 B 库的 orders 表」 |
| **历史补数** | 把**已经存在的旧数据**搬过去（批量，一次性） |
| **CDC** | 实时盯着源库的 binlog，有新变化就立刻同步过去（需要额外装 Flink） |
| **Flink** | 跑 CDC 的计算引擎，是**单独的软件**，平台只是调用它 |
| **容器 / Docker** | 把一个软件连同它的环境打包成一个「盒子」运行，删了不脏系统 |
| **FE / BE** | Doris 的两个角色：FE 管元数据和查询（9030 是查询口），BE 存数据（8030 是 FE 的 HTTP 口，用于写入） |

---

## 2. 开工前的准备清单

### 2.1 两台机器各要什么

| 机器 | 需要什么 | 怎么确认 |
|---|---|---|
| **你的本机** | Docker Desktop（已安装、**已启动**） | 托盘图标是绿的；`docker info` 有输出 |
| **你的本机** | 能拉取 5 个基础镜像（或它们已存在本地） | 见 5.2；国内网络可用 `--mirror` |
| **你的本机** | 一个能连到服务器的终端 | Git Bash（Windows 自带 OpenSSH 即可） |
| **服务器** | Docker + Docker Compose 插件 | `docker version`、`docker compose version` |
| **服务器** | 根分区剩余 ≥ 3 GB（导入镜像要解包）、`/data` 剩余 ≥ 1 GB | `df -h /`、`df -h /data` |
| **服务器** | ~~外网 / Maven Central~~ **不需要** | 服务器只 `docker load`，不联网、不编译 |

> 这是本方案的**核心优势**：服务器不需要外网、不需要 JDK/Maven/Node，也不会因为编译把 CPU 吃满。
> 构建只在你本机做一次。

### 2.2 端口一览（先扫一眼，避免撞车）

| 端口 | 在哪 | 用途 | 说明 |
|---|---|---|---|
| **13306** | 你的本机 | MySQL 对外端口 | 故意用 13306，避开本机可能已有的 3306 |
| **18098** | 服务器 | 平台页面（浏览器访问这个） | 默认 80/8080 已被服务器上别的服务占了 |
| **18099** | 服务器 | 平台后端 API（排查用） | |
| **9030** | 服务器 | Doris 查询口（MySQL 协议） | 平台填 `<server-ip>:9030` |
| **8030** | 服务器 | Doris FE HTTP（补数写入走这个） | 平台填 `<server-ip>:8030` |

### 2.3 三个必踩的坑（先看，省一小时）

> **坑 1：容器里的 `127.0.0.1` 不是服务器。**
> 平台跑在 Docker 容器里，容器内的 `127.0.0.1` 指容器自己。所以 Doris 地址**必须**填服务器的真实地址
> `<server-ip>`，填 `127.0.0.1` 一定连不上。

> **坑 2：目标表必须先手工建好，平台不会自动建表。**
> 这是刻意的安全设计（禁止未经批准自动建表）。另外这台 Doris **只有 1 个 BE**，
> 建表时若不写 `replication_num = 1`，会因为「副本数 3 找不到足够 BE」直接失败。

> **坑 3：没配 Flink 时，CDC「提交」返回 409 是正常的。**
> 本手册第 8 步的**历史补数不需要 Flink**，可以先完整验证跨网链路；
> 只有想测「实时增量」时才需要按第 9 步额外装 Flink。

> **坑 4：想看「数据转换（ETL）」界面，只改 `.env` 不够——还要确认 compose 透传。**
> ETL 入口由服务端能力清单决定：`GET /api/v1/etl/capabilities` 返回 **403 `ETL_DISABLED`** 时，
> 任务编辑弹窗里「表与字段映射」下的 **「数据转换（ETL）」开关整行不渲染**（这是刻意设计：
> 关闭时前端与旧版逐字节一致，不会出现"点了报错"的死入口）。
>
> 开启要**同时**满足两点，缺一个都还是 403：
> 1. `.env` 里 `DATAARK_ETL_ENABLED=true`；
> 2. `deploy/compose/compose.images.yml` 的 `environment:` 里有该变量的透传
>    （**2026-12-14 修**：历史上这份 compose 漏了 `DATAARK_ETL_ENABLED` 与 `DATAARK_ETL_L4_MODE`，
>    导致"按文档设了 true 却依然 403"，排查时容易误判成"新功能没部署"）。
>
> 改完只重建平台容器（web/flink 不用动）：
> ```bash
> cd /data/dataark/src
> docker compose --env-file .env -f deploy/compose/compose.images.yml --profile cdc \
>   up -d --no-deps --force-recreate dataark-server
> ```
> 判定成功的三条实证（缺一条就是没开成）：
> - 容器内 `DATAARK_ETL_ENABLED=true`；
> - 启动日志有 `ETL 已启用：L4 校验策略=required（DATAARK_ENGINE_FLINK_CDC_HOME=已配置）`；
> - `GET /api/v1/etl/capabilities` 返回 **200 且 `"enabled":true`**。
>
> 前端是**打开弹窗时**拉能力清单，所以开关开好后**重新打开一次任务编辑弹窗**即可，不必刷新页面。
> L4（编译校验）依赖 `DATAARK_ENGINE_FLINK_CDC_HOME`（`-cdc` 镜像里是 `/opt/flink-cdc`）；
> 若用精简镜像，L4 不可用而 `l4-mode=required` 时会拒绝保存 ETL 配置——那时要么换 `-cdc` 镜像，要么显式接受 `l4-mode=off`（仅开发环境）。

---

## 3. 五步总览

```
① 本机起 MySQL          ② 本机构建镜像并上传        ③ 上传部署文件 + 服务器部署
   源库就位                 产物 ~100 MB 的镜像包        服务器只 load 镜像、起容器
   （跨网的那一端）         （只做一次，可反复用）        （约 10 秒，不编译不联网）
                                                              │
                                                              ▼
                                        ④ 登录 → 配数据源 → 试连 PASS
                                                              │
                                                              ▼
                                        ⑤ 建任务 → 历史补数 → 核对数据
```

关键点：**服务器上完全不构建**。构建只发生在你的本机，服务器只负责导入镜像和起容器。

跑通 ①~⑤ 就能验证「跨网 + 历史补数」。若还要测「实时增量同步」，再额外做第 9 步（可选，需装 Flink）。

---

## 4. 第一步：在本机起 MySQL（跨网源库）

### 4.1 执行脚本

打开 **PowerShell**，在仓库根目录执行：

```powershell
cd D:\workspace\Github-project\DataArk
powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1
```

脚本会做完这些事（**不需要你手工敲 docker 命令**）：

1. 检查 Docker Desktop 是否已启动（没启动会直接提示你先去启动）；
2. 拉取 `mysql:8.0` 并在 `13306` 端口起一个容器，数据存在 `D:\dataark\mysql`；
3. 开启 binlog（`ROW` + `FULL`），CDC 和补数都依赖它；
4. 建演示库 `ark_demo`、演示表 `orders`（3 行数据）、CDC 账号 `ark_cdc` 并授权；
5. 打印连接信息（**主机 / 端口 / 库名 / 账号 / 密码**）。

> ⏱ 首次启动要初始化数据目录，在这类共享机器上可能慢到 **5~10 分钟**，脚本最多等 900 秒，
> 期间每 60 秒打印一次进度，**不要以为卡死了就 Ctrl+C**。

### 4.2 记下这四个值

脚本最后会打印成这个样子，把这几行抄到记事本：

```
主机 : <dev-machine-ip>          <- 必须是你本机在局域网的地址，不是 127.0.0.1
端口 : 13306
库名 : ark_demo
账号 : ark_cdc
密码 : Cdcxxxxxxxxxxxx     <- 每次生成都不一样，记下来
```

**这个 `<dev-machine-ip>` 是你机器的局域网地址，换网络会变**（换 Wi-Fi、插网线、VPN 都可能变）。
如果脚本打印的地址不是你预期的那个，用 `ipconfig` 看一眼哪个网卡能通服务器，然后按实际填。

**密码忘了不要紧**，脚本会把凭据写进文件，随时可查：

```powershell
# 方式一：直接看文件
Get-Content D:\dataark\dataark-mysql-credentials.txt

# 方式二：重新跑一次脚本（幂等，不会改密码，只会补齐初始化并再打印一遍）
powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1 -ShowCredentials
```

> 脚本是**幂等**的：容器已存在不会重建、密码不会变、表与账号缺了就补上。
> 早期版本在这里有个缺陷——容器已在运行就直接退出，导致看不到账号密码，
> 且如果上次初始化中途断了（比如 Ctrl+C），`orders` 表和 `ark_cdc` 账号会一直缺失。
> 现已修复：每次都会「等就绪 → 补初始化 → 验证账号能登录 → 打印凭据」。

### 4.3 在服务器上验证跨网链路（**先测通，再往下走**）

这一步是整个方案的地基。**不要跳过**，不通的话后面所有配置都是白费。

登录服务器：

```bash
ssh <ssh-user>@<server-ip>
```

先测端口通不通（把 IP 换成你本机的）：

```bash
timeout 5 bash -c 'cat < /dev/null > /dev/tcp/<dev-machine-ip>/13306' && echo "端口通" || echo "端口不通"
```

再测真的能登录（会提示输密码，输 `ark_cdc` 的密码）：

```bash
mysql -h<dev-machine-ip> -P13306 -uark_cdc -p -e "select version(), @@log_bin, @@binlog_format"
```

**成功的标志**（三样都对才行）：

```
+-----------+-----------+-----------------+
| version() | @@log_bin | @@binlog_format |
+-----------+-----------+-----------------+
| 8.0.xx    |         1 | ROW             |
+-----------+-----------+-----------------+
```

### 4.4 连不通怎么办

**最常见就一个原因：Windows 防火墙按「网络配置文件」拦截。**

实测踩到的完整过程（很有迷惑性）：

| 现象 | 说明 |
|---|---|
| 本机 `127.0.0.1:13306` 能连、`<dev-machine-ip>:13306` 本机也能连 | 说明 Docker 端口发布正常 |
| 服务器上 `mysql -h<dev-machine-ip> -P13306` 报 `ERROR 2003 ... (110)` | 110 = 连接超时，SYN 被丢 |
| 服务器上普通端口（非 Docker）却能连通 | 说明**网络路径没问题**，问题在本机防火墙 |
| 查防火墙：Docker 的放行规则只覆盖 `Public` 配置文件，而办公 Wi-Fi 是 `Private` | 这就是根因 |

查自己属于哪个配置文件：

```powershell
Get-NetConnectionProfile | Select-Object Name, InterfaceAlias, NetworkCategory
```

放行（**管理员** PowerShell，只做一次；把 `Private` 换成你实际的类别）：

```powershell
netsh advfirewall firewall add rule name="DataArk MySQL 13306" dir=in action=allow protocol=TCP localport=13306 profile=Private,Domain
```

`local-mysql.ps1` 会自动检测并尝试添加（有管理员权限时），没有再提示你手动执行。

其他可能：

| 现象 | 原因 | 处理 |
|---|---|---|
| 换了 Wi-Fi / 开了 VPN 后突然不通 | 本机 IP 变了 | 重新看 `ipconfig`，平台里的数据源改一下 |
| 两台机器根本不在一个网 | 需要网络策略放行 | 找网络管理员开通本机 → 服务器方向 |
| 端口通，但登录报 `Access denied` | 账号密码抄错 | 用 `-ShowCredentials` 看凭据文件里记录的值 |

**怎么确认到底通没通（比 ping 靠谱）**：`mysql` 服务端在 TCP 建连后**立刻**会发握手包，
所以能读到字节才算真的通：

```bash
# 在服务器上执行；有输出就说明链路和端口转发都正常
timeout 5 bash -c 'exec 3<>/dev/tcp/<dev-machine-ip>/13306; head -c 11 <&3' | od -c | head -2
```

---

## 5. 第二步：在本机构建镜像并上传

> 这一步**只在你本机做**（需要 Docker Desktop 已启动）。做完一次，服务器端就再也不用编译了。
> 代码有改动时重跑一次即可。
>
> **本机命令有两套写法**：下面凡出现 `bash xxx.sh`，PowerShell 用户都可以用同名 `.ps1`
> 替代，参数一一对应。两者行为完全一致，`.ps1` 只是帮你找到 Git Bash 并设好镜像源。

### 5.1 一条命令

先选你用的终端（**这一步最容易踩坑，看清再抄**）：

| 你的终端 | 用哪个命令 |
|---|---|
| **PowerShell**（Windows 默认，推荐） | `powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1` |
| **Git Bash** | `bash deploy/cross-net/build-images.sh` |

PowerShell 版本已经内置了「自动找 Git Bash + 默认阿里云 Maven 镜像」，
直接跑就行，不需要设任何环境变量：

```powershell
cd D:\workspace\Github-project\DataArk
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1
```

它会：

1. 检查 Docker Desktop 是否在运行；
2. 按 **linux/amd64** 构建两个镜像（`dataark/dataark-server:0.2.0`、`dataark/dataark-web:0.2.0`）；
3. 自检架构——如果误构建成 arm64 会**立刻报错**（服务器是 x86_64，跑不起来）；
4. `docker save` 打成约 **100 MB** 的镜像包（镜像层本身已压缩，gzip 收益极小，脚本会自动保留更小的那个）；
5. 上传到服务器 `/data/dataark/images/`，并**校验字节数一致**。

中途会提示输入服务器登录密码（**输入时屏幕不显示字符，是正常的**）。

构建耗时：首次约 **5~10 分钟**（要下 Maven/npm 依赖，已默认走阿里云镜像），之后有缓存会快很多。

### 5.2 **PowerShell 用户必读：两个会直接报错的写法**

这两种写法在 Linux/Git Bash 里是对的，在 PowerShell 里一定失败：

**错误写法 1：把环境变量写在命令前面**

```powershell
# ❌ PowerShell 不认这种 Linux 前缀赋值语法
DATAARK_MAVEN_MIRROR=https://maven.aliyun.com/repository/public bash deploy/cross-net/build-images.sh
```

报错长这样：

```
DATAARK_MAVEN_MIRROR=https://... : 术语 'DATAARK_MAVEN_MIRROR=https://...' 不会被识别为
cmdlet、函数、脚本文件或可执行程序的名称。
```

正确做法（用 5.1 的 `.ps1` 入口，它已经帮你设好了），或者显式设置：

```powershell
$env:DATAARK_MAVEN_MIRROR = "https://maven.aliyun.com/repository/public"
bash deploy/cross-net/build-images.sh
```

**错误写法 2：直接敲 `bash` 跑脚本**

```powershell
# ❌ PowerShell 里的 bash 指向 WSL，而 WSL 里通常没装 Linux 发行版
bash deploy/cross-net/build-images.sh
```

报错长这样：

```
wsl: 检测到 localhost 代理配置，但未镜像到 WSL。NAT 模式下的 WSL 不支持 localhost 代理。
<3>WSL (10 - Relay) ERROR: CreateProcessCommon:818: execvpe(/bin/bash) failed: No such file or directory
```

原因是 `bash` 解析到了 `C:\Windows\System32\bash.exe`（WSL 的入口），
而你的 WSL 里只有 `docker-desktop` 那个空壳发行版，没有 `/bin/bash`。

正确做法，二选一：

```powershell
# 方式 A（推荐）：用 .ps1 入口，自动找 Git Bash
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1

# 方式 B：显式指定 Git Bash 的完整路径
& "C:\Program Files\Git\bin\bash.exe" deploy/cross-net/build-images.sh
```

想彻底避免：开始菜单搜索 **Git Bash** 打开它，再在里面跑 `.sh` 脚本即可。

### 5.2.1 Maven 镜像源（默认已设好）

**实测**：本机直连 Maven 中央仓库约 **94 KB/s**，走阿里云约 **4.2 MB/s**（差 45 倍）。
首次构建要下约 200~300 MB 依赖，不走镜像可能卡到一小时以上。

`.ps1` 入口默认就用阿里云，不用管。若要换源或关掉：

```powershell
# 换源
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -MavenMirror https://repo.huaweicloud.com/repository/maven/

# 关掉（走官方中央仓库）
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -NoMavenMirror
```

Git Bash 下等价写法：`DATAARK_MAVEN_MIRROR= bash deploy/cross-net/build-images.sh`（置空即关闭）。

### 5.3 拉不到基础镜像怎么办
构建还需要这 5 个基础镜像，缺任何一个都会失败：

```
maven:3.9-eclipse-temurin-21    eclipse-temurin:21-jdk-alpine    alpine:3.21
node:22-alpine                  nginx:1.27-alpine
```

如果报 `dial tcp ... registry-1.docker.io:443: connectex`，加 `--mirror` 用镜像源预拉并重打标签：

```powershell
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -Mirror
```

> `--mirror`（Docker 基础镜像）和 `DATAARK_MAVEN_MIRROR`（Java 依赖）是**两件不同的事**，
> 国内网络通常两个都要设。

### 5.4 只构建、暂不上传

想在本地先验证构建结果、或要传到另一台服务器时：

```powershell
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -SaveOnly
# 产物：dist-images\dataark-images-0.2.0.tar.gz（若压缩无收益则是 .tar，同样可用）
```

之后手工上传（把 tag 换成实际版本）：

```bash
ssh <ssh-user>@<server-ip> "mkdir -p /data/dataark/images"
ls dist-images/    # 看清实际文件名（.tar 或 .tar.gz）
cat dist-images/dataark-images-0.2.0.tar* | ssh <ssh-user>@<server-ip> "cat > /data/dataark/images/dataark-images-0.2.0.tar"
```

### 5.5 顺便把部署文件也传上去

镜像之外，服务器还需要 compose 文件和部署脚本（很小，约 1.9 MB）：

```powershell
# PowerShell（推荐）
powershell -ExecutionPolicy Bypass -File deploy\cross-net\pack-upload.ps1
```

```bash
# 或者 Git Bash
bash deploy/cross-net/pack-upload.sh
```

它会排除 `node_modules`、`target`、`.git`、`.loop`、`dist-images`（镜像包由上一步单独传）
和本机 `.env`（含密钥，绝不能上传），解包到服务器 `/data/dataark/src`。实际只有约 **2 MB**。

> 为什么还要传源码：部署脚本、compose 文件都在仓库里。
> 服务器**不会**用它来编译——只是需要这几个文件。

### 5.6 手工方式（不用脚本）

```bash
docker build --platform linux/amd64 -f deploy/docker/server/Dockerfile -t dataark/dataark-server:0.2.0 .
docker build --platform linux/amd64 -f deploy/docker/web/Dockerfile    -t dataark/dataark-web:0.2.0 .
docker save -o images.tar dataark/dataark-server:0.2.0 dataark/dataark-web:0.2.0
gzip -1 images.tar
```

### 5.7 本次修复的两个 Dockerfile 缺陷（重要，改前请先看）

这两个缺陷是**实跑构建与启动时暴露的**，不修的话镜像要么构建不出来、要么起来就崩：

| 缺陷 | 现象 | 原因 | 修法 |
|---|---|---|---|
| 只复制了 `dataark-server` 模块 | `docker build` 直接失败：`Child module /workspace/backend/dataark-engine does not exist` | 父 pom 的 `<modules>` 声明了 engine / migrator，而 server 依赖它们 | 改为 `COPY backend/ backend/`（`target/` 由 `.dockerignore` 排除） |
| jlink 裁剪的运行时缺 `java.net.http` | 构建能成功，容器起来就崩：`ClassNotFoundException: java.net.http.HttpTimeoutException`，随后 `unhealthy` → `dependency failed to start` | `BackfillConfig` 创建 Doris Stream Load 客户端用到 `java.net.http` | `--add-modules` 里补上 `java.net.http` |

> 经验：这类 jlink 缺模块的问题**构建期发现不了**，必须真的把容器跑起来看日志。
> 以后新增依赖（HTTP 客户端、压缩、加密算法等）都可能触发，出现 `NoClassDefFoundError`
> 或 `ClassNotFoundException` 时先怀疑 jlink 模块清单，见 `docs/ADR/ADR-0005`。


---

## 6. 第三步：在服务器上部署（不编译，只导入镜像）

### 6.1 先体检（不改动任何东西）

```bash
ssh <ssh-user>@<server-ip>
cd /data/dataark/src
bash deploy/cross-net/deploy-platform.sh check
```

它会检查 6 项：Docker 是否可用、部署文件是否就位、端口 18098/18099 是否空闲、
磁盘够不够（根分区 ≥3 GB、`/data` ≥1 GB）、内存够不够、**镜像或镜像包是否存在**。

全部通过才会打印「体检通过」；有问题会明确告诉你是哪一项、怎么修。
注意：**它不检查外网**——服务器不需要外网。

### 6.2 开始部署

```bash
bash deploy/cross-net/deploy-platform.sh up
```

这步会做（**全程约 10 秒到 1 分钟，不编译**）：

1. 生成 `.env`（自动生成主密钥 BASE64 32 字节、初始管理员密码）；
2. **收敛 JVM 内存上限为 1 GB**——因为这台机器**没有 swap**，参数若按宿主机 62 GB 去算，
   一旦吃满会直接把整机 OOM，波及其他 31 个业务容器；
3. `docker load` 导入第 5 步上传的镜像包（约 10~60 秒；镜像已存在则自动跳过）；
4. `compose up -d --no-build` 启动两个容器，等后端健康检查通过；
5. 打印访问地址和下一步提示。

> 服务器上不会出现 Maven/npm 编译过程。如果看到 `Building` 字样，说明用错了 compose 文件。

### 6.3 看懂部署输出

成功时会看到这样一段：

```
================ 部署完成 ================
页面入口 : http://<server-ip>:18098        <- 用这个访问
后端探活 : http://<server-ip>:18099/api/v1/health
管理员   : admin
初始密码 : grep '^DATAARK_ADMIN_PASSWORD=' /data/dataark/src/.env
配置文件 : /data/dataark/src/.env  （权限 600，含主密钥，勿外传）
镜像     : dataark/dataark-server:0.2.0
           dataark/dataark-web:0.2.0
...
```

> ⚠️ 如果脚本打印的是 `172.17.x` / `172.24.x` 这类地址，**不要用**——那是 docker 网桥，外部访问不到。
> 用服务器业务网卡地址（本环境 `<server-ip>`）。脚本会同时打印「候选地址」供替换。
> 新版本已改为优先取默认路由出口 IP，不会再选错。

### 6.4 打开页面登录

1. 浏览器打开 **http://<server-ip>:18098**；
2. 账号 `admin`，密码用这条命令取出来：

```bash
grep '^DATAARK_ADMIN_PASSWORD=' /data/dataark/src/.env
```

3. 登录后**建议立刻改密码**（右上角账号 / 安全设置）。

> 服务器本身没有主机防火墙（`iptables` 的 `INPUT` 策略是 `ACCEPT`），端口一经发布就能访问。
> 如果浏览器打不开，先确认是不是你所在网段的**上游网络策略/安全组**没放行 18098。

### 6.5 日常运维命令（记住这几条就够）

```bash
cd /data/dataark/src
bash deploy/cross-net/deploy-platform.sh status    # 看容器状态 + 后端探活
bash deploy/cross-net/deploy-platform.sh logs      # 跟随后端日志（Ctrl+C 退出）
bash deploy/cross-net/deploy-platform.sh load      # 只导入镜像包，不启动容器
bash deploy/cross-net/deploy-platform.sh down      # 停止（数据保留，随时再 up）
bash deploy/cross-net/deploy-platform.sh destroy   # 停止并删除数据（数据源配置会丢，需输入 yes 确认）
bash deploy/cross-net/deploy-platform.sh up        # 更新部署（复用原主密钥；镜像已存在会跳过导入）
```

**代码更新后重新发布的完整动作**（三步，全程不编译服务器上的任何东西）：

```powershell
# 本机（PowerShell）：重新构建并上传镜像（同名 tag 会覆盖服务器上的镜像包）
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1

# 本机（PowerShell）：部署文件有改动时再传一次
powershell -ExecutionPolicy Bypass -File deploy\cross-net\pack-upload.ps1
```

```bash
# 服务器（Linux）：重新部署
cd /data/dataark/src && bash deploy/cross-net/deploy-platform.sh up
```

`up` 会自动判断要不要导入：镜像包没变就跳过（秒级），包变了（重新构建过）就重新导入。
判断依据是镜像包的大小与修改时间，记录在 `/data/dataark/images/.loaded-<tag>`。

> 想让版本更清晰，可以每次发布换一个 tag：
> `powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -Tag 0.2.1`，服务器上
> `DATAARK_TAG=0.2.1 bash deploy/cross-net/deploy-platform.sh up`。
> 旧镜像会留在本地，需要时 `docker rmi` 清掉即可。

---

## 7. 第四步：配置两个数据源

登录后左侧进入 **「数据源」**，点 **「新建数据源」**。要建**两个**。

### 7.1 第一个：MySQL（跨网的那个）

| 字段 | 填什么 | 说明 |
|---|---|---|
| 名称 | `跨网MySQL-本机` | 随便起，能认出来就行 |
| 类型 | **MySQL** | |
| 主机 | `<dev-machine-ip>` | **你本机 IP**，不是 127.0.0.1 |
| JDBC 端口 | `13306` | |
| 库名 | `ark_demo` | |
| 账号 / 密码 | `ark_cdc` / 第 4.2 步记下的密码 | |
| 备注 | 可选 | |

### 7.2 第二个：Doris（和平台同机的那个）

| 字段 | 填什么 | 说明 |
|---|---|---|
| 名称 | `本机Doris` | |
| 类型 | **Doris** | 选 Doris 后会出现「FE HTTP 端口」 |
| 主机 | `<server-ip>` | **千万不要填 127.0.0.1**（见 2.3 坑 1） |
| JDBC 端口 | `9030` | 查询口 |
| FE HTTP 端口 | `8030` | 写入（Stream Load）走这个 |
| 库名 | 先留空或填 `ark_demo` | 目标库建好后可回来改 |
| 账号 / 密码 | `root` / 你手上的 Doris 密码 | 测试阶段可用 root；长期建议让 DBA 建受限账号 |

### 7.3 判读「测试」结果

保存后点该数据源的 **「测试」**：

| 结果 | 含义 |
|---|---|
| **PASS / 全部步骤通过** | 网络、账号、权限都没问题，可以往下走 |
| `connect timed out` | 网络不通或防火墙拦了（回到 4.4） |
| `Access denied` | 账号/密码/授权来源不对 |
| Doris 某一步失败、其他通过 | 一般是缺 `LOAD` 权限，或 FE HTTP 端口填错 |

### 7.4 跨网时把探测超时调大（重要）

默认连接超时只有 **3 秒**，跨网抖动时明明能通却会判成失败。改 `.env`：

```bash
cd /data/dataark/src
# 把连接超时从 3000 调到 8000（读取超时同理可调到 15000）
sed -i 's/^DATAARK_PROBE_CONNECT_TIMEOUT_MS=.*/DATAARK_PROBE_CONNECT_TIMEOUT_MS=8000/' .env
sed -i 's/^DATAARK_PROBE_READ_TIMEOUT_MS=.*/DATAARK_PROBE_READ_TIMEOUT_MS=15000/' .env
bash deploy/cross-net/deploy-platform.sh up      # 让配置生效
```

---

## 8. 第五步：跑一次数据同步（历史补数，**不需要 Flink**）

这一步就能验证「跨网能不能把数据搬过去」，并且不受 Flink 影响。

### 8.1 先在 Doris 建好目标库和表

平台的规矩是**不自动建表**，所以先手工建（在服务器上执行，用 Doris 账号）：

```bash
mysql -h127.0.0.1 -P9030 -uroot -p
```

```sql
CREATE DATABASE IF NOT EXISTS ark_demo;
USE ark_demo;

CREATE TABLE IF NOT EXISTS orders (
  id          BIGINT       NOT NULL COMMENT '订单ID',
  customer    VARCHAR(64)  NOT NULL COMMENT '客户',
  amount      DECIMAL(12,2) NOT NULL COMMENT '金额',
  created_at  DATETIME     NOT NULL COMMENT '创建时间'
)
UNIQUE KEY(id)
DISTRIBUTED BY HASH(id) BUCKETS 4
PROPERTIES (
  "replication_num" = "1"        -- 必须写！这台只有 1 个 BE，默认 3 副本会建表失败
);

SHOW TABLES;
```

> 字段类型要和 MySQL 侧对得上：`BIGINT / VARCHAR / DECIMAL / DATETIME`。
> `UNIQUE KEY` 是 Doris 做「按主键覆盖」的方式，同步场景最常用。

### 8.2 建同步任务

左侧进入 **「同步任务」** → **「新建任务」**，按表格填：

| 字段 | 填什么 |
|---|---|
| 任务名称 | `跨网-orders` |
| 源数据源 | 第 7.1 步的 MySQL |
| 目标数据源 | 第 7.2 步的 Doris |
| 同步表 | `orders` |
| 字段映射 | 源字段与目标字段同名映射（`id→id`、`customer→customer`…） |
| 并行度 | 先用 `1`，稳了再调 |
| server-id | 可留空（CDC 才真正用到） |
| sequence 列 | 留空 |

保存后，任务会进入「版本化」管理，列表里能看到「源 → 目标 / 表字段 / 版本」。

### 8.3 发起历史补数

进入任务详情 → **「补数」**：

| 字段 | 建议值 | 说明 |
|---|---|---|
| 分片方式 | **KEY** | 按主键切分片，最稳 |
| 分片列 | `id` | |
| 分片数 | `1`（先跑通）/ 数据多时 `4` | |
| 区间 | 起始 `1`、结束 `100000` | 覆盖你的主键范围 |
| 同步表 | `orders` | |

创建后点 **「开始」**，然后看分片明细：每个分片的状态从 `PENDING → RUNNING → SUCCEEDED`。

### 8.4 核对数据（**别只看总数**）

真正的核对要分三件事：**数量、缺失键、多余键、字段差异**。

```sql
-- 在 Doris 里
SELECT COUNT(*), MIN(id), MAX(id), SUM(amount) FROM ark_demo.orders;
```

```bash
# 在 MySQL 侧（本机 PowerShell 里）
docker exec -e MYSQL_PWD=你的root密码 dataark-local-mysql \
  mysql -uroot -N -e "SELECT COUNT(*), MIN(id), MAX(id), SUM(amount) FROM ark_demo.orders"
```

| 情况 | 说明 |
|---|---|
| 数量、极值、求和都一致 | ✅ 基本正确 |
| 数量一致但求和不同 | 字段被截断或类型不匹配（重点查 DECIMAL 精度） |
| 数量少 | 有分片失败，或分片区间没覆盖全 |
| 数量多 | 目标表里有旧数据（先 `TRUNCATE` 再测） |

### 8.5 制造变更再跑一次

跨网测试要有意义，得制造点真实变化：

```sql
-- MySQL 侧（本机）新增/修改/删除
INSERT INTO orders VALUES (4, 'dave', 40.00, NOW());
UPDATE orders SET amount = 99.99 WHERE id = 1;
DELETE FROM orders WHERE id = 2;
```

然后重新发起补数（或先 `TRUNCATE ark_demo.orders` 再全量补一次），再按 8.4 核对。
**这才是能拿出去说的证据**：跨网环境下，增删改都最终一致。

---

## 9. 第六步（进阶）：CDC 实时同步（Flink + CDC 也走镜像）

> **没有这一步，前面 8 步也完全可用。** 只有想验证「源库一改，几秒内 Doris 就有」时才做。

### 9.1 和前一步的区别：Flink 不装在线上了

历史补数是平台进程里直接用 JDBC 读、用 Stream Load 写，**不需要 Flink**。
CDC 实时同步则要真的跑一个 Flink 作业，所以需要 Flink 运行时 + Flink CDC CLI。

早期版本让你「在服务器上下载 Flink 1.20.1 与 CDC 3.7.0」——这不合适：
服务器往往没有外网，而且 Flink 包 450MB、CDC 包 84MB，下载慢还容易半途失败。
**现在改成和平台一样：本机把 Flink + CDC 打进镜像 → 传上去 → 服务器只 load。**

实现方式（`deploy/docker/server/Dockerfile.engine`）：

| 组成 | 从哪来 |
|---|---|
| JDK 21 | `eclipse-temurin:21-jre`（带 bash，标准 JRE，非 jlink 裁剪） |
| Flink 1.20.1 | 多阶段从官方镜像 `flink:1.20.1-scala_2.12-java17` 拷 `/opt/flink`，**不联网下载** |
| Flink CDC 3.7.0 | 本机已有的发行版目录（含 mysql/doris connector 与 JDBC 驱动） |

一个镜像扮演两个角色（入口 `entrypoint-engine.sh` 分派）：

```
dataark/dataark-server:0.2.0-cdc  jobmanager   → Flink JobManager
dataark/dataark-server:0.2.0-cdc  taskmanager  → Flink TaskManager
dataark/dataark-server:0.2.0-cdc  （无参数）    → 平台服务 java -jar
dataark/dataark-server:0.2.0-cdc  sh           → 进容器排障
```

> Flink 集群与平台**用同一个镜像**，所以只要传一个包，服务器上不需要另外准备 Flink 发行版。

### 9.2 本机构建带引擎的镜像

```powershell
# PowerShell（推荐）
powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -WithCdc
```

```bash
# Git Bash
bash deploy/cross-net/build-images.sh --with-cdc
```

它会多产出一个 `dataark/dataark-server:0.2.0-cdc`（约 700MB），最终镜像包从 ~100MB 涨到 **~790MB**。

CDC 发行版从本机已有目录取，找不到时用 `DATAARK_CDC_DIST` 指定：

```bash
DATAARK_CDC_DIST=/d/opt/dataark-tools/flink-cdc-3.7.0-1.20 bash deploy/cross-net/build-images.sh --with-cdc
```

### 9.3 服务器上部署（镜像里已含 Flink，无需下载）

```bash
cd /data/dataark/src
bash deploy/cross-net/deploy-platform.sh up --cdc
```

`--cdc` 会自动做四件事：

1. 把平台镜像切到 `dataark-server:0.2.0-cdc`；
2. 往 `.env` 写入引擎路径（**容器内路径**，不是宿主机路径）：
   - `DATAARK_ENGINE_FLINK_HOME=/opt/flink`
   - `DATAARK_ENGINE_FLINK_CDC_HOME=/opt/flink-cdc`
   - `DATAARK_ENGINE_FLINK_REST_URL=http://flink-jobmanager:8081`
   - `DATAARK_ENGINE_JARS=/opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar`
   - `DATAARK_ENGINE_CLIENT_OPTIONS=-Drest.address=flink-jobmanager,-Djobmanager.rpc.address=flink-jobmanager`
     以及（首次写入时自动追加）checkpoint 相关参数：
     `-Dexecution.checkpointing.interval=30s`、`-Dstate.checkpoints.dir=file:///data/dataark/checkpoints`、
     `-Dexecution.checkpointing.externalized-checkpoint-retention=RETAIN_ON_CANCELLATION`
   - `DATAARK_ENGINE_SAVEPOINT_DIRECTORY=file:///data/dataark/savepoints`
3. 带 `--profile cdc` 启动，于是额外拉起 `flink-jobmanager` 与 `flink-taskmanager`；
4. 三个容器共享 `dataark-savepoints` **与 `dataark-checkpoints`** 两个卷：保存点/checkpoint 都是
   JobManager 写的，平台要能读到——**不挂 checkpoints 卷时从 checkpoint 恢复会直接失败**
   （`FileNotFoundException: Cannot find checkpoint or savepoint file/directory`，2026-12-08 实测，
   见 `RUNBOOK` §10.12）。

> `state.checkpoints.num-retained: 3` 只在 `deploy/compose/compose.images.yml` 的 `FLINK_PROPERTIES`
> 里生效——实测用 `-D` 传给 `flink-cdc.sh` **不生效**。若现场用的是**自建 Flink 集群**，
> 需要在它的 `flink-conf.yaml` 里加这一项（以及 retention），否则 checkpoint 只保留最新 1 个，
> 平台记录的路径可能已被顶掉。

验证引擎是否就绪：

```bash
curl -s http://127.0.0.1:18099/api/v1/health | head -c 200
docker ps --filter name=dataark-crossnet --format '{{.Names}}|{{.Status}}'
curl -s http://127.0.0.1:18081/overview | head -c 300   # Flink Web UI（也可浏览器打开）
```

> 端口 18081 是 Flink Web UI 的映射，可用 `DATAARK_COMPOSE_FLINK_UI_PORT` 改。

### 9.4 提交 CDC 任务

平台里「任务 → 新建」，源选跨网 MySQL、目标选 Doris，表填 `orders`，保存后点「提交」。

预期结果：返回 jobId，Flink UI 里出现 `RUNNING` 作业；源库改动几秒内落到 Doris。

**本次实测（2026-12-02，用这套镜像）**：

```
Pipeline has been submitted to cluster.
Job ID: 20e95e9dc23e2b7df4597b3cfdaa487f
state: RUNNING（2 个 task 全在跑）

随后在源库执行：
  UPDATE orders SET amount=99.99 WHERE id=1;   → Doris 变 99.99 ✅
  DELETE FROM orders WHERE id=2;               → Doris 里 id=2 消失 ✅
```

**这正好补上补数的短板**：第 8 步的历史补数**不会删除**目标端多出来的行，
而 CDC 走 binlog 的 `DELETE` 事件，能正确同步删除。两条链路的分工是：

| 场景 | 用哪个 |
|---|---|
| 存量数据搬迁 | 历史补数（快、不依赖 Flink） |
| 增量与**删除** | CDC（依赖 Flink） |

### 9.5 停掉 CDC 相关容器

```bash
# 停整套（含 Flink 集群）
bash deploy/cross-net/deploy-platform.sh down --cdc

# 只想回退到"不带 CDC"的精简部署
bash deploy/cross-net/deploy-platform.sh up          # 不带 --cdc，镜像切回精简版
```

### 9.6 CDC 的版本与参数红线

| 项 | 必须 | 不遵守的后果 |
|---|---|---|
| MySQL 版本 | 8.0.x 或 8.4.x | 8.4.5 已实测可跑 CDC（见 ADR-0056）；真正要盯的是 `log_bin` / `binlog_row_image` 与 `server-time-zone` |
| MySQL 参数 | `log-bin` / `binlog-format=ROW` / `binlog-row-image=FULL` / `server-id` | 只能全量、拿不到增量 |
| MySQL 账号 | `SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT` | 读不到 binlog 位点（脚本已授权） |
| `server-time-zone` | 等于**源库**时区（我们的容器是 `+00:00`，填 `UTC`） | 时区不一致 CDC 直接拒绝 |
| 提交方式 | 远程提交（`-t remote`） | 用 mini-cluster 会让 Doris 连接器类重复加载 |
| Flink 集群与 JDK | 镜像内 JDK21 跑平台、集群由同一镜像的官方入口启动 | 自造 `flink-conf.yaml` 会让 `config.yaml` 的内存默认值失效（实测报 `jobmanager.memory.process.size` 未配置） |

---

## 10. 跨网环境该重点观察什么

这才是这次测试的真正产出。建议边测边记下来：

| 指标 | 怎么测 | 关注点 |
|---|---|---|
| **单次往返延迟** | 服务器上 `time mysql -h<dev-machine-ip> -P13306 -uark_cdc -p -e "select 1"` | 基线值；>100 ms 说明链路绕远 |
| **批量吞吐** | 补数时看「分片明细」里的读取/写入行数与耗时 | 跨网带宽是否成为瓶颈 |
| **断网重连** | 测试中途 `local-mysql.ps1 -Stop`，再启动 | 任务应报错可重试，**不能假成功** |
| **空闲断连** | 静置 10 分钟后再操作 | 中间防火墙可能掐掉空闲连接（需心跳或重连） |
| **大字段/大事务** | 塞 1 万行或含 TEXT 的表 | 看是否超时、是否截断 |
| **时区** | 两端比对 `SELECT NOW()` | 差 8 小时就是时区没配 |

> 汇报时的正确说法：**「跨网 + 单 BE + 共享主机」下的实测值**，
> 不要直接当成生产承诺——生产通常是 3 BE、独立主机、专线。

---

## 11. 排错表

| 现象 | 最可能的原因 | 处理 |
|---|---|---|
| 浏览器打不开，但服务其实正常 | **脚本打印的 IP 不对**：`hostname -I` 第一个可能是 docker 网桥（如 `172.24.0.1`） | 改用服务器业务网卡地址（本环境是 `http://<server-ip>:18098/`）。新脚本已改为优先取默认路由出口 IP，并额外打印「候选地址」 |
| 浏览器打不开 18098 | 端口没起来 / 网络策略 | 服务器上 `docker ps`，再 `bash deploy/cross-net/deploy-platform.sh status` |
| 页面能开，登录报错 | 密码取错 | `grep DATAARK_ADMIN_PASSWORD /data/dataark/src/.env` |
| 保存数据源报 `MASTER_KEY_MISSING` | `.env` 丢了或没被读到 | 必须用 `deploy-platform.sh`（它会 `--env-file`）；不要直接 `docker compose` |
| 数据源测试 `connect timed out` | 跨网不通 / 防火墙 | 回到 4.3、4.4 先测通 |
| Doris 建表报副本不足 | 单 BE，没写 `replication_num` | 建表加 `"replication_num" = "1"` |
| 补数报表不存在 | 没先建目标表 | 按 8.1 建表（平台不自动建） |
| CDC 提交 409「引擎未配置」 | 没装/没配 Flink | 属预期；要测实时就做第 9 步 |
| CDC 提交 409「已有活跃运行」 | 上一次运行没收敛 | 先 stop/cancel，再刷新状态 |
| CDC 报 `server-id 冲突` | 两个任务用了同一区间 | 任务里显式指定不同 `serverId` |
| **本机构建失败**：`Child module ... does not exist` | Dockerfile 没复制 engine/migrator 模块 | 本次已修复（改为 `COPY backend/ backend/`）；改 Dockerfile 时别只拷单模块 |
| **本机构建失败**：`dial tcp ... registry-1.docker.io` | 拉不到基础镜像 | `build-images.ps1 -Mirror`（Git Bash：`build-images.sh --mirror`） |
| **本机构建失败**：`no space left on device` | Docker 磁盘满 | `docker builder prune -f` + `docker image prune -f` |
| 服务器 `up` 报 `pull access denied` / `not found` | 镜像 tag 不一致，compose 去联网拉取 | 核对 `.env` 的 `DATAARK_TAG` 与构建时一致（`docker images | grep dataark`） |
| 服务器 `up` 报「找不到 .env.example」 | 上传时把 `.env.example` 一起排除了（旧版 `--exclude='./.env.*'` 会误伤） | 新脚本已修：排除项改为精确匹配 `.env` / `.env.local` / `.env.*.local`；且 `deploy-platform.sh` 在缺失时用内置模板兜底，不会再卡住 |
| 服务器 `up` 报找不到镜像包 | 镜像没上传 | 本机重跑 `build-images.sh`，或用 5.3 的手工上传命令 |
| 服务器执行脚本报 `$'\r': command not found` | 脚本被 Windows 改成了 CRLF | `sed -i 's/\r$//' deploy/cross-net/*.sh` |
| 容器反复重启 | 内存不足（无 swap） | `docker logs dataark-crossnet-dataark-server-1`，必要时降 `-Xmx` |

---

## 12. 停止与清理（测完请务必做）

```bash
# 1) 平台：停止（保留数据）或彻底清理（删数据卷）
cd /data/dataark/src
bash deploy/cross-net/deploy-platform.sh down
bash deploy/cross-net/deploy-platform.sh destroy     # 需要输入 yes

# 2) Doris 侧的测试库（务必确认是自建测试库再执行！）
mysql -h127.0.0.1 -P9030 -uroot -p -e "DROP DATABASE IF EXISTS ark_demo"

# 3) 本机 MySQL 容器
#    PowerShell:
powershell -File deploy\cross-net\local-mysql.ps1 -Stop

# 4) 本机构建产物（约 98 MB，已被 .gitignore 忽略，但会占磁盘）
rm -rf dist-images/

# 5) 服务器上的镜像（可选，删了下次要重新导入）
docker rmi dataark/dataark-server:0.2.0 dataark/dataark-web:0.2.0
```

> **红线**：`DROP` 前必须确认库名是本次自建的 `ark_demo`。
> 这台 Doris 上有 60 个业务库在用，误删别人的库是不可挽回的事故。

---

## 13. 验证记录

本手册的验证过程与结论（含已实测、未验证边界）统一维护在
[DEVELOPMENT-PROGRESS.md 附录 B.1](DEVELOPMENT-PROGRESS.md)。
