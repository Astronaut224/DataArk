export type FlinkSqlStatus = 'PASSED' | 'FAILED' | 'L4_UNAVAILABLE' | 'UNVERIFIED'

export interface FlinkSqlCapabilities {
  phase: string
  types: string[]
  functions: string[]
  operators: string[]
  projections: string[]
  forbidden: string[]
  limits: {
    maxSqlLength: number
    tableCount: number
    parallelism: number
    projectionItems: number
  }
  engine: {
    flink: string
    flinkCdc: string
    dorisConnector: string
  }
  expressionsSupported: boolean
  whereSupported: boolean
}

export interface FlinkSqlProblem {
  code: string
  field: string
  message: string
  suggestion: string
  position?: number | null
}

export interface FlinkSqlStage {
  name: 'static' | 'l4' | string
  executed: boolean
  passed: boolean
  detail: string
}

export interface FlinkSqlL4View {
  available: boolean
  compiled: boolean
  detail: string
}

export interface FlinkSqlValidateResult {
  status: FlinkSqlStatus
  stages: FlinkSqlStage[]
  problems: FlinkSqlProblem[]
  capabilities: FlinkSqlCapabilities
  previewSql?: string | null
  l4: FlinkSqlL4View
}

export interface FlinkSqlValidatePayload {
  sourceDatasourceId: string
  leftTable: string
  rightTable: string
  sinkDatasourceId: string
  sinkTable: string
  sqlText: string
}

export interface FlinkSqlQueryTableRef {
  database: string
  table: string
  alias: string
}

export interface FlinkSqlJoinCondition {
  leftColumn: string
  rightColumn: string
}

export interface FlinkSqlProjection {
  sourceAlias: string
  sourceColumn: string
  targetColumn: string
}

/** 服务端派生并校验通过的规范化查询模型（执行真源）。 */
export interface FlinkSqlQueryModel {
  left: FlinkSqlQueryTableRef
  right: FlinkSqlQueryTableRef
  joinConditions: FlinkSqlJoinCondition[]
  projections: FlinkSqlProjection[]
}

/** 不可变版本快照（不含凭据；previewSql 口令固定掩码）。 */
export interface FlinkSqlTaskSpec {
  rulesVersion: number
  sourceDatasourceId: string
  sinkDatasourceId: string
  sourceDatabase: string
  sinkDatabase: string
  leftTable: string
  rightTable: string
  sinkTable: string
  leftServerId: string
  rightServerId: string
  labelPrefix: string
  sqlText: string
  queryModel: FlinkSqlQueryModel
  previewSql: string
  leftFingerprint: string
  rightFingerprint: string
  targetFingerprint: string
}

export interface FlinkSqlTask {
  id: string
  name: string
  description?: string | null
  sourceDatasourceId: string
  sinkDatasourceId: string
  currentVersion: number
  leftServerId: string
  rightServerId: string
  createdBy: string
  createdAt: string
  updatedAt: string
  latestChecksum: string
  currentVersionCreatedAt: string
  currentVersionCreatedBy: string
  spec: FlinkSqlTaskSpec
}

export type FlinkSqlRunStatus =
  | 'SUBMITTING'
  | 'RUNNING'
  | 'STOPPING'
  | 'STOPPED'
  | 'CANCELED'
  | 'FAILED'
  | 'FINISHED'

/** 一次 Flink SQL 运行（脱敏摘要，不含 SQL/口令/专属集群管理端点）。 */
export interface FlinkSqlRun {
  id: string
  taskId: string
  taskName: string
  taskVersion: number
  jobId?: string | null
  jobName: string
  status: FlinkSqlRunStatus
  trigger: string
  parallelism: number
  message?: string | null
  flinkState?: string | null
  clusterId?: string | null
  createdBy: string
  createdAt: string
  startedAt?: string | null
  endedAt?: string | null
  updatedAt: string
}

export interface FlinkSqlTaskVersion {
  version: number
  checksum: string
  createdAt: string
  createdBy: string
  sqlPreviewMasked?: string | null
  spec: FlinkSqlTaskSpec
}

/** 只提交用户可编辑原始输入；派生字段/校验结论/server-id 由服务端生成。 */
export interface FlinkSqlSaveTaskPayload {
  name: string
  description?: string | null
  sourceDatasourceId: string
  leftTable: string
  rightTable: string
  sinkDatasourceId: string
  sinkTable: string
  sqlText: string
}
