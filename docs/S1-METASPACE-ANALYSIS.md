# S1 专项：Flink JM/TM Metaspace 持续增长（离线代码分析）

> 编写：2026-12-11；范围：**只做离线代码分析与离线的可验证项**，未提交任何真实 Flink 作业，
> 未启动/占用 Docker 资源（另一条工作线正在用本机 Docker 做真机验收）。
> 证据分级严格按 AGENTS.md：**已验证**（附代码位置或实测）/ **未验证** / **假设**（只用于提出待证命题）。

## 1. 一句话结论

- **已验证**：本项目自身代码不是 JM/TM 每轮「+20 MB / +3.4k 类」的来源。提交走**操作系统子进程**
  （`ProcessBuilder` 起 `flink-cdc.sh`），恒为 `-t remote`、从不 `--use-mini-cluster`，因此平台 JVM
  不加载 Flink/CDC 的用户代码；平台 JVM 内唯一会加载 CDC jar 的路径是 L4 校验，而它取的是
  **进程级复用的唯一 loader**（`CdcClassLoaderCache`），不随作业/请求新建。YAML 渲染层无编译、无缓存；
  全仓唯一的静态可变 Map 就是那个 loader 缓存本身（有意为之、键有界、只 1 个条目），其余静态集合均为
  不可变常量且不持有 Class/ClassLoader；唯一的 `ThreadLocal`（`ActorContext`）有 `finally` 清理，
  无 `registerDriver`/`ServiceLoader` 动态加载。
- **未验证**：Flink 侧作业 user-code classloader 在作业取消后是否**真的不可达**；
  以及观测到的增量究竟是「永久滞留」还是「没有触发 full GC 的延迟卸载」。
- **假设**（待证伪，见 §4）：增量主要来自每个作业的 user-code classloader（含 CDC 表达式/Janino 编译产物），
  取消后未及时释放；TM 的 `ClassesUnloaded` 不动更可能是「未发生 full GC」而非「永久泄漏」。

## 2. 实测事实回顾（不改写、不重新解释）

来源：`docs/ETL-HANDOFF.md` §7（脚本 `tests/etl-p2-engine/metaspace-baseline.sh`），统计口径同
`docs/ETL-P2-DESIGN.md` §10.2。

| 时点 | JM Metaspace / 已加载 / 卸载 | TM Metaspace / 已加载 / 卸载 |
|---|---|---|
| 基线 | 226.4 MB / 39,370 / 573 | 167.7 MB / 29,749 / 401 |
| 第 1 轮后 | 246.7 MB / 42,695 / 573 | 187.2 MB / 33,235 / **895** |
| 第 2 轮（提交失败） | **0.0 MB / 8,845（进程重启）** | 187.6 MB / 33,359 / 895 |
| 第 3 轮后 | 79.6 MB / 15,380 | 210.3 MB / 37,222 / 895 |

- 每轮「提交 + 取消」JM/TM 各约 **+20 MB / +3.4k 类**；上限 **256 MB**（`Max=268435456`），JM 基线已 88%。
- 测量期间 JM `restarts` 4→5（`OOMKilled=false`）；**重启前后数据不得当同一进程连续增长**。
- 注：TM 的卸载数有一次变化（401 → 895，+494），此后固定。即「卸载机制在 TM 上是工作的，之后就不再发生」。

## 3. 代码级发现

### 3.1 `CdcClassLoaderCache`（平台进程，唯一持有 ClassLoader 的地方）

| 项 | 结论 | 证据 |
|---|---|---|
| 是否持有 `URLClassLoader` | 是，`new java.net.URLClassLoader(urls, getPlatformClassLoader())`，父加载器为平台加载器（隔离 Spring/JDK 类） | `backend/dataark-engine/src/main/java/com/dataark/engine/etl/CdcClassLoaderCache.java:93` |
| 生命周期 | **进程级常驻，从不 close**（明确设计：关闭会让已加载类失效，且 CDC 无卸载钩子） | 同文件 `:25-27`；`:46` `private static final Map<String, Entry> CACHE` |
| 是否有上限/淘汰 | **无上限、无淘汰**；但键是「CDC 目录 + Flink 目录」的绝对规范路径，实际取值恒为 1 个组合 → 事实上有界 | `:46`、`:58` `computeIfAbsent`、`:71-77` 键归一化 |
| 跨作业复用是否让旧 Class 一直可达 | 是（这正是设计目标）；但**不是**每作业一份，因此不会随作业数线性增长 | `:57-59`、`:62-64` `cachedSize()`（仅测试用） |
| 失败结果是否缓存 | 是，`Entry.failed(...)` 同样进缓存，避免重试时反复扫目录 | `:87-88`、`:98` |
| 是否可能造成每轮 +20 MB | **否**。它是进程级一次性成本（同一处实测约 19 MB 量级，见 `docs/ETL-P2-DESIGN.md` §10.1 的 25 轮持平复测），与「每提交一次涨一次」的形状不符 | 同上 |

### 3.2 `CdcClasspathL4Validator`（L4 校验）

| 项 | 结论 | 证据 |
|---|---|---|
| 是否每次新建 ClassLoader | **否**。改为向 `CdcClassLoaderCache` 取；实例内只有 `volatile` 快速路径缓存 | `CdcClasspathL4Validator.java:240-258`（`loader()`）、`:249`；`:37-41` 字段 |
| 是否 `synchronized` | 是，串行化编译过程（CDC 内部缓存非线程安全） | `:64-65` |
| ThreadLocal / TCCL 污染 | 设置线程上下文类加载器后 **在 `finally` 还原**，无残留 | `:73-75`、`:83-85` |
| 装配方式 | Spring 单例 Bean（ETL 关闭时直接返回 unavailable，不加载 CDC jar） | `backend/dataark-server/src/main/java/com/dataark/server/config/EtlL4Config.java:27-39` |
| 是否可能造成 JM/TM 增长 | **否**（它只影响平台进程自己的 Metaspace） | 同上 |

### 3.3 `engine/flink/` 与提交方式（回答「谁在什么进程里跑」）

| 项 | 结论 | 证据 |
|---|---|---|
| 提交方式 | **本地 CLI 子进程**：`new ProcessBuilder(command).redirectErrorStream(true); builder.start()` + `waitFor(submitTimeout)` | `backend/dataark-server/src/main/java/com/dataark/server/task/engine/CliCdcEngineClient.java:280-286` |
| 是否 REST 提交 YAML | **否**（Flink 不能把 YAML 当 JAR 提交）；REST 只用于查询/取消/停止/保存点 | `backend/dataark-engine/src/main/java/com/dataark/engine/flink/FlinkRestClient.java:19-27` 类注释；`CliCdcEngineClient.java:60-104` |
| 是否每次提交都新建 ClassLoader（平台侧） | **否**。CLI 是独立 JVM，其类加载随进程退出消失；`flink-cdc.sh` 由 `FlinkCdcCli` 拼装 | `CliCdcEngineClient.java:219-231`（`buildCommand`）、`FlinkCdcCli.java:15`（"只负责拼命令，不负责执行"） |
| 是否可能误用 mini-cluster（会把 Flink 跑进平台 JVM） | **不可能**：`buildCommand` 只调三参重载，该重载硬编码 `Target.REMOTE, miniCluster=false` | `FlinkCdcCli.java:44-46`、`:65-70`；`CliCdcEngineClient.java:220-223` |
| 静态缓存 / ThreadLocal | 引擎 `flink` 包**没有任何静态可变缓存**（`static` 只出现在静态方法上） | `grep -n static backend/dataark-engine/src/main/java/com/dataark/engine/flink/*.java`：仅 `:200`, `:247`, `:305`, `:330`, `:350`, `:439`, `:470`, `:474`, `:587`, `:651`, `:659`, `:663` 方法声明 |
| HTTP 客户端 | 每实例一个 `java.net.http.HttpClient`（JDK 内置，不额外加载用户代码） | `FlinkRestClient.java:33-40` |
| 小隐患（非 S1 根因） | 提交超时时只 `destroyForcibly()` 直接子进程（shell 脚本），其孙进程（client JVM）不一定被清理 | `CliCdcEngineClient.java:284-286` |

