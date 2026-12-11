# tests/etl-p1-engine — 用平台渲染器跑真实引擎（P1 验收）

证明的不是"CDC 能不能算"，而是**平台渲染出来的写法**在真实 Flink CDC 上可执行，
且与 MySQL 用同一份渲染文本算出的结果逐列一致。

## 为什么必须这样验

P0 实测过一类事故：表达式在 MySQL 上完全合法，在 CDC 上**运行期**才崩
（`DECIMAL * INT`、字面量 `1.06` 编成 double）。单测只能证明"我们的类型规则自洽"，
证明不了"渲染出的文本引擎真的认"。所以这一层必须拿真引擎跑。

## 它抓到的两个真问题（都在 P1 修掉了）

| 问题 | 现象 | 修法 |
|---|---|---|
| MySQL `CAST` 方言不同 | MySQL 不认 `CAST(x AS BIGINT)` / `AS VARCHAR(n)`，报 ERROR 1064；CDC/Calcite 只认这两个 | `MysqlRenderer` 单独映射类型名：整数→`SIGNED`、字符串→`CHAR(n)` |
| 校验通过但渲染用了未规范化的 AST | `ROUND(amount / 2, 2)` 渲染成 `(amount / 2)`，插入的 CAST 被丢掉，CDC 报 `divides(BigDecimal, int)` 无匹配 | `TypeChecker` 用规范化后的参数重建 `Call` 节点 |

两条都是"看起来对、跑起来错"，只有真引擎能暴露。

## 跑法

需要一台装了 Flink CDC 的机器（本仓库的现场测试环境即可）。

**A. 有 JDK 的机器（开发机）**

```bash
cd backend && mvn -o -q -pl dataark-engine compile
DORIS_PWD=<doris-root-口令> JAVA_HOME_DIR=<jdk目录> bash tests/etl-p1-engine/run.sh
```

**B. 没有 JDK 的机器（服务器/容器宿主）**

先在别处把 `RenderRunner` 跑出来（它只依赖 `dataark-engine` 的类）：

```bash
javac -cp backend/dataark-engine/target/classes -d <out> tests/etl-p1-engine/RenderRunner.java
java  -cp "backend/dataark-engine/target/classes:<out>" RenderRunner > rendered.txt
```

把 `rendered.txt` 与 `run.sh` 拷到目标机，然后：

```bash
DORIS_PWD=<口令> E2E_P1_RENDERED_FILE=/path/rendered.txt bash tests/etl-p1-engine/run.sh
```

两种模式的共同点：投影文本一定来自 `com.dataark.engine.etl.ExpressionCompiler`，不手抄。

## 覆盖范围

列直通、整数提升（`qty*qty` → BIGINT）、`CAST`、`ROUND`、除法（`ROUND(a/b,n)`）、`UPPER`、`CASE`，
共 10 个目标列 × 7 行数据（含 `2000000000*2` 溢出边界）。

## 实测结果（2026-12-10）

```
结论：全部一致（7 行 × 10 列）
状态=RUNNING 目标行数=7
```

其中 `2000000000 * 2 = 4000000000`（BIGINT 提升生效，未回绕），
`ROUND(d1 / d2, 2)` 与 MySQL 逐行一致。

## 脚本行为

建隔离 MySQL（tmpfs）+ Doris 库 → 提交 1 个真实作业 → 逐列比对 → **跑完全部清理**。
比对若出现"空结果集"直接判失败（不允许零行通过）。
