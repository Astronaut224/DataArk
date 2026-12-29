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
  /** 输入模式：BUILDER（默认，旧任务缺省）/ SQL（批次 S 受限 SQL 输入）。 */
  inputMode?: 'BUILDER' | 'SQL'
  /** SQL 模式原文（回显/审计；执行仍只读服务端派生的 AST）。 */
  sqlText?: string
}

export interface EtlSqlCapability {
  enabled: boolean
  syntax: string
  forbidden: { code: string; text: string }[]
}

/** 能力清单：函数白名单与限制**以服务端为准**，前端不重复维护。 */
export interface EtlCapabilities {
  enabled: boolean
  functions: { name: string; arity: number; arguments: string[] }[]
  types: string[]
  limits: { decimalPrecision: number; roundScale: number; astVersion: number; sampleRows: number }
  forbidden: { code: string; text: string }[]
  sql?: EtlSqlCapability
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
  /** SQL 模式下的 1-based 位置（可得时）。 */
  position?: number | null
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

/**
 * 影响预览结果（P5）。
 *
 * 数字全部来自服务端两侧 COUNT：前端不做估算，也不把"估不出来"显示成 0。
 */
export interface EtlImpactResult {
  /** 源表总行数；-1 = 未能估算 */
  sourceRows: number
  /** 满足过滤条件的行数（无过滤时等于 sourceRows） */
  matchedRows: number
  /** 会被过滤掉的行数（-1 = 未估算） */
  filteredOutRows: number
  /** 目标表当前行数 */
  sinkRows: number
  /** 收紧后预计删除的目标行数（≤0 表示不会删） */
  estimatedDeleted: number
  /** NONE / WARN / DANGER / UNKNOWN */
  risk: 'NONE' | 'WARN' | 'DANGER' | 'UNKNOWN'
  /** 人话结论（服务端生成，前端直接展示） */
  message: string
  /** false 表示计数没跑成：此时所有数字都不可信 */
  estimated: boolean
  filterText?: string | null
}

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
  sql?: {
    normalizedSql: string | null
    outputs: {
      sinkColumn: string
      sourceColumn: string | null
      cdcText: string
      mysqlText: string
      type: string | null
      nullable: boolean
      computed: boolean
    }[]
    filter: { cdcText: string; mysqlText: string } | null
  } | null
}

/** 试算请求。 */
export interface EtlValidatePayload {
  sourceDatasourceId: string
  sinkDatasourceId: string
  sourceTable: string
  sinkTable: string
  computedColumns?: { sinkColumn: string; expression: ExpressionNode; comment?: string }[]
  filter?: { expression: ExpressionNode }
  expressionAstVersion?: number
  sampleTrial?: boolean
  sampleLimit?: number
  inputMode?: 'BUILDER' | 'SQL'
  sqlText?: string
}

/** T07 表级编辑方式转换请求（只读，不落库）。 */
export interface EtlConvertPayload {
  sourceDatasourceId: string
  sinkDatasourceId: string
  sourceTable: string
  sinkTable: string
  targetMode: 'BUILDER' | 'SQL'
  columns: { sourceColumn: string; sinkColumn: string }[]
  etl: EtlTableConfig
}

/** T07 转换结果：problems 非空时不得应用 route。 */
export interface EtlConvertResult {
  route: {
    sourceTable: string
    sinkTable: string
    columns: { sourceColumn: string; sinkColumn: string }[]
    etl: EtlTableConfig | null
  } | null
  normalizedSql: string | null
  problems: EtlProblem[]
}

/** 状态文案：**未验证不许说成通过**。 */
export const ETL_STATUS_TEXT: Record<EtlValidateStatus, string> = {
  PASSED: '校验通过',
  FAILED: '校验未通过',
  L4_UNAVAILABLE: '未验证（缺少引擎编译校验）',
  UNVERIFIED: '未验证',
}

/** ETL 规则发布：四种存量处理策略（GL7 §6.3.1）。 */
export type EtlPublishStrategy = 'INCREMENTAL_ONLY' | 'RANGE_RECOMPUTE' | 'FULL_RECOMPUTE' | 'HOLD'

/** 一项变更（由服务端分类，前端不自己判断风险等级）。 */
export interface EtlChange {
  scope: string
  kind: string
  severity: 'NORMAL' | 'HIGH'
  detail: string
}

/** 发布预览/发布结果。 */
export interface EtlPublishView {
  record: {
    id: string
    taskId: string
    taskVersion: number
    strategy: EtlPublishStrategy
    rangeColumn?: string | null
    rangeStart?: string | null
    rangeEnd?: string | null
    changeSummary?: string | null
    riskLevel: 'NONE' | 'HIGH'
    riskAcknowledged: boolean
    mixedRules: boolean
    backfillJobId?: string | null
    note?: string | null
    decidedBy?: string | null
    decidedAt: string
  }
  changes: EtlChange[]
  /** 任务当前是否处于混合口径 */
  mixed: boolean
  mixedReason?: string | null
  /** 过滤变化时的受影响行数预估（服务端生成） */
  estimate?: string | null
}

/** 混合口径状态（任务详情页常驻提示）。 */
export interface EtlPublishState {
  mixed: boolean
  sinceVersion?: number | null
  sinceAt?: string | null
  reason?: string | null
  /** 限制说明：混合口径是整任务级近似判断 */
  limitation: string
}