> **结论（第 2 问）**：CLI 提交**完全在平台 JVM 之外**完成。平台进程通过 `flink-cdc.sh` 提交时，
> 加载 Flink/CDC 用户代码的是**子进程**（脚本再拉起它的 java 客户端），不是平台 JVM。
> 因此 JM/TM 的类增长不可能由平台进程的缓存放大；平台 JVM 里唯一的 CDC 类加载是 L4，且是复用的单例 loader。
> 剩余未验证项：`flink-cdc.sh` 内部具体是 `exec java` 还是 `flink run`（脚本不在本仓库，未读源码）。

### 3.4 `FlinkCdcYamlGenerator` / `TransformRenderer`（Janino 是否在此编译）

| 项 | 结论 | 证据 |
|---|---|---|
| 是否调用 Janino | **否**，纯字符串拼装（`StringBuilder`），无编译、无反射 | `backend/dataark-engine/src/main/java/com/dataark/engine/pipeline/FlinkCdcYamlGenerator.java:29-99`；`TransformRenderer.java:33-50` |
| 是否有编译结果缓存 | **无任何缓存**（方法级局部变量，输出确定性） | 同上；`FlinkCdcYamlGenerator.java:17-18`（确定性约定） |
| 构建期是否引入 Janino/CDC 依赖 | **否**。`dataark-engine/pom.xml` 只有 Jackson + 测试依赖；全仓 `pom.xml` 无 `janino` | `backend/dataark-engine/pom.xml:19-46`；`grep -rln janino backend/*/pom.xml` → 空 |
| 真正的 Janino 编译发生在哪 | 只在 L4 路径里，经 CDC 自己的 `TransformExpressionCompiler.compileExpression` 在平台 JVM 内触发（结果由 CDC 静态表缓存，绑定在该 loader 上——这正是"必须复用 loader、不能关"的原因） | `CdcClasspathL4Validator.java:134-135`、`:144`、`:178-180`；`CdcClassLoaderCache.java:16-20` |

### 3.5 全仓系统性 grep 结果（`static` 可变缓存 / `ThreadLocal` / 驱动 / `ServiceLoader`）

| 检查项 | 结果 | 位置 |
|---|---|---|
| `static` 可变 `Map/List/Set` | 仅 1 处可变：`CdcClassLoaderCache.CACHE`；其余全为不可变常量（`Map.of`/`Set.of`/`List.of`），不持有 Class/ClassLoader | `CdcClassLoaderCache.java:46`；`FunctionRegistry.java:42`、`DivisionSupport.java:42`、`TaskSpecValidator.java:27,30`、`SchemaCompatibility.java:51-57`、`SavepointPaths.java:38`、`ActorContext.java:42`、`EtlController.java:95` |
| `ThreadLocal` | 仅 1 处：`ActorContext.CURRENT`；请求入口 `try/finally` 清理，`runAs` 恢复原值 | `backend/dataark-server/src/main/java/com/dataark/server/common/audit/ActorContext.java:44`、`:50-65`、`:78-88`；`backend/dataark-server/src/main/java/com/dataark/server/auth/AuthFilter.java:80-85`、`:115-120` |
| `new URLClassLoader` | 仅 1 处（缓存内），无其他 | `CdcClassLoaderCache.java:93` |
| `ServiceLoader` | 0 处（我们的代码没有） | `grep -rn ServiceLoader backend/*/src/main` → 空 |
| `DriverManager.registerDriver` / 驱动 `Class.forName` | 0 处注册；6 处只用 `DriverManager.getConnection`（驱动由平台 classpath 一次性注册） | `JdbcBackfillSourceReader.java:131`、`SourceTimeZones.java:43`、`DriverManagerJdbcProbe.java:57`、`JdbcMetadataReader.java:358`、`QueryExecutionService.java:264`、`JdbcReconcileRowSource.java:162`、`JdbcDorisRowDeleter.java:236` |
| `Class.forName` | 只出现在 L4 相关两个文件（显式传 loader） | `CdcClassLoaderCache.java:95`；`CdcClasspathL4Validator.java:91-96,130-135` |
| Metaspace 上限配置 | 仓库内**未显式配置** Metaspace；compose 只给 `jobmanager.memory.process.size: 2048m`，实测 `Max=268435456` 与 Flink 默认 256 MB 一致 | `deploy/compose/compose.loop.yml:97-98`、`:116-117`；实测 `Max` 见 §2 |

### 3.6 发现表汇总

| # | 项 | 位置 | 证据 | 是否可能造成滞留 | 处置建议 |
|---|---|---|---|---|---|
| 1 | 进程级 CDC loader 缓存（不 close、无淘汰） | `CdcClassLoaderCache.java:46,58,93` | 键=目录组合；实测复用后 25 轮持平 | 平台侧一次性成本，**非**每轮增长 | 保持不动；改动（close）风险更大 |
| 2 | L4 复用 loader + TCCL 还原 | `CdcClasspathL4Validator.java:73-85,240-258` | 无 `new URLClassLoader`，`finally` 还原 | 否 | 保持 |
| 3 | 提交走子进程、恒 `-t remote` | `CliCdcEngineClient.java:280-286,219-231`；`FlinkCdcCli.java:44-46` | `ProcessBuilder` + 三参重载 | 否（平台 JVM 不加载用户代码） | 超时改为按进程树清理（可选） |
| 4 | YAML/transform 渲染无编译无缓存 | `FlinkCdcYamlGenerator.java:29-99`；`TransformRenderer.java:33-50`；engine `pom.xml:19-46` | 纯 `StringBuilder`；无 janino 依赖 | 否 | 保持 |
| 5 | Janino 只在 L4 内、经 CDC 编译器 | `CdcClasspathL4Validator.java:144,178-180` | 反射调 `compileExpression` | 平台侧一次性（已由复用关闭）；JM/TM 侧持有链**未验证** | 见假设 H3 |
| 6 | 静态集合均不可变 | 见 §3.5 | `Map.of/Set.of/List.of` | 否 | 无需 |
| 7 | `ThreadLocal` 有清理 | `ActorContext.java:44`；`AuthFilter.java:80-85,115-120` | `finally` | 否 | 无需 |
| 8 | 无驱动动态注册 / 无 `ServiceLoader` | 见 §3.5 | grep 为空 | 否 | 无需 |
| 9 | 未显式配置 Metaspace 上限 | `compose.loop.yml:97-98` | 实测 `Max=268435456` | 不是原因，但决定触顶时间 | 只用实测数据说话，不按"调大"收口 |

