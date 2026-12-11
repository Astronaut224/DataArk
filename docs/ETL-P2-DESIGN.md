# 实时 ETL 接入设计（P2）

> 状态：**设计待评审**（本文件不含已合并的 P2 代码改动）
> 上游：[ETL-PLAN](ETL-PLAN.md) §6.14（P1 已交付的表达式引擎）、[ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)
> 结论先行：**P2 不新增数据库列、不改既有任务字段语义、不动无 ETL 任务的 YAML 字节**；
> ETL 能力由独立开关默认关闭，生产任务在 G 门禁通过前不可开启。

---

## 0. 一句话方案

把 P1 的 `ExpressionCompiler` 作为**唯一入口**接进「保存校验 → 版本快照 → YAML 生成 → 提交」这条既有链路：

```
前端结构化配置
   └─(AST JSON)→ spec_json（新字段，缺失即 ETL 关闭）
                     │
                     ├─ 保存时：读源表结构 → ExpressionCompiler（类型校验 + 双渲染 + L4）
                     │            → 读 Doris 目标表 → 目标列类型/容量校验
                     └─ 提交时：TaskSpecAssembler 用**同一份** AST 渲染
                                  → FlinkCdcYamlGenerator 输出 transform.projection / filter
```

## 1. 任务模型扩展方案

### 1.1 字段清单（全部落在 `spec_json`，不加表列）

`TaskSpecDocument`（`backend/dataark-server/src/main/java/com/dataark/server/task/spec/TaskSpecDocument.java`）新增两个字段：

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `etlEnabled` | boolean | `false` | 任务级总开关。**缺失即 false**：旧任务天然是"未启用 ETL" |
| `etlRulesVersion` | int | `1` | **规则格式版本**（不是任务版本）。将来 AST 结构变化时用它做迁移判定 |

`TableRouteSpec`（表级）新增一个字段：

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `etl` | object | `null` | 该表的计算列与过滤条件；`null`/缺失 = 该表不做 ETL |

`etl` 对象结构：

| 字段 | 类型 | 说明 |
|---|---|---|
| `computedColumns` | array | 计算列列表，按顺序参与 projection |
| `filter` | object\|null | 是否保留该行；`null` = 不过滤 |
| `expressionAstVersion` | int | 默认 `1`，单条表达式的 AST 结构版本 |

`computedColumns[]` 元素：

| 字段 | 类型 | 说明 |
|---|---|---|
| `sinkColumn` | string | 目标列名（**必须已存在于预建的 Doris 表**，不自动建列/改列） |
| `expression` | object | **AST JSON**（不是 SQL 文本）——见 1.2 |
| `expressionText` | string\|null | 保存时由 AST 反渲染得到的**只读预览**（CDC 侧写法），仅用于展示与审计 |
| `comment` | string\|null | 可选备注 |

`filter` 元素：`{ "expression": <AST JSON>, "expressionText": "..." }`。

### 1.2 为什么持久化 AST 而不是文本

ADR-0061 决策 1 已经定了"AST 不是字符串"。落到存储上同理：

- **文本会在下次解析时被重新解释**：解析器将来放宽/收紧语法，同一个字符串的含义可能变化，
  历史版本快照就失去了"当时校验通过"的意义；
- **AST JSON 是显式结构**：节点集合就是白名单，未知节点直接反序列化失败，
  不会出现"文本能解析但语义已变"；
- 文本只作**展示**（`expressionText`），保存时由 AST 渲染生成，前端不提交文本。

AST JSON 形状与 P1 的 `Expression` 密封接口一一对应（示例）：

```json
{
  "type": "call",
  "function": "ROUND",
  "arguments": [
    { "type": "binary", "operator": "DIVIDE",
      "left": { "type": "column", "name": "amount" },
      "right": { "type": "literal", "value": "2" } },
    { "type": "literal", "value": "2" }
  ]
}
```

> 设计约束：反序列化必须**白名单驱动**（`type` 只允许 `column|literal|cast|call|binary|case`），
> 未知 `type`/未知 `function` 一律报错，不允许"尽力而为"。

### 1.3 兼容性设计（关键）

沿用仓库已有的兼容手法（`TaskSpecDocument` 现在就靠"旧快照缺字段 → 默认值"兼容
`sharedTableWriteAcknowledged`、`partialColumnUpdate`）：

