# E2E：CDC 表级映射（源表与目标表不同名）

验证 [ADR-0060](../ADR/ADR-0060-target-table-name-mapping.md) 的能力在**真实 Flink CDC** 下成立：
`t_busiform` → `t_order_master`（表名不同 + 列改名 `busi_name → order_name`），
快照与增量都落到改名后的目标表。

## 为什么需要它

配置层「能不能存」有前端组件用例，`tests/e2e` 的补数链路也验证过改名，
但**实时链路**（Debezium 快照 + binlog 增量 → Flink CDC → Doris Stream Load）是另一条路径：

- 引擎生成的 YAML 若把 `route.sink-table` 写回源表名，补数不会发现（补数走平台自己的写入器）；
- Doris sink 在目标表不存在时会自己建表，所以「写错表」可能表现成「多出一张表」而不是报错；
- 增量 UPDATE/DELETE 依赖目标表的 UNIQUE KEY 与列映射，配错只会静默丢数。

这三类问题只有真跑一遍 CDC 才看得见，因此固化成断言。

## 前置条件

- Docker，且已有一套能跑 CDC 的 DataArk 部署：平台镜像内含 Flink + `flink-cdc`，
  外部有一个运行中的 Flink 集群（JM/TM）
- Python 3（只用标准库）
- 一个可写的 Doris 测试集群（脚本只操作 `cdc_verify` 库，结束即 DROP）
- `mysql:8.0` 镜像（用于造数与查 Doris）

## 用法

```bash
export E2E_ENGINE_SOURCE_CONTAINER=<已有 dataark-server 容器名>  # 拷引擎 env + 取 docker 网络
export DORIS_HOST=<Doris FE 地址> DORIS_PWD=<口令>
bash tests/e2e-cdc/run.sh
```

可选：`E2E_API_PORT`（默认 18199）、`E2E_ROWS`（默认 200）、`E2E_PLATFORM_IMAGE`、
`E2E_DORIS_HOST_FOR_PLATFORM`（平台容器视角的 Doris 地址，默认取 docker 网关）、
`E2E_MYSQL_TMPFS`（默认 1，见下）、`E2E_KEEP=1`（失败保留现场）。

## 它会做什么

1. 在源容器的 docker 网络里起一个隔离的 MySQL 8.0（`binlog_format=ROW`、`ROW_IMAGE=FULL`、
   独立 `server-id`），造 `cdc_verify.t_busiform`；
2. 在 Doris 重建 `cdc_verify` 库，**只建** `t_order_master`（UNIQUE KEY + merge-on-write）；
3. 起一个**隔离的平台实例**：同一镜像、独立 SQLite 卷、独立管理员、只监听 `127.0.0.1:端口`，
   引擎配置从既有平台容器拷贝（复用它的 Flink）；
4. 通过 API 建数据源与任务（目标表改名 + 列改名），提交 CDC，然后断言：

| # | 断言 | 反证/意义 |
|---|---|---|
| 1 | YAML `route.sink-table` 指向改名表 | 引擎没有回落到源表名 |
| 2 | 作业进入 RUNNING | 真实 Flink 作业起来了 |
| 3 | 快照 N 行落到改名表 | 快照路径正确 |
| 4 | Doris 里**没有**同名源表 | 数据不是写到同名表里 |
| 5 | `busi_name → order_name` 值一致 | 列改名生效 |
| 6 | 增量 INSERT 到达 | binlog 增量链路通 |
| 7 | 增量 UPDATE（金额）生效 | 更新落到目标列 |
| 8 | 改名列的 UPDATE 生效 | 改名列也能被更新 |
| 9 | 增量 DELETE 生效 | 删除能传播 |
| 10 | 停止作业生成保存点 | 停止路径可用 |

5. 清理：删 MySQL 容器、平台容器、独立卷、DROP `cdc_verify`（**失败也会清理**，`trap` 保证）。

## 三个实测坑（写进脚本了）

1. **慢盘上 MySQL 初始化能卡住**：容器数据目录放在 `/data`（机械盘/网络盘）时，`mysqld`
   初始化 4 分钟仍未 ready，且没有明显报错。默认把数据目录放 `/dev/shm`（内存盘），8 秒就绪；
   需要保留数据时用 `E2E_MYSQL_TMPFS=0`。
2. **不能用 `ready for connections` 判断就绪**：官方镜像的**初始化临时实例**也会打这一行，
   随后容器重启真正实例，此时连接仍是拒绝的（实测 6 秒看到标记、紧接着 `ERROR 2003`）。
   脚本改成「用真实连接重试到成功」。
3. **`/runs/{id}/refresh` 是 POST**：写成 GET 会 405，状态取不到（表现为 `status=None`）。

## 它不验证什么

- 多并行度/HDFS 保存点、作业恢复、切换双跑等运行治理论径；
- 真实业务规模（默认 200 行，只为快速断言；大表见 `tests/perf` 与 `docs/PERF.md`）；
- 目标表不存在的场景（本用例假定目标表已建好，这也是平台的使用前提）。
