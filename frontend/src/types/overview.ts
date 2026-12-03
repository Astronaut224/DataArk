/**
 * 运行总览与运行日志的类型（V0.3.0）。
 *
 * 与后端 `OverviewSummary` 一一对应。**所有指标都带 state**：界面必须能区分
 * "数值是 0" 与 "平台没有这个数据"，否则就会出现"假装正常"的首页。
 */
export type MetricState = 'OK' | 'NOT_AVAILABLE' | 'NOT_CONFIGURED' | 'NOT_TESTED'

export interface MetricValue<T> {
  value: T | null
  state: MetricState
  unit?: string | null
  definition?: string | null
  reason?: string | null
}

export interface TaskStats {
  total: number
  running: number
  queued: number
  failed: number
  stopped: number
}

export interface DatasourceStats {
  total: number
  mysql: number
  doris: number
  up: number
  down: number
  unknown: number
}

export interface ReconcileStats {
  checked: number | null
  passed: number | null
  failed: number | null
  lastFinishedAt: string | null
  state: MetricState
}

export interface BackfillStats {
  active: number | null
  failedShards: number | null
  state: MetricState
}

export interface Capacity {
  configured: boolean
  slotsTotal: number
  slotsAvailable: number
  slotBudget: number
  slotsInUse: number
  queuedRuns: number
  message: string
  cpuCores: number
  physicalMemoryMb: number
  freeMemoryMb: number
  minFreeMemoryMb: number
  memoryKnown: boolean
}

export interface OverviewRunItem {
  id: string
  taskId: string
  taskName: string
  status: string
  trigger: string
  message: string | null
  createdAt: string
  startedAt: string | null
  endedAt: string | null
}

export interface AbnormalTask {
  taskId: string
  taskName: string
  lastRunStatus: string
  lastRunAt: string
  message: string | null
}

export interface ReconcileItem {
  jobId: string
  taskId: string
  taskName: string
  status: string
  finishedAt: string | null
}

export interface BackfillItem {
  jobId: string
  taskId: string
  taskName: string | null
  status: string
  updatedAt: string
}

export interface OverviewSummary {
  /** 本次聚合时刻：每次请求都会前进，**不代表数据新** */
  collectedAt: string
  /**
   * 最近一条指标采样的时间（"数据时间"）。
   *
   * <p>与 `collectedAt` 分开显示：采集停摆时本字段会停住，而 `collectedAt` 仍在走。
   * 后端 `non_null` 序列化下"没有采样"时该字段整个缺失（undefined）。
   */
  dataAsOf?: string
  window: string
  tasks: TaskStats
  abnormalTaskCount: number
  datasources: DatasourceStats
  reconciliation: ReconcileStats
  backfill: BackfillStats
  capacity: Capacity | null
  capacityState: MetricState
  metrics: {
    processedRows: MetricValue<number>
    cdcLagSeconds: MetricValue<number>
    throughputTrend: { state: MetricState; points: { at: string; rows: number }[]; reason: string }
    /** 最近一次 checkpoint 耗时（毫秒）；尚未完成过 checkpoint 时为 null */
    checkpointDuration: MetricValue<number>
    /** 源算子软背压毫秒数；0 是有效值（无背压） */
    backpressure: MetricValue<number>
  }
  /** 指标采集自身的健康状态：连续失败时必须显式报警，不能让指标悄悄停更 */
  metricsCollection: {
    state: 'OK' | 'DEGRADED' | 'NOT_COLLECTING'
    consecutiveFailures: number
    lastSuccessAt?: string | null
    lastError?: string | null
  }
  recentRuns: OverviewRunItem[]
  abnormalTasks: AbnormalTask[]
  recentReconciliations: ReconcileItem[]
  recentBackfills: BackfillItem[]
}