| 场景 | 行为 |
|---|---|
| 旧 `spec_json` 无 `etlEnabled` | 反序列化为 `false` → **ETL 关闭**，走原路径 |
| 旧 `spec_json` 无 `etlRulesVersion` | 视为 `1` |
| 旧 `routes[]` 无 `etl` | 该表不做 ETL |
| 新代码读旧任务再保存 | 若不启用 ETL，**不会**写入 `etl` 字段（保持快照最小、diff 干净） |
| 旧代码读新快照（回滚场景） | Jackson 默认忽略未知字段 → 能读，但会**丢 ETL 配置**；因此**回滚必须同时回滚到 ETL 关闭的版本**（在发布说明写明） |

`TaskSpecDocument` 保留现有全部构造器（含逐个兼容构造），只新增一个带 `etlEnabled/etlRulesVersion`
的规范构造器，**既有调用点一行不改**。

## 2. 数据库迁移方案

### 2.1 结论：P2 **不需要任何 DDL**

理由：

1. 配置全部进 `spec_json`（`TEXT`，无结构约束），天然可扩展；
2. `sync_task_version` 的不可变约束（`BEFORE UPDATE` 触发器）不动——新配置就是**新版本行**；
3. `sync_task` 只存元信息与 `current_version` 指针，**不加列**，避免"同一事实两处存"
   （一旦加 `etl_enabled` 列，就要处理"列与快照不一致"的一致性问题）。

**因此不产生 `V035__*.sql`。** 这是刻意的取舍：少一次迁移，就少一次线上 DDL 风险。

### 2.2 迁移前后数据示例

迁移前（现有任务，v3）：

```json
{ "sourceDatasourceId": "ds-1", "sinkDatasourceId": "ds-2",
  "sourceTables": ["shop.orders"],
  "routes": [{ "sourceTable": "shop.orders", "sinkTable": "ods.orders",
               "columns": [{ "sourceColumn": "order_no", "sinkColumn": "order_code" }] }],
  "parallelism": 1, "schemaChangeBehavior": "lenient", "serverId": "5400-5404" }
```

迁移后**读出来再存**（未启用 ETL，字段不落盘，除版本号外内容不变）：

```json
{ "...": "同上，无 etlEnabled / 无 routes[].etl" }
```

启用 ETL 后（v4）新增部分：

```json
{
  "etlEnabled": true,
  "etlRulesVersion": 1,
  "routes": [{
    "sourceTable": "shop.orders",
    "sinkTable": "ods.orders",
    "columns": [{ "sourceColumn": "order_no", "sinkColumn": "order_code" }],
    "etl": {
      "expressionAstVersion": 1,
      "computedColumns": [
        { "sinkColumn": "amount_yuan",
          "expression": { "type": "call", "function": "ROUND", "arguments": [
            { "type": "binary", "operator": "DIVIDE",
              "left": { "type": "column", "name": "amount" },
              "right": { "type": "column", "name": "rate" } },
            { "type": "literal", "value": "2" } ] },
          "expressionText": "ROUND((amount / rate), 2)" } ],
      "filter": { "expression": { "type": "binary", "operator": "GT",
                    "left": { "type": "column", "name": "qty" },
                    "right": { "type": "literal", "value": "0" } },
                  "expressionText": "(qty > 0)" }
    }
  }]
}
```

### 2.3 迁移验证（不写 DDL 也要验）

| 用例 | 断言 |
|---|---|
| 旧快照反序列化 | `etlEnabled=false`、`routes[].etl=null`，渲染 YAML **与改造前逐字节相同** |
| 旧快照读→存 | 除 `version`/`created_at`/`checksum` 外 JSON 语义等价（不含新增空字段） |
| 新快照回滚读 | 旧代码可启动（未知字段被忽略），且**明确记录**"会丢 ETL 配置" |
| `etlRulesVersion=99` | 保存时拒绝：`不支持的规则版本`，不允许猜测 |

## 3. 新旧任务兼容及默认行为

