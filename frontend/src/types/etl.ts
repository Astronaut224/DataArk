/**
 * 实时 ETL 的数据结构。
 *
 * 铁律：**AST JSON 是执行配置的唯一真实来源**；`expressionText` 只是后端渲染出来的只读预览，
 * 前端永远不要自己拼 SQL 文本，也不要把预览文本当作提交内容。
 */

/** 表达式节点（与后端 `ExpressionJson` 一一对应；未知 type 会被后端拒绝）。 */
export type ExpressionNode =
  | { type: 'column'; name: string }
  | { type: 'literal'; kind: 'number' | 'text'; value: string }
  | {
      type: 'cast'
      operand: ExpressionNode
      target: 'INT' | 'BIGINT' | 'DECIMAL' | 'VARCHAR'
      precision?: number
      scale?: number
      length?: number
    }
  | { type: 'call'; function: 'ROUND' | 'UPPER'; arguments: ExpressionNode[] }
  | {
      type: 'binary'
      operator:
        | 'ADD'
        | 'SUBTRACT'
        | 'MULTIPLY'
        | 'DIVIDE'
        | 'EQ'
        | 'NE'
        | 'LT'
        | 'LE'
        | 'GT'
        | 'GE'
        | 'AND'
        | 'OR'
      left: ExpressionNode
      right: ExpressionNode
    }
  | {
      type: 'case'
      branches: { when: ExpressionNode; then: ExpressionNode }[]
      otherwise?: ExpressionNode
    }

/** 一个计算列。 */
export interface ComputedColumnConfig {
  sinkColumn: string
  expression: ExpressionNode
  /** 后端渲染的只读预览（展示用）。 */
  expressionText?: string
}

/** 单表 ETL 配置。 */
export interface EtlTableConfig {
  computedColumns: ComputedColumnConfig[]
  filter?: { expression: ExpressionNode; expressionText?: string }
  expressionAstVersion?: number
}

/** 能力清单：函数白名单与限制**以服务端为准**，前端不重复维护。 */
export interface EtlCapabilities {
  enabled: boolean
  functions: { name: string; arity: number; arguments: string[] }[]
  types: string[]
  limits: { decimalPrecision: number; roundScale: number; astVersion: number; sampleRows: number }
  forbidden: { code: string; text: string }[]
}

/** 校验阶段。 */
export interface EtlStage {
  name: 'static' | 'compile' | 'trial'
  executed: boolean
  passed: boolean
  detail: string
}

/** 结构化问题：码 + 字段 + 原因 + 建议。 */
export interface EtlProblem {
  code: string
  field: string | null
  message: string
  suggestion: string
}

/** 试算行。 */
export interface EtlTrialRow {
  source: Record<string, unknown>
  computed: Record<string, unknown>
  filterPassed: boolean | null
}

/** 试算结果。 */
export interface EtlTrial {
  sourceColumns: string[]
  computedColumns: string[]
  rows: EtlTrialRow[]
  truncated: boolean
  warnings: string[]
}

/**
 * 校验结论四态，**不可折叠**：
 * 通过 / 失败 / L4 不可用（未验证）/ 未执行验证。
 */
export type EtlValidateStatus = 'PASSED' | 'FAILED' | 'L4_UNAVAILABLE' | 'UNVERIFIED'

/** 校验响应。 */
export interface EtlValidateResult {
  status: EtlValidateStatus
  stages: EtlStage[]
  problems: EtlProblem[]
  columns: {
    sinkColumn: string
    cdcText: string
    mysqlText: string
    type: string
    nullable: boolean
  }[]
  filter: { cdcText: string; mysqlText: string } | null
  l4: { available: boolean; compiled: boolean; detail: string }
  trial: EtlTrial | null
}

/** 试算请求。 */
export interface EtlValidatePayload {
  sourceDatasourceId: string
  sinkDatasourceId: string
  sourceTable: string
  sinkTable: string
  computedColumns: { sinkColumn: string; expression: ExpressionNode; comment?: string }[]
  filter?: { expression: ExpressionNode }
  expressionAstVersion?: number
  sampleTrial?: boolean
  sampleLimit?: number
}

/** 状态文案：**未验证不许说成通过**。 */
export const ETL_STATUS_TEXT: Record<EtlValidateStatus, string> = {
  PASSED: '校验通过',
  FAILED: '校验未通过',
  L4_UNAVAILABLE: '未验证（缺少引擎编译校验）',
  UNVERIFIED: '未验证',
}
