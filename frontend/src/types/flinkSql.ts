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