| 维度 | 默认行为 |
|---|---|
| ETL 关闭（含所有旧任务） | 不生成 `transform`（除非已有字段映射）、不调用表达式引擎、不调 L4、不读源表结构 |
| YAML | 与 P1 前**逐字节一致**（用既有 `FlinkCdcYamlGeneratorTest` 金样对照） |
| 运行路径 | 完全走现有 `TaskRunService` 逻辑，无新增分支 |
| 性能 | 保存/提交路径无额外 IO（仅 ETL 开启时才读元数据） |
| 失败影响面 | 表达式引擎/L4 的任何异常都被收敛为本次保存失败，**不影响其它任务** |

## 4. API 与前后端数据结构调整

### 4.1 API 变更（只增不改）

| 接口 | 变更 |
|---|---|
| `POST /api/v1/tasks`、`PUT /api/v1/tasks/{id}` | 请求体新增可选 `etlEnabled`、`routes[].etl`；**不传即关闭** |
| `GET /api/v1/tasks/{id}` | 响应回显 `etlEnabled` 与 `routes[].etl`（含 `expressionText` 供展示） |
| `POST /api/v1/tasks/{id}/etl/validate` | **新增**：试算/校验（返回推断类型、CDC 文本、MySQL 文本、L1–L4 结论、问题码） |
| `GET /api/v1/tasks/{id}/versions/{v}` | 保持不变（快照本身已含 ETL 配置） |

错误响应沿用现有 `ApiException` + `ErrorCodes`，新增错误码段：

| 码 | 含义 |
|---|---|
| `ETL_DISABLED` | 功能开关关闭（403） |
| `ETL_EXPRESSION_INVALID` | 表达式校验失败（400，body 带 `problems[]`，每项 `{code,message}`） |
| `ETL_TARGET_MISMATCH` | 目标列缺失/类型不兼容（400） |
| `ETL_L4_UNAVAILABLE` | L4 不可用且策略为 required（409，提示"未验证，不能保存"） |

### 4.2 前后端数据结构

前端（Vue 3 + TS）新增类型：

```ts
interface EtlComputedColumn { sinkColumn: string; expression: ExpressionNode; expressionText?: string }
interface EtlTableConfig { computedColumns: EtlComputedColumn[]; filter?: ExpressionNode }
type ExpressionNode =
  | { type: 'column'; name: string }
  | { type: 'literal'; value: string }
  | { type: 'cast'; operand: ExpressionNode; target: 'INT'|'BIGINT'|'DECIMAL'|'VARCHAR'; precision?: number; scale?: number; length?: number }
  | { type: 'call'; function: 'ROUND'|'UPPER'; arguments: ExpressionNode[] }
  | { type: 'binary'; operator: '+'|'-'|'*'|'/'|'='|'<>'|'<'|'<='|'>'|'>='|'AND'|'OR'; left: ExpressionNode; right: ExpressionNode }
  | { type: 'case'; branches: { when: ExpressionNode; then: ExpressionNode }[]; otherwise?: ExpressionNode }
```

> 前端**不生成 SQL 文本**；`expressionText` 只读、由后端返回。

## 5. Flink CDC YAML 集成方案

### 5.1 引擎 spec 扩展（保持旧构造器）

`TableTransform` 目前是 `(sourceTable, columns)`。扩展为：

```java
public record TableTransform(String sourceTable,
                             List<ColumnProjection> columns,
                             List<ComputedColumn> computedColumns,   // 新增，默认 List.of()
                             String filter) {                        // 新增，默认 null
    public TableTransform(String sourceTable, List<ColumnProjection> columns) { ... } // 保留
}
```

`ComputedColumn(sinkColumn, cdcExpressionText, mysqlExpressionText)`：**两侧文本都在装配期算好**，
渲染器只知道文本、不知道 AST，避免 YAML 生成器反向依赖表达式引擎。

### 5.2 AST → YAML 的执行顺序（与 P0 实测一致）

实测结论（ETL-PLAN §6.13.4）：**projection 先对每一行求值，filter 在其后**。

因此生成规则：

1. `projection` 依次输出：字段映射列（可改名）→ 计算列（`表达式 AS 目标列`）；
2. `filter` 单独一行输出（`transform[].filter`）；
3. **表达式必须对全表所有行可计算**——校验阶段不看 filter，不能靠过滤规避空值/除零；
4. **filter 只允许引用源列**：`filter` 能否引用计算列**未验证**，本期直接拒绝（错误码见 §4.1）。

