export type DataSourceType = 'MYSQL' | 'DORIS'
export type DataSourceStatus = 'UNKNOWN' | 'UP' | 'DOWN'
export type ProbeStatus = 'PASS' | 'WARN' | 'FAIL' | 'SKIPPED'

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
   * 能力分项（V0.3.0，CDC 于 2026-12-03 起有真实探测）。
   *
   * `jdbc` 来自 JDBC 步骤；Doris 的 `streamLoad` 来自 FE HTTP 端口；
   * `cdc` 来自「CDC 权限预检 + binlog 配置预检」（任一步 WARN 即 FAILED）；
   * 旧明细、未测试或非 MySQL 时才为 `NOT_TESTED`——不要把它渲染成"可用"。
   */
  capabilities?: DataSourceCapabilities
  /**
   * 源库服务器时区（如 `GMT+08:00`）。
   *
   * 为空表示提交 CDC 任务时由后端自动探测；填了则不再探测。
   * 时区必须与源库一致，否则 Debezium 校验失败、作业启动即崩溃（2026-12-03 现场事故）。
   */
  timeZone?: string | null
  /**
   * 快照加锁策略：`NONE` = 快照不加锁（免 RELOAD），空/缺省 = 默认加锁。
   *
   * 只对 MySQL 源库有意义；开启后生成的 YAML 会带 `debezium.snapshot.locking.mode: none`。
   */
  snapshotLockingMode?: string | null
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
  /** `NONE` = 快照不加锁（免 RELOAD）；空串 = 默认加锁。仅 MySQL 有效。 */
  snapshotLockingMode?: string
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
  /** MySQL 的 CDC 就绪报告（权限 + binlog 配置）；Doris 或旧数据为 null */
  cdcReadiness?: CdcReadiness | null
}

/** 单条权限的判定结论 */
export type GrantState = 'GRANTED' | 'MISSING' | 'UNKNOWN'

export interface PrivilegeCheck {
  privilege: string
  state: GrantState
  /** 当前配置下是否必需（开启「快照不加锁」后 RELOAD 变为非必需） */
  required: boolean
  purpose: string
  /** 判定依据：授权文本 / 实测结果（冲突时以实测为准） */
  evidence: string
}

export type BinlogSeverity = 'OK' | 'WARNING' | 'BLOCKER' | 'UNKNOWN'

export interface BinlogCheck {
  variable: string
  actual: string
  expected: string
  severity: BinlogSeverity
  /** 是否必须改配置文件并重启 mysqld（动态项为 false） */
  needsRestart: boolean
  remedy: string
}

/**
 * CDC 就绪报告。
 *
 * `blockers` 是「不解决就跑不起来」的条目；`notes` 是代价与替代方案的说明
 * （例如「快照不加锁后 RELOAD 不再要求，但快照不保证时间点一致」）。
 */
export interface CdcReadiness {
  privileges: PrivilegeCheck[]
  binlogChecks: BinlogCheck[]
  grantStatements: string[]
  blockers: string[]
  notes: string[]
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