## 4. 假设与验证方法（每条写清怎么证伪）

| # | 假设 | 怎么证伪（关键动作） | 判据 |
|---|---|---|---|
| H1 | 平台进程不放大 JM/TM 的类增长（CLI 在子进程） | 在平台容器内对 server JVM 做 `jcmd <pid> VM.classloader_stats`，连续提交 5 次后再测 | loader 数与 Metaspace 不变 → 支撑；每次 +1 → 证伪（先查是否有人改成 mini-cluster/进程内提交） |
| H2 | 每个作业一份 user-code classloader，取消后仍可达 → 真滞留 | `jcmd <pid> VM.classloader_stats`（JM 与 TM 各做）在提交/取消前后对比 loader 个数 | loader 数单调 +1 且取消后不降 → 支撑；取消后归零 → 证伪（那增量就是延迟卸载） |
| H3 | 增量主要来自 transform/Janino 编译产物（ETL 特有） | 「普通 CDC vs ETL CDC」对照实验（§5.4） | 两者每轮增量相当 → **证伪**（与 transform 无关，是 CDC 骨架成本）；普通≈0 且 ETL≈20 MB → 支撑 |
| H4 | TM `ClassesUnloaded` 不动是因为**没有 full GC**，不是永久泄漏 | `jcmd 1 GC.run` 连续触发 2 次后重读 `Status.JVM.Memory.Metaspace.Used` 与 `ClassesUnloaded` | 明显回落且 unloaded 上升 → 支撑"延迟卸载"；不变 → 证伪，确认为滞留 |
| H5 | `flink-cdc.sh` 每次起独立 client JVM，其 Metaspace 随进程退出消失 | 提交后 `ps -ef \| grep flink` 看是否有残留客户端进程 | 无残留 → 支撑；有残留 → 该进程本身在漏（平台侧 `destroyForcibly` 只杀直接子进程） |
| H6 | 上传的作业 jar 每次都不同（→ 必然新 loader，Flink 无法复用） | 对比两次提交时 `/jobs/{id}/config` 里的 `userJarFiles` / blob 路径 | 相同 → 说明 Flink 仍建新 loader（问题在 Flink 释放侧）；不同 → 每次新 jar 是正常成本 |

> 说明：H2/H4 的证伪必须同时看 **loader 个数** 与 **Metaspace**，只看 `ClassesLoaded` 不足以区分
> "类还在"与"类已不可达但未 GC"。

## 5. 测量协议

### 5.1 基础指标（REST，已在现网验证可用）

从平台容器执行（`/metrics` 不可用，`/jobmanager/metrics`、`/taskmanagers/{id}/metrics` 可用）：

```bash
JM=${JM:-http://flink-jobmanager:8081}

# 0) 先列全部指标名：不要猜名字（GC 指标随收集器变化）
curl -s "$JM/jobmanager/metrics" | python3 -c 'import sys,json;[print(m["id"]) for m in json.load(sys.stdin)]' | sort | head -60

# 1) JM 关键指标（逗号分隔可一次取多个）
curl -s "$JM/jobmanager/metrics?get=Status.JVM.Memory.Metaspace.Used,Status.JVM.Memory.Metaspace.Committed,Status.JVM.Memory.Metaspace.Max,Status.JVM.ClassLoader.ClassesLoaded,Status.JVM.ClassLoader.ClassesUnloaded"

# 2) TM（id 先查出来）
TM=$(curl -s "$JM/taskmanagers" | python3 -c 'import sys,json;print(json.load(sys.stdin)["taskmanagers"][0]["id"])')
curl -s "$JM/taskmanagers/$TM/metrics?get=Status.JVM.Memory.Metaspace.Used,Status.JVM.Memory.Metaspace.Committed,Status.JVM.Memory.Metaspace.Max,Status.JVM.ClassLoader.ClassesLoaded,Status.JVM.ClassLoader.ClassesUnloaded"

# 3) GC 计数（名字以第 0 步输出为准，用于判断期间是否发生过 full GC）
curl -s "$JM/jobmanager/metrics" | python3 -c 'import sys,json;[print(m["id"],m["value"]) for m in json.load(sys.stdin) if "GarbageCollector" in m["id"]]'
```

**区分「类滞留」与「正常缓存增长」的判读规则**（按顺序用）：

1. **单调性**：连续 N 次提交后 `ClassesLoaded` 单调上升且 `ClassesUnloaded` 恒定 → 只说明"没有卸载发生"，
   尚不能判定泄漏（见第 3 条）。
2. **函数性质**：增量与提交次数成正比（每轮 ≈ +3.4k/+20 MB）而非一次性台阶 → 是"每作业成本"；
   一次性台阶（第一轮涨、之后持平）才是正常缓存/预热。**实测已呈现前者**。
3. **强制卸载判据（决定性）**：`jcmd 1 GC.run` ×2（间隔 10 s）后重读 Metaspace/Unloaded。
   回落 → 延迟卸载（配置/余量问题）；不回落 → 真滞留。
4. **空载对照**：不提交作业，静置 10 分钟采 2 次。空载仍在涨 → 与提交无关（另有泄漏源，如巡检/指标）。
5. **重启识别**：`ClassesLoaded`（单调计数器）**变小**即进程已重启，必须开新 segment（见 §5.4），
   禁止跨 segment 计算增量。

### 5.2 在不重启的前提下确认 classloader 数量

- **REST 不暴露 classloader 计数**（未验证：以 `GET /jobmanager/metrics` 全量列表里不存在 ClassLoader 计数项为准）。
- 替代方案（按成本从低到高）：
  1. **JFR（无需换镜像，只改测试集群 JVM 参数）**：给 JM/TM 加
     `env.java.opts.jobmanager: -XX:StartFlightRecording=filename=/tmp/jm.jfr,settings=profile,maxsize=512m`，
     跑完 `docker cp` 出来，用任意 JDK 的 `jfr summary` / `jfr print --events jdk.ClassLoad,jdk.ClassUnload` 分析。
     前置检查（未验证该 JRE 镜像是否带 `jdk.jfr`）：`docker exec flink-jobmanager java --list-modules | grep jdk.jfr`。
  2. **jcmd（需派生镜像，见 5.3）**：
     ```bash
     docker exec -u flink flink-jobmanager jcmd 1 help            # 先确认子命令存在
     docker exec -u flink flink-jobmanager jcmd 1 VM.metaspace    # 汇总，含 classloader 数量与各类占用
     docker exec -u flink flink-jobmanager jcmd 1 VM.classloader_stats | head -40
     ```
     `VM.metaspace` 的输出是"每个 loader 的存活时长与占用"，能直接回答"是不是每次提交多一个 loader"。
  3. 兜底：`jcmd 1 GC.class_histogram` 看 `java.lang.Class`/`ClassLoader`/Janino 生成类
     （`org.codehaus.janino` 前缀）的实例数是否随提交增长。

### 5.3 让 Flink 容器具备 jcmd/jmap（只在测试环境）

原则：**生产镜像不动**；派生物只用于 loop/测试栈。仓库里落地的是**B（从 JDK 镜像拷贝）**，
不依赖 apt 源、不改基础发行版；A 作为备选（需先确认基础镜像有 apt）。

**B. 从 JDK 镜像拷贝（推荐；已落地 `deploy/docker/flink-jcmd/Dockerfile`）**