YAML 片段示例：

```yaml
transform:
  - source-table: "shop.orders"
    projection: "order_no AS order_code, id, ROUND((amount / rate), 2) AS amount_yuan"
    filter: "(qty > 0)"
```

### 5.3 字段映射 / 计算列 / 过滤的字段与主键约束

| 校验 | 规则 | 依据 |
|---|---|---|
| 目标列存在 | 计算列的 `sinkColumn` 必须存在于**预建的** Doris 表；缺失即拒绝（不自动建列/改列） | ADR-0061 决策 7（D3） |
| 类型容量 | 用 `SqlType.canHold(目标类型, 推断类型)`；不允许静默截断 | P1 `TypeChecker.checkTarget` |
| 主键列 | 不允许把主键列改写成计算列（会导致 upsert 语义错乱） | 新增校验 |
| 字段数一致性 | 字段映射 + 计算列不得重复 `sinkColumn` | 新增校验 |
| 全列直通 vs 选列 | 一旦有计算列，`projection` 必须显式列全（沿用现有 `TableTransforms` 语义） | 现有行为 |

> 目标表结构通过既有 `MetadataReader.readTable`（`ColumnInfo.dataType/nullable/columnKey`）读取，
> 与源表读取同一套只读元数据通道，不新增连接方式。

### 5.4 如何保证"无 ETL 任务 YAML 完全兼容"

三层保证：

1. **代码路径**：`computedColumns.isEmpty() && filter == null` 时，`projection()` 与 `filter` 输出逻辑与现在完全相同；
2. **金样测试**：把现有 `FlinkCdcYamlGeneratorTest` 的期望 YAML 提成 fixture，改造前后逐字节比对（含
   `transform` 存在/不存在、改名/不改名、`sequenceColumn`、`partial_columns` 四种组合）；
3. **契约测试**：对 `spec_json` 的旧样本做"读→装配→生成 YAML→与基线 hash 比对"。

### 5.5 必须真机验证（不能只看 YAML 生成成功）

| 验证项 | 方法 | 判定 |
|---|---|---|
| ETL YAML 真能跑 | 提交到真实 CDC 3.7.0 + Doris，源表插数据 | 作业 RUNNING 且目标行数收敛 |
| 计算列值正确 | 同一表达式用 MySQL 侧渲染文本算一遍对照 | 逐行逐列一致 |
| filter 语义（当前状态过滤） | 更新一行使其不匹配 → 目标值变化符合"保留最后匹配值"语义 | 与 §6.4 口径一致 |
| filter 引用计算列 | 提交后观察是否报错 | **用于把 §5.2 第 4 条从"未验证"升级为结论** |

## 6. ETL 任务生命周期

### 6.1 版本与变更

| 动作 | 版本行为 |
|---|---|
| 首次保存 / 每次保存 | 新建版本行（现有行为），`current_version` 前进 |
| 仅改名称/描述 | 也新建版本（现状如此，不为 ETL 特例） |
| ETL 配置变更 | 同"保存" → **新版本**；旧版本永远可查、可回滚 |

### 6.2 运行中修改配置

**不做热更新**。规则：

1. 运行中的作业**不感知**新版本，继续用启动时绑定的版本；
2. 界面显式提示"当前运行版本 v3，最新版本 v4，需停止后重新提交才会生效"；
3. 允许"停止 → 重新提交"，但见 6.3 的 savepoint 约束。

### 6.3 Savepoint / Checkpoint 与规则版本

| 变更类型 | 能否从 savepoint 恢复 | 依据 |
|---|---|---|
| 仅改 pipeline 名称/并行度 | 可以（现有能力） | 现状 |
| 改字段映射 / 计算列 / filter | **默认不允许恢复**，必须重新快照 | transform 变化会改变算子拓扑与 schema，恢复语义未验证 |
| ETL 关→开、开→关 | 同上 | 同上 |

> 这条是**保守假设，未验证**。P2 用一条专门实验判定：同一 savepoint 恢复改变 projection 的作业，
> 观察是否报 schema 不兼容 / 数据错位。结论出来前按"不允许恢复"执行（宁可重跑快照，不可静默错位）。
> 重新快照意味着**需要补数**：由 P3 的补数流程承接，界面必须提示。

### 6.4 失败恢复

