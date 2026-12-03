export type DataSourceType = 'MYSQL' | 'DORIS'
export type DataSourceStatus = 'UNKNOWN' | 'UP' | 'DOWN'
export type ProbeStatus = 'PASS' | 'FAIL' | 'SKIPPED'

/** 数据源视图：后端不会返回密码或密文。 */
export interface DataSource {
  id: string
  name: string
  type: DataSourceType
  host: string
  port: number
  httpPort?: number
  database?: string
  username: string
  status: DataSourceStatus
  lastCheckedAt?: string
  configVersion: number
  description?: string
  createdAt: string
  updatedAt: string
  secretConfigured: boolean
  /**
   * 能力分项（V0.3.0）。
   *
   * 只有 `jdbc` 与 Doris 的 `streamLoad` 有真实探测来源；`cdc` 恒为 `NOT_TESTED`，
   * 因为平台没有 binlog 读取权限探测——不要把它渲染成"可用"。
   */
  capabilities?: DataSourceCapabilities
  /**
   * 源库服务器时区（如 `GMT+08:00`）。
   *
   * 为空表示提交 CDC 任务时由后端自动探测；填了则不再探测。
   * 时区必须与源库一致，否则 Debezium 校验失败、作业启动即崩溃（2026-12-03 现场事故）。
   */
  timeZone?: string | null
}

/** 单项能力状态 */
export type CapabilityState = 'OK' | 'FAILED' | 'NOT_TESTED'

export interface DataSourceCapabilities {
  jdbc: CapabilityState
  cdc: CapabilityState
  streamLoad: CapabilityState
  checkedAt?: string | null
}

export const CAPABILITY_LABEL: Record<CapabilityState, string> = {
  OK: '可用',
  FAILED: '失败',
  NOT_TESTED: '未检测',
}

export const CAPABILITY_TAG: Record<CapabilityState, 'success' | 'danger' | 'info'> = {
  OK: 'success',
  FAILED: 'danger',
  NOT_TESTED: 'info',
}

/** 新建/修改请求体。修改时 password 留空表示不改变原密码。 */
export interface DataSourcePayload {
  name: string
  type: DataSourceType
  host: string
  port?: number
  httpPort?: number
  database?: string
  username: string
  password?: string
  description?: string
  /** 源库时区；留空 = 提交时自动探测。不接受 CST 这类有歧义的缩写。 */
  timeZone?: string
}

export interface ProbeStep {
  name: string
  status: ProbeStatus
  detail: string
  durationMs: number
}

export interface ConnectionTestResult {
  success: boolean
  summary: string
  serverVersion?: string
  steps: ProbeStep[]
  checkedAt: string
}

/**
 * 单列取值区间：补数/核对「一键填充区间」用。
 *
 * `suggestedEnd` 已按**左闭右开** +1（整数）/ +1 秒（时间），直接填进表单不会漏最后一行。
 */
export interface TableBounds {
  table: string
  column: string
  kind: 'NUMBER' | 'TIME' | 'OTHER'
  min: string | null
  max: string | null
  suggestedStart: string | null
  suggestedEnd: string | null
  rowCount?: number | null
}

export const DATA_SOURCE_TYPE_LABELS: Record<DataSourceType, string> = {
  MYSQL: 'MySQL',
  DORIS: 'Doris',
}

export const DATA_SOURCE_STATUS_LABELS: Record<DataSourceStatus, string> = {
  UNKNOWN: '未测试',
  UP: '可用',
  DOWN: '不可用',
}

export const DATA_SOURCE_STATUS_TAG_TYPE: Record<DataSourceStatus, 'info' | 'success' | 'danger'> = {
  UNKNOWN: 'info',
  UP: 'success',
  DOWN: 'danger',
}