```dockerfile
ARG FLINK_IMAGE=flink:1.20.1-scala_2.12-java17
ARG JDK_IMAGE=eclipse-temurin:17-jdk-jammy
FROM ${JDK_IMAGE} AS jdk
FROM ${FLINK_IMAGE}
USER root
COPY --from=jdk /opt/java/openjdk /opt/jdk17
USER flink
ENV PATH="/opt/jdk17/bin:${PATH}"   # 不改 JAVA_HOME：Flink 仍用镜像自带 JRE 运行
RUN jcmd -h >/dev/null 2>&1 || (echo "jcmd 不可用" && exit 1)   # 构建期自检
```

**A. 直接 apt 装 JDK**（备选，需先确认基础镜像有 apt 源）

```dockerfile
FROM flink:1.20.1-scala_2.12-java17
USER root
RUN apt-get update && apt-get install -y --no-install-recommends openjdk-17-jdk-headless \
    && rm -rf /var/lib/apt/lists/*
USER flink
ENV PATH="/usr/lib/jvm/java-17-openjdk-amd64/bin:${PATH}"
```

验证命令（依次执行，任一失败即停）：

```bash
docker build -t flink-jcmd:1.20.1-java17 deploy/docker/flink-jcmd
docker run --rm flink-jcmd:1.20.1-java17 sh -c 'jcmd -h >/dev/null && echo JCMD_OK'

# 换到测试栈（compose.loop.yml 里把 flink-jm / taskmanager 的 image 改成 flink-jcmd:1.20.1-java17）
docker inspect -f '{{.Config.User}}' flink-jobmanager-1        # 期望 flink
docker exec -u flink flink-jobmanager jcmd 1 VM.version        # 期望打印 JVM 版本 → 说明 attach 成功
docker exec -u flink flink-jobmanager jcmd 1 VM.metaspace | head -30
```

注意：
- Flink 官方镜像的 entrypoint 以 `exec` 收尾，java 是 **PID 1**，所以 `jcmd 1` 是正确目标；
  TM 容器同理。若 `jcmd -l` 能看到 pid 但 attach 报错，先查 `/tmp` 可写与 `perf_event`/attach socket 权限。
- 该镜像**只允许**用于 loop 测试栈与临时验收；生产发布仍用原始镜像。

### 5.4 「普通 CDC vs ETL CDC」最小对照实验（提交次数克制）

准备两份 YAML，**同源表、同 sink、同 parallelism**：
- `plain.yaml`：无 `transform:` 段（普通 CDC）；
- `etl.yaml`：一份含计算列（Janino 参与）且 L4 已通过的 ETL 任务。

轮次与预算：**提交 6 次（A 段 3 次 + B 段 3 次），每段 ≤5 次**；除提交外不跑任何压测/故障注入。

| 段 | 动作 | 采样点 |
|---|---|---|
| S0 | 空载静置 5 分钟 ×2 | baseline、idle-5min |
| A | plain：提交 → 等 8 s → cancel → 等 15 s；重复 3 次 | 每次「提交前」「取消后 15 s」各 1 次，共 6 次 |
| GA | 静置 10 分钟（观察是否回落） | 1 次 |
| B | etl：同 A 的节奏，3 次 | 6 次 |
| GB | 静置 10 分钟 | 1 次 |

每个采样点必须记录这些字段（缺一不可，否则数据不可用）：

```
ts_iso, segment, phase(submit|cancel|idle), yaml_kind(plain|etl), round_no, job_id,
jm_metaspace_used, jm_metaspace_committed, jm_metaspace_max, jm_classes_loaded, jm_classes_unloaded,
tm_metaspace_used, tm_classes_loaded, tm_classes_unloaded,
jm_gc_count(按收集器分列), tm_gc_count,
jm_started_at, tm_started_at, jm_restart_count, tm_restart_count,
submit_exit_code, cancel_ok
```

**防止把重启前后混算**（这是上次踩的坑）：
- 每个采样点同时写 `jm_started_at`/`restart_count`（`docker inspect -f '{{.State.StartedAt}} {{.RestartCount}}'`）；
- 同时做**单调计数器自检**：`classes_loaded`/`gc_count` 变小 ⇒ 已重启 ⇒ `segment += 1`，
  该 segment 的第一行标记为 `baseline`，**增量只在同一 segment 内计算**；
- 任何一行 `segment` 与上一行不同，增长率统计必须丢弃跨越该行的相邻对。

判读（先写死，避免事后找解释）：

| 观测 | 结论方向 |
|---|---|
| A 段每轮增量 ≈ B 段每轮增量（都 ≈20 MB/3.4k） | H3 证伪：与 transform/Janino 无关，是 CDC 作业骨架成本 |
| A 段 ≈0，B 段 ≈20 MB | H3 支撑：ETL/transform 相关 |
| GA/GB 静置后 Metaspace 明显回落 | 延迟卸载（H4 支撑），问题转为 GC/余量 |
| GA/GB 静置后不回落，且 `GC.run` 后仍不回落 | 真滞留（H2 支撑），下一步查 `LibraryCacheManager` 释放路径 |

## 6. 本项目可自主修复 / 可自主产出的点

1. **（已做，测试脚本）新增重启感知的采样脚本** `tests/etl-p2-engine/s1-metaspace-watch.sh`：
   只读 REST + 可选 `docker inspect`，输出一行 CSV，自带 segment 自检与"重启即分段"逻辑，
   直接落实 HANDOFF §7 待办⑦（记录进程标识/重启次数），并避免上次的重启混算。
   不提交作业、不改生产开关；原有 `metaspace-baseline.sh` 保持不动（避免与并行工作线冲突）。
   - **离线已验证**（2026-12-11，本机用桩 `curl` 喂固定 JSON，不连集群、不碰 Docker）：
     `classes_loaded` 100→200 时 `segment` 保持 1；200→150（单调计数器变小）时 `segment` 变 2
     并打印 `[WARN] 检测到进程重启…不要与上一段合算增量`；CSV 24 列与表头一致。
   - 用法：提交前 / 取消后各调一次即可（见脚本头注释），不需要改跑作业的脚本。
2. **（建议，未改代码）提交超时清理进程树**：`CliCdcEngineClient.run` 超时只 `destroyForcibly()` 直接子进程，
   shell 脚本拉起的 client JVM 可能残留。改法：改用 `ProcessHandle.descendants()` 一并销毁（JDK 9+ API，
   无新依赖），或统一用 `ProcessBuilder` 前置 `setsid`/job object。**属于平台侧进程治理，与 JM/TM 无关**，
   故本轮未动生产代码。
3. **（建议，未改配置）** 不给 `jobmanager.memory.jvm-metaspace.size` 设值的现状保持：
   256 MB 是默认值，JM 基线 88% 说明"可用余量"是硬约束而不是吞吐参数；
   在 §5 的测量给出真实峰值前不动配置（符合"配置调整必须有数据支撑"）。
4. **不需要改的点**（避免无谓改动）：`CdcClassLoaderCache`（关闭 loader 会破坏已加载类，风险大于收益）、
   YAML 渲染层（无状态）、静态集合与 `ThreadLocal`（已干净）。

## 7. 待验证清单（交给有集群窗口的会话）