- 运行记录（`sync_task_run`）**记录启动时使用的版本号**（若现在没记，P2 补上），保证"重启也用同一版本"；
- 作业重启（Flink 内部重试）不改变版本；
- 版本被删除是不可能的（不可变 + 触发器），所以不存在"重启找不到配置"。

### 6.5 启动失败的定位路径

| 症状 | 阶段 | 定位手段 |
|---|---|---|
| 保存即失败 | 表达式/L1–L4 | 返回 `problems[]`（问题码 + 中文说明） |
| 提交生成失败 | YAML/装配 | `yaml_preview` + 问题码 |
| 作业提交成功但立刻 FAILED | 连接器/目标库 | Flink 异常栈 + Doris ErrorURL（见 ETL-PLAN §6.12） |
| 作业 RESTARTING 循环 | 运行期数据质量 | checkpoint `failed/restored` 计数 + ErrorURL |
| 目标列缺失/类型不符 | 目标表 | 保存期已拦；若运行期 schema 变更则按 `schema.change.behavior` 处理 |

## 7. 功能开关与生产隔离

| 开关 | 位置 | 默认 | 作用 |
|---|---|---|---|
| `dataark.etl.enabled` | `application.yml` / 环境变量 `DATAARK_ETL_ENABLED` | **false** | 总开关：关时接口 403、前端入口隐藏、引擎不加载 L4 |
| `dataark.etl.l4.mode` | 同上 | `required` | `required`：L4 不可用即拒绝保存；`off`：仅开发环境用，界面必须显示"未验证" |
| 任务级 `etlEnabled` | `spec_json` | false | 单任务开关 |

隔离保证：

1. **开关关闭时，代码路径与现在完全一致**（不读元数据、不加载 CDC jar、不生成 transform）；
2. ETL 作业与普通同步任务走同一个提交入口，**不引入新的执行引擎**；
3. 生产保护：P4/G 通过前，`dataark.etl.enabled` 在生产环境保持 `false`；
   发布检查单里加一条"生产环境该键必须为 false"，用启动日志打印实际生效值（不打印敏感信息）。

## 8. 测试用例与验收标准

### 8.1 单元/组件（不依赖真机）

| 组 | 用例 | 数量目标 |
|---|---|---|
| 模型兼容 | 旧 JSON 反序列化默认值、读→存幂等、未知 `etlRulesVersion` 拒绝 | 8 |
| AST JSON | 6 类节点往返、未知 type/function 拒绝、深度/长度上限 | 10 |
| 装配 | 字段映射+计算列组合、重复 sinkColumn、主键列改写拒绝 | 8 |
| YAML | 无 ETL 金样字节一致（4 组合）、有 ETL 输出结构、filter 只含源列 | 10 |
| 开关 | 关闭时 403 + 不触发元数据读取 | 4 |

### 8.2 真机（隔离环境）

| 用例 | 判定 |
|---|---|
| 计算列 + filter 全链路 | 作业 RUNNING，目标行数收敛，逐行逐列与 MySQL 对照一致 |
| 更新行导致 filter 不匹配 | 目标值符合"最后匹配值"语义（P4 前只记录行为，不做产品承诺） |
| filter 引用计算列 | 得到"支持/不支持"的确定结论并回写文档 |
| 无 ETL 任务回归 | 现有 `e2e-cdc` 19 项断言全绿 |
| 保存point 跨 transform 恢复 | 得到"能否恢复"的确定结论 |

### 8.3 P2 验收标准

1. 旧任务：不重配、不迁移、YAML 逐字节一致、`e2e-cdc` 全绿；
2. 新能力：计算列/CAST/ROUND/UPPER/CASE/受限过滤在真机可用，且值正确；
3. 非法表达式/禁止项/未验证组合在**保存期**被拦（不进入提交）；
4. 开关关闭时接口 403 且无副作用；
5. 引擎与后端既有测试全绿（当前 135 + 650）；
6. 真机测试后资源清零（容器/库/作业）。

## 9. 工作量评估与依赖

