# tests/etl-l4 — 表达式离线编译校验（L4）

用 **Flink CDC 自己的解析器 + 编译器**判断表达式能否编译执行，不提交作业、不连源库。

P1 已把这条能力做成产品代码：`com.dataark.engine.etl.CdcClasspathL4Validator`
（运行时从部署目录加载 CDC jar，反射调用；**不新增 Maven 依赖**，见下）。

## 两个入口

| 文件 | 用途 |
|---|---|
| `L4Probe.java` | P0 的最小探针：手工构造投影，证明"离线编译可行"（6 条断言） |
| `L4Check.java` | P1 适配器验收：直连断言 5 条（2 过 3 拒）+ 端到端 6 条（`ExpressionCompiler` 全链路） |

## 实测结果（2026-12-10）

`L4Probe`：6/6 通过（DECIMAL*INT / DECIMAL*double / 未知列 被拒；正确写法编译通过）。

`L4Check`：11/11 通过——

```
== A) 适配器直连
[PASS] 正确：ROUND(amount / CAST(2 AS DECIMAL(12,4)), 2)   available=true compiled=true
[PASS] 正确：整数提升后的乘法                              available=true compiled=true
[PASS] 坑1：ROUND(price * qty, 2)                        available=true compiled=false
[PASS] 坑1变体：price * 1.06                             available=true compiled=false
[PASS] 未知列：UPPER(no_such_col)                         available=true compiled=false
== B) 端到端（平台渲染的写法必须可编译）
[PASS] ROUND(amount / 2, 2)  cdc=ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)
[PASS] qty * qty             cdc=(CAST(qty AS BIGINT) * CAST(qty AS BIGINT))
[PASS] CAST(qty AS DECIMAL(20,4)) / UPPER(status) / CASE ... / ROUND(d1 / d2, 2)
```

## 为什么是"运行时加载"而不是编译期依赖

`dataark-engine/pom.xml` 明确写着「Flink CDC 通过 YAML 契约对接，不引入其 Java 依赖」。
所以 L4 用独立 `URLClassLoader` 从 `DATAARK_ENGINE_FLINK_CDC_HOME`（默认取 `/opt/flink-cdc`）
加载 jar，反射调用 `TransformParser.generateProjectionColumns` 与
`TransformExpressionCompiler.compileExpression`。

两个实测踩点（代码里都有注释）：

1. Janino 用**线程上下文类加载器**解析符号，不设置会报 `Could not load ...AiFunctions`；
2. 编译 key 的参数名必须是 `$0..$n` + **`__time_zone__` / `__epoch_time__`**，少一个报 `Unknown variable or type "$0"`；
3. 输出列类型必须用调用方给的**推断类型**，用"第一个原始列"去猜会报
   `Assignment conversion not possible`。

## 跑法

```bash
# 1) 编译驱动（需要 JDK）
javac -cp backend/dataark-engine/target/classes -d /tmp/l4 tests/etl-l4/L4Check.java
# 2) 在装了 CDC 的机器上跑（容器里有 JRE 即可）
java -cp "/path/engine-classes.jar:/tmp/l4" L4Check /opt/flink-cdc /opt/flink
```

## 重要

- **L4 不可用时返回 `available=false`，绝不等于通过**——调用方必须把它显示为"未校验"（`E200`）；
- L4 只校验 CDC 侧；MySQL 侧可执行性由 L3（源库试算）负责，两者互不替代。