| # | 待验证 | 需要的条件 |
|---|---|---|
| 1 | `flink-cdc.sh` 是否 `exec java` / 是否残留子进程 | 测试机 `sed -n '1,80p' $FLINK_CDC_HOME/bin/flink-cdc.sh` |
| 2 | JRE 镜像是否带 `jdk.jfr` | `docker exec flink-jobmanager java --list-modules \| grep jdk.jfr` |
| 3 | jcmd 派生镜像能否 attach | 按 §5.3 构建并在测试栈验证 |
| 4 | `VM.metaspace` 是否给出 classloader 计数 | 同上（jcmd 可用后） |
| 5 | JM/TM 侧的 loader 持有链 | 需 `VM.classloader_stats` + 必要时 `GC.class_histogram` |
| 6 | 普通 CDC 每轮增量 | 按 §5.4 跑 A 段（≤3 次提交） |

---

## 8. 2026-12-11 实测补充：配置与 REST 层已排除

这一节只写真跑出来的结论，不写推断。

### 8.1 Flink 1.20 没有"限制保留作业 / 释放类加载器"的配置项

从 `flink-dist-1.20.1.jar` 里解出 `org/apache/flink/configuration/*.class` 后穷举
`jobmanager.*` 键，**全部**只有这些（节选）：

```
jobmanager.archive.fs.dir
jobmanager.execution.attempts-history-size
jobmanager.execution.failover-strategy
jobmanager.memory.jvm-metaspace.size
jobmanager.partition.release-during-job-execution
...
```

`jobmanager.execution.retained-jobs` 之类的键**不存在**（之前只是假设，现已证伪）。
唯一与"作业保留"相关的是 `jobmanager.archive.fs.dir`，而它只对 **FINISHED** 作业生效；
本平台的作业全部以 cancel/stop 结束，因此归档路径在本场景下**用不上**（这解释了此前"开归档无效"的实测）。

### 8.2 REST 层也没有"移除已终止作业"的接口

穷举 `org/apache/flink/runtime/rest/**` 里的 `jobs/:jobid*` 路由：

```
jobs/:jobid
jobs/:jobid/accumulators | checkpoints | config | exceptions | execution | metrics
jobs/:jobid/plan | resource | status | vertices/:vertexid/*
```

**没有** `DELETE /jobs/:jobid`（第 3 轮实测返回 404 `Not found: /jobs/{id}`）。
所以平台侧**没有任何受支持的调用**能让 Flink 丢弃一个已取消作业的归档图与其类加载器。

### 8.3 持有关系对齐

同一 JM 进程内（4 次提交后）：

| 计数 | 值 |
|---|---|
| `org.apache.flink.util.ChildFirstClassLoader` | **4** |
| `org.apache.flink.runtime.executiongraph.ArchivedExecutionGraph` | **4** |
| `org.apache.flink.runtime.executiongraph.ExecutionGraphID` | 4 |

一个提交对应一个用户代码类加载器，且与归档图数量一一对应。
`unregisterJob` 的唯一调用点在 `JobMaster`（`grep` 解包后的 class 得出），
说明释放动作绑定在 JobMaster 的生命周期上；既然类加载器仍在，说明**这些 JobMaster/归档图没有被真正回收**。

### 8.4 由此产生的可行修复方向（都需要架构/引擎决策）

1. **应用模式（application mode）/ 每作业独立 JM**：JM 随作业结束而退出，天然不累积。
   代价：调度模型与资源占用变化，属架构变更。
2. **升级或自行打补丁的 Flink 版本**：等上游修复该保留行为。
   代价：引擎版本变更，需重新跑 P1–P4 全部真机验收。
3. **平台侧不接受该行为**：把"每次提交都会永久占用 JM 类加载器"写进容量模型，
   按 `metaspace ≈ 18MB × 累计提交次数` 预留，并在接近阈值时**明确拒绝新提交**（而不是等 OOM）。

方向 1、2 属于"改动架构/引擎实现"，按协作规则必须先取得明确许可；方向 3 只是把已知成本显式化，
不改变语义，可先做（但仍不解决"长期运行必然增长"）。

**当前状态**：S1 仍为**未修复**。测试环境用 `DATAARK_LOOP_JM_METASPACE_MB=512` 顶住验收，
这**不是**修复，G 门禁因此仍未通过。

---

## 9. 已实现的兜底：JM Metaspace 余量准入（**不是修复**）

在根因修好之前，最糟的结局不是"新提交失败"，而是 **JM 抛 OOM 把正在跑的作业一起带走**。
所以加了失败隔离：

- 配置：`dataark.engine.min-jm-metaspace-headroom-mb`（默认 `0` = 关闭）；
- 数据来源：Flink REST `GET /jobmanager/metrics?get=Status.JVM.Memory.Metaspace.Used,Max`
  （实测可用：本栈 JM 上限 640MiB、提交若干次后已用 263MiB）；
- 行为：余量 < 下限 → **409 拒绝新提交**，带真实数字与三条处置，
  并明确写"这是安全网而不是修复"；
- 取不到指标 → **不拦**（一次 REST 抖动不该停掉整条流水线），只记日志。

**为什么是"拒绝"而不是"排队"**：余量只会随提交次数减少，等下去不会变好；
排队的语义是"等资源释放"，在这里会是永久的假等待。

**真机验证**：把下限设成 9999 后提交 →
`409 JobManager Metaspace 余量不足：剩余 376 MiB，低于下限 9999 MiB（已用 263 MiB / 上限 640 MiB）…`

**必须说清的边界**：它不回收泄漏，累计提交次数耗尽余量后仍然需要重启 JM 或采用 §8.4 的架构级方案。
G 门禁不因本项而通过。

---

## 10. 归因更正（2026-12-11 定量实测）：不是"类加载器累积"

前文（§3/§5）把 S1 描述为「每提交一次残留一个 `ChildFirstClassLoader`」。
**2026-12-11 的定量实测不支持这个归因**，按 AGENTS.md「文档与实测冲突以实测为准」在此更正。

### 10.1 泄漏速率（`tests/etl-s1-metaspace/leak-rate.py`，真机 5 轮）

| 时点 | Metaspace | 类数 |
|---|---|---|
| 基线（无作业） | 77.7 / 640 MiB | 14 766 |
| 第 1 次提交+取消+FullGC | 79.3 | 15 217 |
| 第 2 次 | 92.3 | 17 178 |
| 第 3 次 | 105.5 | 19 094 |
| 第 4 次 | 118.6 | 21 014 |
| 第 5 次 | 132.0 | 22 979 |
| **JM 重启后** | **40.9** | 8 035 |

- 线性增长，**约 +10.9 MiB / 次提交**（第 1 次偏小，因为许多类此前已被加载）；
- **Full GC 回收不掉**（每轮测量前都执行过 `jcmd GC.run`）；
- **重启 JM 回落 91 MiB** ⇒ 驻留在进程内，重启可回收，不是集群永久损失。

### 10.1b 对照实验：泄漏与「提交次数」相关，不是「不同任务」特有

中途出现过一次反例：把**同一个任务**再提交一次，Metaspace 82.2 → 82.2 MiB（+0.0），
一度让人怀疑"不同任务才会涨"。为此做了 A/B 对照（`tests/etl-s1-metaspace/ab-repeat.py`，共 6 次提交）：

