# E2E：MySQL → Doris 补数 + 逐键核对（B23）

一键验证「补数写入真实 Doris 且逐键核对一致」，并把 ADR-0016 里真实踩到过的 4 个缺陷固化成断言。

## 为什么需要它

T007/T008 的自动化测试全部使用假实现（假读取器、假 Stream Load 客户端）。这类测试能证明逻辑自洽，
但**证明不了对外部系统的协议与语义正确**——ADR-0016 记录的 4 个缺陷都发生在桩测试的盲区：

| 缺陷 | 后果 | 现在的护栏 |
|---|---|---|
| Stream Load label 按分片复用 | 一片多批时第 2 批起被静默丢弃（5000 只进 4000），**不报错** | 断言每片 `rowsRead == rowsLoaded` 且总数 == 源端 |
| 补数 JDBC URL 硬编码 `serverTimezone=UTC` | TIMESTAMP 整体 +8 小时，行数完全正确 | 断言源端与 Doris 的时间**逐字节相同** |
| 核对 JDBC URL 库名加反引号 | `Unknown database` ，核对直接失败 | 断言核对能连上两侧并跑完 |
| 截断扫描未排序 | 各取任意 N 行 → 报 50/50 假差异 | 断言截断时干净数据 0 差异、且标记「未完整核对」 |

另外断言「核对真的能发现差异」：注入删 1 键 / 加 1 键 / 改 1 字段后必须精确报 `1/1/1`
（否则「0 差异」毫无意义）。

然后跑 **B20 补数闭环**（共 47 项断言）：按差异键补数 → 复核应得到「缺失 0 / 字段 0 / 多余 1」
（多余键补数删不掉，是有意的期望值）→ 人工删除多余键后全量归零。
这一步同时守护「说明不被执行状态覆盖」：断言说明来自 `notes` 而不是 `message`。

最后跑**表级映射（ADR-0060）**：源表 `t_busiform` 写到**改了名**的目标表 `t_order_master`
（列也改名：`busi_name → order_name`），12 项断言。关键的两条是反证：

- Doris 里**不存在**同名 `t_busiform` 表 → 上面的行数说明数据真写进了改名后的表；
- 核对按任务的 `route.sinkTable` 找目标表 → 若它错用源表名，Doris 查不到表会直接失败。

再跑 **断点续跑演练**：目标表 note 故意建成 VARCHAR(8)，某片放一条超长值制造**真实失败** →
断言 `PARTIAL`（只那一片失败）→ 修数据 → `retry-failed` → 断言只重跑失败片
（成功片 attempts/rowsLoaded 不变）且目标行数完整。

## 前置条件

- Docker（起 MySQL 8.0 与临时 mysql 客户端）
- Java 21+（`JAVA_HOME` 或 PATH 里的 `java`）
- Python 3（只用标准库）
- 一个**可写的 Doris 测试集群**（脚本只操作 `dataark_e2e` 库，结束即 DROP）
- 首次运行需要 Maven（构建平台 jar）；已有 `backend/dataark-server/target/dataark-server.jar` 则跳过

## 用法

```bash
export DORIS_HOST=10.0.0.10          # Doris FE
export DORIS_PORT=9030               # MySQL 协议端口
export DORIS_HTTP_PORT=8030          # Stream Load 用的 HTTP 端口
export DORIS_USER=root
export DORIS_PWD=***                 # 只从环境变量读，脚本与仓库不含任何密码
bash tests/e2e/run.sh
```

可选覆盖：`E2E_MYSQL_PORT`（默认 13306）、`E2E_API_PORT`（默认 18099）、`E2E_MYSQL_PWD`。

## 它会做什么

1. 起隔离 MySQL 容器，建表并造 5000 行（含 `1.50` 这类小数与跨 8 天的时间）；
2. 在 Doris 建 `dataark_e2e.orders`（`UNIQUE KEY`）；
3. 起平台 jar（独立 SQLite + 仅测试用主密钥，端口 `E2E_API_PORT`）；
4. 通过 API 建数据源、任务，跑补数（4 片 / 每批 1000 行）并断言；
5. 跑四轮核对：全量、截断、单日范围、注入差异后；
6. 跑补数闭环：按差异键补数（`KEYS` 模式）→ 复核 → 人工清理多余键 → 再复核归零；
7. 跑表级映射：`t_busiform → t_order_master`（不同表名 + 列改名）补数 + 核对，并反证 Doris 无同名表；
8. 跑断点续跑：制造真实单分片失败 → 修复 → 只重试失败分片；
9. 清理：删容器、DROP Doris 库、复核 `dataark%` 库计数为 0、删临时目录（**失败也会清理**，`trap` 保证）。

退出码：`0` 全部通过；非 0 表示有断言失败（失败项会逐条列出）。

## 注意

- 这是**真实写入**的测试：只允许对测试集群、且只操作 `dataark_e2e` 库；脚本结束会 DROP 该库。
- 不要把 `DORIS_PWD` 写进任何文件、命令历史或 CI 日志（CI 用 secret 注入环境变量）。
- 数据量 5000 行是刻意选的：能覆盖多分片多批次（label 缺陷只在多批次时出现），又能在 1 分钟内跑完。
  大表耗时基线见 DEVELOPMENT-PROGRESS.md 附录 A B24。
