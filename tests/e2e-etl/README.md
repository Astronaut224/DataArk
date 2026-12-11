# tests/e2e-etl — Flink CDC pipeline transform 的 ETL 能力边界

**这不是平台功能测试**，而是**引擎能力边界测试**：直接把 pipeline YAML 交给 `flink-cdc.sh`，
回答「Flink CDC 3.7 的 transform 到底能做什么、哪些写法会静默出错」。

平台侧的 E2E 是另外两套：`../e2e`（补数 + 逐键核对）、`../e2e-cdc`（实时 CDC + 表改名）。

结论与证据整理在 [docs/ETL-PLAN.md](../../docs/ETL-PLAN.md) §3。改这块代码前请先读那一节。

## 跑法

```bash
export E2E_ENGINE_SOURCE_CONTAINER=<已有平台容器名>   # 借它的 Flink 集群、flink-cdc 目录与 docker 网络
export DORIS_HOST=<Doris FE>  DORIS_PWD=<口令>        # 只从环境变量读，仓库里不留
bash tests/e2e-etl/run.sh

E2E_SKIP_NEGATIVE=1 bash tests/e2e-etl/run.sh         # 只跑能力用例，跳过两个"坑"的复现
E2E_KEEP=1          bash tests/e2e-etl/run.sh         # 失败时保留现场便于排查
```

前置：宿主机有 `docker`、`python3`、`curl`；`E2E_ENGINE_SOURCE_CONTAINER` 是个**能提交 Flink CDC 作业**
的容器（平台镜像那种，内含 `/opt/flink` + `/opt/flink-cdc`），并且它所在的 docker 网络能访问宿主机上的 Doris。

## 它自己建什么、删什么

| 资源 | 名称 | 收尾 |
|---|---|---|
| MySQL 源库容器 | `dataark-etl-e2e-mysql`（数据目录放 `/dev/shm`，慢盘上初始化会卡数分钟） | 删除 |
| Doris 查询用容器 | `dataark-etl-e2e-cli`（仅为加速断言，避免每次 `docker run`） | 删除 |
| Doris 库 | `etl_verify`（含 `t_order_enriched` / `t_soft_out` / `out_filter`） | `DROP DATABASE` 并复核计数 0 |
| 容器内临时 YAML | `/tmp/e2e-etl-*.yaml` | 删除 |
| Flink 作业 | 本轮提交的作业 | `PATCH ?mode=cancel` |

**不碰**既有库、既有作业、既有数据源。失败也会清理（`trap`）。

## 断言分三类

1. **能力**（期望绿）：表达式计算列（`CAST`/`ROUND`/`UPPER`/`CASE`/链式算术）、列改名、
   `filter` 按投影列过滤（另有"filter 引用未投影列"一项**结论未定**，见下）、
   `SOFT_DELETE`、增量 INSERT/UPDATE 走同一套表达式、预建表类型不被改动。
2. **坑 1**（期望失败）：跨类型算术 `ROUND(price * qty, 2)` —— CDC 3.7 不做隐式数值提升，
   提交成功但**运行期** Janino 编译失败、作业重启循环。
3. **坑 3**（只在文档里记录，未进脚本）：`projection` 里写子查询 → 提交不报错、运行期
   `TransformException`。

坑 1 是「期望复现的缺陷行为」。如果某天它不再复现（提交阶段被拒），脚本会打 `NOTE` 而不是 `PASS`
——**那时请更新 [docs/ETL-PLAN.md](../../docs/ETL-PLAN.md) §3.2 与平台侧的校验策略**。

> **两条测试纪律（都是踩出来的，别改回去）**
> 1. **行数断言必须轮询到收敛**：CDC 快照从提交到出第一批行实测要 **10–60 秒**
>    （`t≈10–30s` 还可能处于 RESTARTING）。早年固定等 12 秒，把"还没开始"误判成"静默丢行"。
> 2. **提交下一个作业前要等 slot 释放**：取消作业后立刻提交，JobManager 会直接回 500，
>    报错还埋在 `RestClient.parseResponse` 的异常链里，看不出是槽位问题（`wait_no_active_job`）。
>
> **「filter 引用未投影列」目前是未定论**：一次观测只进 10 行 PAID（filter 生效），
> 另一次观测出现非 PAID 行（像被忽略）。脚本遇到冲突只打 `NOTE`、不下结论；
> 要定论需要一次受控复测（固定数据 + 长轮询 + 逐 id 核对），见 `docs/ETL-PLAN.md` §3.2 与 §9。

## 已知环境坑（都已写进脚本，别改回去）

- **MySQL 就绪不能看 `ready for connections` 日志**：官方镜像的初始化临时实例也会打这行，
  随后容器重启真实实例，此刻连接仍被拒（实测 6 秒看到日志、紧接 `ERROR 2003`）→ 用真实连接重试。
- **MySQL 数据目录别放慢盘**：放 `/data` 上实测 4 分钟仍未就绪且无报错；`/dev/shm` 上 8–15 秒就绪。
- **清理顺序**：先 `DROP DATABASE` 再删查询容器，否则最后的残留计数会失败（本脚本踩过）。
- **`-Drest.address`/`-Djobmanager.rpc.address` 必须传**：容器里提交到 `flink-jobmanager:8081`
  靠的就是这两个参数，缺了会在 `local` 与 `remote` 之间搞错。
