# tests/etl-p2-engine — P2 实时 ETL 真机验证

用**平台自己的渲染链路**（`ExpressionCompiler` + `TransformRenderer`）产出的 `projection` 与 `filter`
跑真实 Flink CDC 3.7.0，验证 P2 的 ETL 集成确实可用，而不是"YAML 能生成"就算完成。

## 验证内容

| 项 | 断言 |
|---|---|
| 计算列 | `ROUND(amount / 2, 2)`、`qty * qty`（整数提升）、`UPPER(s1)`、`CASE WHEN` 真实落库 |
| 值正确性 | 每个计算列与 MySQL 用**同一份渲染文本**算出的值逐格一致 |
| 行过滤 | `filter: (qty > 0)` 生效：`qty<=0` 的行不出现，其余行正常写入 |
| 不串扰 | 同库另一张**无 ETL** 的表仍按原路径完整同步（2 行） |

## 实测结果（2026-12-10）

```
jobId=6d13baaa9080bfa464390c11c0e2a702
状态=RUNNING ETL 表行数=4（期望 4：qty>0）
对照表（无 ETL）行数=2（期望 2）
结论：全部一致，且过滤生效      # 4 行 × 7 列逐格比对
```

平台渲染出的 transform（真机跑通的那一份）：

```yaml
projection: "id, qty, status, ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2) AS c_amount,
             (CAST(qty AS BIGINT) * CAST(qty AS BIGINT)) AS c_qty_big, UPPER(s1) AS c_upper,
             CASE WHEN (qty > 0) THEN CAST('pos' AS VARCHAR(4)) WHEN (qty = 0) THEN 'zero'
             ELSE CAST('neg' AS VARCHAR(4)) END AS c_case"
filter: "(CAST(qty AS BIGINT) > CAST(0 AS BIGINT))"
```

## 跑法

```bash
# A. 有 JDK
DORIS_PWD=<口令> JAVA_HOME_DIR=<jdk> bash tests/etl-p2-engine/run.sh
# B. 无 JDK（服务器）：先在有 JDK 的机器上渲染
java -cp "backend/dataark-engine/target/classes:<out>" EtlRunner > rendered.txt
DORIS_PWD=<口令> E2E_P2_RENDERED_FILE=rendered.txt bash tests/etl-p2-engine/run.sh
```

脚本自建隔离 MySQL（tmpfs）+ Doris 库，跑完全部清理；行数断言全部**轮询到收敛**再判定，
空结果集直接判失败（不允许零行通过）。