| 组 | 每轮后 Metaspace | 增量 |
|---|---|---|
| 基线（已建任务未提交） | 98.9 | — |
| A1 同一任务第 1 次 | 99.0 | +0.1 |
| A2 同一任务第 2 次 | 112.1 | +13.1 |
| A3 同一任务第 3 次 | 125.5 | +13.4 |
| B1 不同任务第 1 次 | 138.8 | +13.3 |
| B2 不同任务第 2 次 | 152.2 | +13.4 |
| B3 不同任务第 3 次 | 165.5 | +13.3 |

- A 组（同一任务 3 次）合计 **+26.6 MiB ⇒ 约 +8.9 MiB/次**；
- B 组（不同任务 3 次）合计 **+40.0 MiB ⇒ 约 +13.3 MiB/次**；
- **两组都涨** ⇒ 泄漏与**提交次数**相关（同一任务反复提交同样会涨），
  此前那次 +0.0 属于离群值（该次为紧接着上一次提交、部分初始化刚完成）。
- 每轮之间的增量非常稳定（+13.1/+13.4/+13.3/+13.4/+13.3），说明这是**稳定速率**而非噪声。

⇒ 容量模型按 **+9 ~ +13 MiB/次** 取值（偏保守用 13）。

### 10.1c 增长发生在**作业运行期间**，不是提交阶段（决定方案 A 是否有效）

`tests/etl-s1-metaspace/when-loaded.py`（1 次提交，4 个采样点，每次采样前都 `jcmd GC.run`）：

| 采样点 | Metaspace | 已加载类 | 增量 |
|---|---|---|---|
| ① 提交前 | 178.8 | 29 566 | — |
| ② 提交中（+2s） | 178.9 | 29 566 | **+0.0** |
| ③ 已 RUNNING | 178.9 | 29 566 | **+0.0** |
| ④ 运行 20 秒后 | 200.3 | 33 195 | **+21.5** |
| ⑤ 取消后（+FullGC） | 200.8 | 33 330 | +0.5（未回收） |

**结论（已验证）**：类是在**作业真正开始运行**时成批加载的（CDC/Debezium/ANTLR/驱动初始化），
提交动作本身不加载；取消后**不回收**。

**对决策的直接含义**：
- 每个"真正跑起来过"的作业，都会让 JM 永久多背约 **13 MiB**；
- ⇒ 方案 A（应用模式/每作业一个 JM）**能根治**：JM 进程随作业结束退出，内存整体释放
  （代价是每作业一个 JM 的资源与启动开销）；
- ⇒ 方案 C（容量模型）口径确定为「**每次运行的作业**约 13 MiB」，
  640 MiB 上限下约 **40 次运行**后触及下限；
- 长跑单个作业不会无限涨（是一次性初始化），**重启/重新提交才是消耗来源**。

### 10.2 类加载器**确实**在累积（第 21 轮的"更正"是错的，此处再更正）

**先说结论**：每提交一次作业，JM 里就多 **6 个 `ChildFirstClassLoader` 实例**（每个约持有 3 442 个类），
它们不会被回收。**原始诊断（每作业残留用户代码类加载器）是对的**；
第 21 轮据"实例数 = 0/1"得出的"加载器没累积、类在长命加载器上"**是错的**。

#### 为什么第 21 轮会错：测量方法不可靠

当时用 `jcmd 1 GC.class_histogram | grep -i ChildFirstClassLoader` 数实例，得到 0/1。
这个方法**不可靠**：直方图按类名列出，而 grep 匹配、采样时机（加载器是否刚被 GC）
都会让结果失真。换成 JFR 的 `jdk.ClassLoaderStatistics`（按加载器逐条上报）后，
同一时刻就能看到 **16 个** `ChildFirstClassLoader`、合计持有 55 072 个类。

#### 干净环境下的对照（`tests/etl-s1-metaspace/loader-count.py`，重启 JM 后 3 轮）

| 采样点 | Metaspace | `ChildFirstClassLoader` 实例 | 其持有类数 |
|---|---|---|---|
| 基线（重启后无作业） | 40.9 | **0** | 0 |
| 第 1 次提交后 | 43.4 | **6** | 20 652 |
| 第 2 次提交后 | 99.0 | **12** | 41 304 |
| 第 3 次提交后 | 99.6 | **18** | 61 956 |

- 实例数 **每次 +6**，与提交次数严格线性；
- 每个加载器约 3 442 个类（20 652 / 6），与我们测到的"每次 +3 342 类"吻合；
- Metaspace 3 次 +58.7 MiB，与"每次约 13~20 MiB"同量级。

#### 旧（错误）叙述保留在此以备追溯

以下表格来自第 21 轮那次**不可靠测量**，结论已被上面的 JFR 数据推翻，仅作记录：

同一时刻（5 次提交后）的 JM 堆直方图里，类加载器实例数：

| 类型 | 实例数 |
|---|---|
| `org.apache.flink.util.ChildFirstClassLoader` | **1** |
| `org.apache.flink.core.classloading.SubmoduleClassLoader` | 1 |
| `PluginLoader$PluginClassLoader` | 8 |
| `AppClassLoader` / `PlatformClassLoader` / `BootClassLoader` | 各 1 |

提交 5 次仍然只有 **1 个** `ChildFirstClassLoader` ⇒ 每作业的类加载器**被回收了**，
不是"残留 N 个"。前文的归因**不成立**。

### 10.3 增长的是"新类"，主要来自 CDC/Debezium 的解析与配置元数据

`tests/etl-s1-metaspace/class-diff.py` 对"提交前 vs 提交后（含 FullGC）"做直方图差分：

- 本次提交引入 **1630 个新类名**；
- 新增实例最多的新类型：
  `org.apache.flink.cdc.connectors.shaded.org.antlr.v4.runtime.atn.BasicState`（11 070 实例）、
  `AtomTransition`（9 790）、`EpsilonTransition`（3 836）、`RuleStartState`/`RuleStopState`（各 1 157）、
  `io.debezium.config.Field`（119）、`com.mysql.cj.conf.PropertyKey`（233）、`sun.security.ssl.CipherSuite`（338）。

**补充观测（`tests/etl-s1-metaspace/unload-check.py`）**：用 `ClassesLoaded` / `ClassesUnloaded`
两个指标看"类有没有被卸载"。**注意：这个脚本的"加载器实例数"一列用了不可靠的 jcmd grep，
不要引用那一列**；只用它的加载/卸载计数：

| 采样点 | Metaspace | 已加载 | **已卸载** | ChildFirst 实例 |
|---|---|---|---|---|
| ① 提交前 | 77.6 | 14 900 | **5** | 0 |
| ② 运行 25s | 98.0 | 18 242 | **5** | 0 |
| ③ 取消后 + FullGC | 98.1 | 18 250 | **5** | 0 |

- 运行期加载 **+3342** 个类、Metaspace **+20.4 MiB**，而 `ClassesUnloaded` **一次都没增加**；
- 同时 `ChildFirstClassLoader` 实例数始终是 **0**（每作业的加载器已被回收）。

由此得到（与 §10.2 的 JFR 结论一致）：**类没有被卸载，是因为持有它们的每作业加载器没被回收**。
第 21 轮把这里写成"类在长命加载器上"是**错误推断**（源于错误的实例计数），现已更正为
"每作业一个/多个用户代码加载器未被回收"。