| 工作项 | 人日 |
|---|---|
| 模型 + AST JSON 编解码 + 兼容 | 2 |
| 保存校验（源表/目标表元数据 → ExpressionCompiler → 问题码） | 2 |
| 引擎 spec 扩展 + YAML 生成 + 金样测试 | 1.5 |
| 提交/运行记录绑定版本 + 生命周期提示 | 1 |
| 开关 + 生产隔离 + 启动日志 | 0.5 |
| 前端最小配置面板（计算列/过滤/试算） | 2.5 |
| 真机验证（含 4 条实验）+ 回归 | 1.5 |
| **合计** | **11（区间 8–12）** |

依赖：P1 引擎（已完成）；`MetadataReader`（已有）；Doris 目标表预建（已有实践）；无新第三方依赖。

## 10. Metaspace / 类加载器排查结论

### 10.1 结论（分两类，不混为一谈）

**A. 平台侧（`dataark-server`）：有真实泄漏，已定位并修复**

- 位置：P1 的 `CdcClasspathL4Validator` 采取"每个实例一个 `URLClassLoader`"，且从不关闭；
- 实测（`tests/etl-l4/LoaderProbe`，服务端容器内 JRE，仅做编译校验、不提交作业）：

| 场景 | Metaspace | 已加载类 | 卸载类 |
|---|---|---|---|
| 基线 | 0.6 MB | 884 | 0 |
| 每轮新建 validator × 25 | **477.7 MB** | **78,659** | **0** |
| 复用同一 validator × 25 | 496.7 MB → **持平** | 78,715 → **持平** | 0 |

  → 每新建一个 loader 约 **19 MB / 3,100 个类**，且 `System.gc()` 后 `unloadedClasses=0`
  （CDC/Janino 的静态缓存持有 loader 引用，回收不掉）。

- 修复：抽出 `CdcClassLoaderCache`，**按"CDC 目录 + Flink 目录"进程级复用**，失败结果也缓存；
  `CdcClasspathL4Validator` 改为向缓存取 loader。
- 复测（同样 25 轮、每轮新建 validator）：Metaspace **25.5 MB 持平**、类数 **5,353 持平** → 泄漏关闭，
  只剩一次性固定成本。
- 回归：`CdcClassLoaderCacheTest` 5 个用例（同键共享、路径归一化、失败也缓存、不同目录不串、两实例只建一个）。

**B. 引擎侧（Flink JobManager / TaskManager）：**已取得测量数据**，并确认存在真实类滞留**

2026-12-11 用 REST 指标实测（`tests/etl-p2-engine/metaspace-baseline.sh`，指标名
`Status.JVM.Memory.Metaspace.Used` / `Status.JVM.ClassLoader.Classes{Loaded,Unloaded}`；
此前判断"拿不到指标"是**错的**——`/metrics` 不可用，但 `/jobmanager/metrics` 与
`/taskmanagers/{id}/metrics` 可用）：

| 时点 | JM Metaspace / 已加载 / 已卸载 | TM Metaspace / 已加载 / 已卸载 |
|---|---|---|
| 基线 | 226.4 MB / 39,370 / 573 | 167.7 MB / 29,749 / 401 |
| 第 1 轮（提交+取消后） | 246.7 MB / 42,695 / 573 | 187.2 MB / 33,235 / 895 |
| 第 2 轮（提交失败） | **0.0 MB / 8,845 / 0（进程已重启）** | 187.6 MB / 33,359 / 895 |
| 第 3 轮（提交+取消后） | 79.6 MB / 15,380 / 0 | 210.3 MB / 37,222 / 895 |

读出来的三条事实：

1. **每次提交+取消，JM 与 TM 各涨约 20 MB、约 3.4k 个类**；
2. **TM 的 `ClassesUnloaded` 在 895 上一动不动**（Loaded 从 29,749 涨到 37,222）——
   作业被取消后，它的用户代码类**没有及时卸载**，这是**真实的类滞留**，不能归因为"测试环境资源不足"；
3. **两者 Metaspace 上限都是 256 MB**（`Max=268435456`）。JM 基线就已用 226 MB（88%），
   所以只要再提交两三次就必然触顶；测量期间 JM 确实重启了一次
   （`restarts` 4 → 5，`started=2026-12-11T00:46`，`OOMKilled=false`，与
   `-XX:+ExitOnOutOfMemoryError` 的 JVM 级退出吻合）。