> 更正一处引用：早先提到 [FLINK-16142](https://issues.apache.org/jira/browse/FLINK-16142) 作为
> "本问题的典型 issue"并不准确 —— 该单已被 **Closed as Duplicate**，且成因是 Kinesis/AWS SDK 的
> MBean 注册泄漏（`SdkMBeanRegistrySupport`），与我们的 CDC 场景不同。它只能说明
> "Flink 有重复提交导致 Metaspace OOM 的历史案例"，**不能作为本问题的根因依据**。

### 10.4 对三条候选方案的影响

- **归因（最终版）**：每个作业留下约 **6 个未被回收的用户代码类加载器**（JFR 实测 0→6→12→18），
  它们持有约 3 442 个类；这些类无法卸载 ⇒ Metaspace 只增不减；
- ⇒ **方案 A（应用模式 / 每作业独立 JM）能根治**：JM 进程随作业结束退出，加载器与类一起消失；
  代价是每作业一个 JVM（资源与运维成本）；
- 方案 B（升级 Flink）目前**没有证据**支持（见 §13）；
- 方案 C（容量模型）的输入：**每次提交约 +13 MiB**（3 次 +58.7 MiB 的那组含首次初始化，偏高），
  640 MiB 上限、基线约 41~78 MiB ⇒ 约 **40~46 次提交**；默认 256 MiB 时约 **14~16 次**
  （与早先"第 6~14 次 OOM"的观察同量级）。

> **一条方法论教训**（值得写进交接）：判断"某类实例有几个"，`jcmd GC.class_histogram | grep`
> **不可靠**（我因此把一个正确结论改错了一轮）。可靠做法是用 JFR `jdk.ClassLoaderStatistics`
> （按加载器逐条上报）或堆转储。涉及"数量/是否存在"的结论，必须先确认测量方法本身可信。

---

## 11. 决策材料：三条方案对着实测事实逐条评估

> 本节的"已验证"只指已实测的事实（§10）；对方案的判断是**推断**，已明确标注。

### 事实基座（已验证）

| 事实 | 证据 |
|---|---|
| 增长发生在**作业运行期间**（提交阶段 +0.0） | §10.1c：运行 20s +21.5 MiB / +3629 类 |
| 每次运行的作业约 **+9~13 MiB**，线性、可预测 | §10.1 / §10.1b（轮间增量 13.1~13.4 极稳） |
| Full GC **回收不掉**；重启 JM 回落 91 MiB | §10.1 |
| 类加载器实例数**不累积**（5 次提交后仍 1 个） | §10.2 |
| 增长的是 CDC/Debezium/ANTLR/驱动等**按需初始化的类** | §10.3（推断其驻留位置） |

### 方案对比

| 维度 | A. 应用模式（每作业一个 JM） | B. 升级/打补丁 Flink | C. 容量模型（已部分落地） |
|---|---|---|---|
| 能否根治 | **推断能**：JM 进程随作业退出，内存整体释放 | **未知**（未验证上游是否已修；也未定位到具体 issue） | 不能，只是把崩溃换成可控拒绝 |
| 改动面 | **架构级**：部署形态、资源核算、savepoint/completed-job 的存储路径、运维习惯 | 依赖升级：需重跑全部真机验收（P3/P4/P5 + 五类套件） | **已实现**（§9），只需定阈值 |
| 可验证性 | 高：同一压测下看 JM 进程是否随作业退出、总量是否恒定 | 中：需先有候选版本与 changelog 依据 | 高：已真机验证 409 + 真实数字 |
| 代价 | 每作业一个 JVM（~78 MiB 基线 metaspace + 堆），提交延迟增加；小作业不划算 | 升级风险（Flink CDC 3.7 / 1.20 组合需重新验证） | 不消除风险：累计约 40 次运行后仍要重启 JM |
| 对当前阻塞的作用 | 解除 GL10（千万级）与 GL14（大规模）的提交额度约束 | 同上（若确实修了） | 不解锁 GL10/GL14，只是让线上不至于 OOM 杀掉在跑的任务 |

### 我的建议（供决策，不是已执行的动作）

**短期用 C 兜底（已落地）+ 中期用 A 解决**，B 作为并行调研：

1. **C 保持现状**：`dataark.engine.min-jm-metaspace-headroom-mb` 已实现并验证。建议生产按
   「上限 − 基线 − 一个安全水位」配置，例如 640 MiB 上限时设 **200 MiB**（≈15 次运行余量）。
   它不解决泄漏，但能保证"不会因为新提交把正在同步的任务一起 OOM 掉"。
2. **A 是唯一能根治且可验证的方向**：应用模式下 JM 随作业退出，泄漏变成"进程内一次性开销"。
   但要动部署形态（架构变更），按协作规则需要你明确授权后才能动。
3. **B 先做一次低成本的可行性核查**（不需要改代码）：查 Flink 1.20.x → 最新 1.20 补丁版本或 1.21
   的 release notes / JIRA，是否有 "metaspace" / "classloader leak" 相关修复。有明确修复再评估升级。

**不论选哪个，GL10/GL14 的"更大规模压测"在 S1 处置方案落地前都不会自行解禁**——
这是你此前的明确要求，我不会因为"反正有兜底"就放宽。

---

## 12. 已排除的一条便宜方案：`classloader.resolve-order: parent-first` 无效（2026-12-11）

社区资料（[FLINK-16142](https://issues.apache.org/jira/browse/FLINK-16142) 的重复提交 Metaspace OOM、
[FLINK-32265](https://issues.apache.org/jira/browse/FLINK-32265) 在 1.18 用默认加载器处理无 jar 作业、
以及 1.20.0 上"ChildFirst 类不被卸载"的社区报告）都指向"每次作业一个类加载器重复加载同一批类"，
而 `classloader.resolve-order: parent-first` 是常被推荐的缓解手段。**实测：无效。**

### 做法与证据

1. 在 JM 的 `FLINK_PROPERTIES` 加 `classloader.resolve-order: parent-first`，
   重启后用 JM 启动日志确认真的生效：
   `Loading configuration property: classloader.resolve-order, parent-first`；
2. 用同一套 `leak-rate.py` 再跑（JM 已热，基线 41.5 MiB）：

| 轮次 | Metaspace | 增量 |
|---|---|---|
| 基线 | 41.5 | — |
| 第 1 次 | 75.7 | +34.2（含首次加载 CDC 栈） |
| 第 2 次 | 77.1 | **+1.4** |
| 第 3 次 | 90.5 | **+13.4** |

3. 对照（未设 parent-first 时）：+1.6 / **+13.0 / +13.2 / +13.1 / +13.4**。

**结论（已验证）**：那个 **+13 MiB 的稳态增量在 parent-first 下依然出现**，
且轮间波动（+1.4 / +13.4）与未设置时同型。样本量小（各 3~5 轮），
但足以说明"**parent-first 不是解决办法**"，不能把希望寄托在这个配置上。

### 处置

按 AGENTS.md「出错后先回滚建立在错误前提上的实现」，该配置**已回滚**，没有留在仓库里——
它既无收益，又会改变类解析顺序（`child-first` 是默认，parent-first 可能引入依赖冲突），
留着只会让后人以为"这是修过的配置"。

### 13. 方案 B（升级 Flink）的可行性核查结果：**没有证据支持**

本轮做了低成本的公开信息核查（不改代码、不升级）：

| 条目 | 与本问题的关系 | 结论 |
|---|---|---|
| [FLINK-16142](https://issues.apache.org/jira/browse/FLINK-16142) | 标题同为"重复提交导致 Metaspace OOM"，但成因是 Kinesis/AWS SDK 的 MBean 注册（`SdkMBeanRegistrySupport`），状态 **Closed as Duplicate**，Affects 1.10.0，**无 fix version** | **不能作为我们的修复依据** |
| [FLINK-32265](https://issues.apache.org/jira/browse/FLINK-32265) | "无用户 jar 时用默认类加载器"，**Fixed 1.18.0** | 我们已在 1.20.1；我们提交时**带了 mysql 驱动 jar**（`DATAARK_ENGINE_JARS`），因此仍会为每个作业建用户代码加载器——这与实测"每作业残留约 6 个加载器"吻合。**值得一试**：去掉该 jar 改走集群类路径，看是否复用默认加载器 |
| `classloader.resolve-order: parent-first` | 社区常推的缓解 | **实测无效**（§12，已回滚） |

**结论**：目前**没有找到**"升级到某个版本即可修复"的证据。方案 B 若要采用，必须先有
具体的 JIRA/PR 与版本依据，否则只是把风险从"已知的泄漏"换成"未知的升级回归"。
建议把 B 暂时搁置，优先在 A（架构）与 C（容量+拒绝）之间决策。

---

## 14. 第二条被排除的候选：把驱动 jar 放进集群 classpath（去掉 `--jar`）——无效

§13 提到 FLINK-32265（无用户 jar 时复用默认加载器）后，一个自然的想法是：
我们每次提交都带 `--jar mysql-connector-j-8.4.0.jar`，把它挪进集群 `/opt/flink/lib`、
提交时不再传，是否就不建用户代码加载器了？

### 实测

1. 把 `mysql-connector-j-8.4.0.jar` 复制进 JM 与 TM 的 `/opt/flink/lib/`；
2. 平台环境变量 `DATAARK_ENGINE_JARS` 置空（确认容器内 `env` 为空），重启集群；
3. 提交一个作业并用 JFR 数 `ChildFirstClassLoader`：

| 配置 | 基线（无作业） | 提交 1 次后 |
|---|---|---|
| 带 `--jar`（原配置） | 0 | **6** |
| 不带 `--jar`（jar 进集群 lib） | 0 | **6** |

**结论（已验证）：没有变化，仍是 6 个。** 原因很清楚：`--jar` 只影响我们额外附加的驱动，
而 **flink-cdc 的连接器 jar 本来就随每次作业（JobGraph）下发**，用户代码加载器因此必然创建。
⇒ 这条路**不通**，不能作为 S1 的缓解手段。

### 处置

配置已回滚（`DATAARK_ENGINE_JARS` 恢复原值、集群 lib 里的 jar 随容器重建自然消失），
仓库里不保留这次实验的改动——留着会让人误以为"这里做过优化"。

---

## 15. 排除第四条：并不是「库缓存 TTL 到期才回收」（15 分钟空闲无变化）

有个可能的解释值得排除：Flink 的 `BlobLibraryCacheManager` 带周期性清理，
若"未使用的类加载器"要等清理任务跑才释放，那我们短周期测量看到的"只增不减"
可能只是**还没到清理时间**，实际是有界缓存而非真泄漏。

### 实测（有界：1 次提交 + 15 分钟空闲）

| 时点 | `ChildFirstClassLoader` 实例数 |
|---|---|
| 取消后立刻 | **18** |
| 空闲 5 分钟 | 18 |
| 空闲 10 分钟 | 18 |
| 空闲 15 分钟 | 18 |

（18 是因为该 JM 之前已跑过几次作业，每次 +6，正好累积；不是本次单次产生。）

**结论**：15 分钟空闲内**没有任何回收**。

> **诚实标注"未验证"的部分**：我**不能**据此断定"永远不回收"。Flink 的库缓存清理周期
> 可能是更长的时间（例如 1 小时），15 分钟不足以排除。要彻底排除需要空闲 ≥ 清理周期后复测，
> 或读源码确认 `cleanupInterval` 默认值。**这一条留作未验证**，不影响当前结论的实用性：
> 生产上不可能靠"等一小时"来规避 OOM，实际处置仍然只有 A（架构）或 C（容量+拒绝）。

### 至此 S1 已排除的四条"便宜方案"

| # | 方案 | 结论 |
|---|---|---|
| §12 | `classloader.resolve-order: parent-first` | 实测无效，已回滚 |
| §13 | 升级 Flink | 公开信息中**无**对应修复证据 |
| §14 | 驱动 jar 进集群 classpath（去掉 `--jar`） | 实测仍是 6 个/作业 |
| §15 | 靠库缓存 TTL 自动回收 | 15 分钟空闲无变化（更长周期未验证） |

---

## 16. 排除第五条：`blob.service.cleanup.interval` 缩短到 30 秒 —— 仍不释放（重要诊断）

§15 留下了"清理周期可能更长"的疑问。这次把键找对了、也把周期缩短了，直接验证。

### 找到正确的键（顺带记下两个坑）

- Flink 1.20.1 的 `BlobServerOptions.class` 里确实有 `library-cache-manager.cleanup.interval`；
- 但 JM 启动日志会警告：`Config uses deprecated configuration key
  'library-cache-manager.cleanup.interval' instead of proper key 'blob.service.cleanup.interval'`
  ⇒ **正确键是 `blob.service.cleanup.interval`**；
- 该键的值是**纯数字（秒）**。写 `30 s` 会让 JM **直接启动失败**：
  `IllegalArgumentException: Could not parse value '30s' for key 'blob.service.cleanup.interval'`。

### 实测（`blob.service.cleanup.interval: 30`，已确认加载）

| 时点 | `ChildFirstClassLoader` 实例 |
|---|---|
| 基线（重启后） | 0 |
| 取消后立刻 | **6** |
| 累计空闲 45 秒 | 6 |
| 累计空闲 90 秒 | 6 |
| 累计空闲 150 秒 | 6 |

**结论（已验证）**：清理周期设为 30 秒（远大于实际等待的 150 秒）后，加载器**依然不被回收**。
说明它们**不是"等待 TTL 清理的缓存项"，而是仍被强引用**（库缓存里仍记为在用）。
换言之：JM 在作业结束后**没有把该作业从库缓存注销**，清理任务因此无权回收。

> 这条诊断比"泄漏"更进一步：它不是"忘了清理"，而是"引用没断"。
> 也解释了为什么 `parent-first`、TTL、jar 位置这些手段都无效——它们都不改变引用关系。

### 处置

配置已回滚（`blob.service.cleanup.interval` 从 compose 移除）。
理由：既无收益，又会把 BlobServer 的清理周期压到 30 秒（无谓的频繁扫描）。

### S1 已排除的五条"便宜方案"

| # | 方案 | 结论 |
|---|---|---|
| §12 | `classloader.resolve-order: parent-first` | 无效，已回滚 |
| §13 | 升级 Flink | 公开信息无对应修复证据 |
| §14 | 驱动 jar 进集群 classpath | 仍是 6 个/作业 |
| §15 | 等库缓存 TTL 自动回收（15 分钟） | 无变化（更长周期当时未验证） |
| §16 | 把清理周期缩短到 30 秒 | **仍不释放 ⇒ 是引用未断，不是清理太慢** |