**结论**：这不是"P1 的 server 侧 loader 泄漏"（那部分已修复并复测持平），
而是 **Flink CDC 每次提交都会新建 user-code classloader、取消后未及时释放**，
叠加 256 MB 上限导致 OOM。**该项未解决**，也不允许用"加大 Metaspace"或"定期重启"掩盖。

### 10.3 处理计划（不许只靠"加大 metaspace"掩盖）

| 步骤 | 内容 | 产出 |
|---|---|---|
| 1 | 给 JM/TM 打开可观测性：配置 `metrics.reporter` 或用同一 JDK 版本临时挂 `jcmd`（只在测试环境，不改生产） | 能读到 `Metaspace.Used` 与类加载器数 |
| 2 | 基线测量：空载 → 提交/取消 5 次 → 记录曲线（**有界**，一次不超过 5 个作业，随时可停） | 每次提交的增量（MB/类数） |
| 3 | **已完成（2026-12-11）**：判定为**真滞留**（TM unloaded 不涨、每轮 +3.4k 类），下一步查 Flink CDC 侧 `LibraryCacheManager`/`flink-cdc-*` 静态缓存与 CLI 提交方式（`flink-cdc.sh` 每次新起 client JVM） | 结论：真滞留，未解决 |
| 4 | 配置建议：按测得峰值给 `-XX:MaxMetaspaceSize`（或 `jobmanager.memory.jvm-metaspace.size`），并保留 30% 余量；**配置调整必须有数据支撑** | 变更单 |
| 5 | 长期：把"连续提交 N 次后 metaspace/loader 数不增长"纳入 G 门禁的长稳压测项 | G 门禁条目 |

**当前约束（遵守你的要求）**：在做完步骤 1–3 之前，**不扩大**反复提交真实作业的集成测试规模；
P2 的真机验证限制为每轮 ≤ 5 个作业、跑完即清理。

## 11. G 门禁的量化定义

> 现状问题：ETL-PLAN 里 G 只是一行字。这里给出可执行定义。

**G = 生产可靠性门禁**，由 5 组量化检查组成，**全部通过**才允许 ETL 对生产任务开放。

| 编号 | 检查 | 量化标准 |
|---|---|---|
| G1 | 长稳 | 连续运行 **≥ 72 小时**，无 FAILED、无 RESTARTING；checkpoint 成功率 ≥ 99%，端到端延迟 p99 ≤ 60s |
| G2 | 一致性 | 三路（实时/补数/核对）在同一数据快照上：实时与补数逐键一致率 100%；核对报告 0 差异；**重复投递 1000 条不产生重复行/重复值** |
| G3 | 故障恢复 | 人为 kill TM、重启 JM、断网 60s 各 3 次：作业自动恢复，目标端**零丢行、零重复**（按主键计数 + checksum 校验） |
| G4 | 资源上限 | 10M 行基线：作业稳定后 metaspace/loader 数在 24h 内波动 ≤ 5%；连续提交/取消 20 次后 metaspace 增量 ≤ 10%；server 堆无增长趋势 |
| G5 | 可观测 | 四类"没进去"可区分（业务过滤/表达式异常/Doris 数据质量/导入失败）；`指标不可获取` 显示为"不可用"而非 0；告警可触发且有处置手册 |

附：G 通过前，`dataark.etl.enabled` 在生产必须为 `false`；开关状态写入启动日志与 `/api/v1/health` 的扩展字段（只读）。

## 12. 需要你确认的点（只有 3 个）

| # | 决策点 | 我的建议 |
|---|---|---|
| 1 | **savepoint 跨 transform 恢复**：默认禁止恢复、强制重新快照（会触发补数） | 采纳（宁可重跑，不可静默错位），P2 用实验验证后再放宽 |
| 2 | **filter 引用计算列**：本期直接拒绝（未验证） | 采纳，P2 实验后再决定是否开放 |
| 3 | **是否给 JM/TM 加可观测性配置**（只在测试环境） | 采纳（不加就永远无法区分"资源不足"与"真泄漏"） |

---

## 附：本设计涉及但不改动的既有能力

- 字段映射（`ColumnProjection`）、route 推导、`partial_columns`、`sequence` 列、冲突检测（ADR-0047）；
- 版本不可变与审计（`sync_task_version` 触发器）；
- 主键/sequence/软删除语义（P4 才继续）。
