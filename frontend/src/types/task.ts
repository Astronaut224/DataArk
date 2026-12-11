import type { EtlTableConfig } from './etl'
/** 任务状态：T005 只表达“是否启用”，运行状态在 T006 的 run 中。 */
export type TaskStatus = 'ENABLED' | 'DISABLED'

export interface ColumnMapping {
  sourceColumn: string
  sinkColumn: string
}


export interface TableRouteSpec {
  sourceTable: string
  sinkTable: string
  /**
   * 字段映射：**只放要同步的列**。
   * 空数组 = 全列直通（由源表结构与 SELECT 决定），非空 = 只同步这些列（生成 projection）。
   */
  columns: ColumnMapping[]
  /**
   * ETL 配置（计算列 + 过滤）。
   *
   * 缺省表示该表不做 ETL；旧任务读出来就是缺省，**不需要重新配置**。
   * AST JSON 是唯一真实来源，`expressionText` 只是预览。
   */
  etl?: EtlTableConfig
}

export interface TaskDatasourceRef {
  id: string
  name: string
  type: string
  database?: string
}

/** 任务视图（列表/详情）：后端不返回任何密码。 */
export interface SyncTask {
  id: string
  name: string
  description?: string
  source: TaskDatasourceRef | null
  sink: TaskDatasourceRef | null
  status: TaskStatus
  currentVersion: number
  parallelism: number
  schemaChangeBehavior: string
  serverId?: string
  sequenceColumn?: string
  /** 是否开启 Doris 部分列更新（只同步部分列时必须开启，否则未同步列会被覆盖） */
  partialColumnUpdate?: boolean
  /** 是否确认接受「与其它任务写同一张表的重叠列」（有重叠而未确认时保存会被拒） */
  sharedTableWriteAcknowledged?: boolean
  tables: TableRouteSpec[]
  /** 保存/查询时发现的风险提示（同表部分列写入重叠等），不是错误 */
  warnings?: string[]
  latestChecksum?: string
  createdAt: string
  updatedAt: string
  /** 是否启用实时 ETL（旧任务缺省为 false）。 */
  etlEnabled?: boolean
}

export interface TaskVersion {
  version: number
  checksum: string
  createdAt: string
  createdBy: string
  parallelism: number
  schemaChangeBehavior: string
  serverId?: string
  sequenceColumn?: string
  tables: TableRouteSpec[]
  yamlPreview?: string
}

/** 新建/修改请求体：修改 = 产生新版本（全量替换）。 */
export interface TaskPayload {
  name: string
  description?: string
  sourceDatasourceId: string
  sinkDatasourceId: string
  tables: TableRouteSpec[]
  parallelism?: number
  schemaChangeBehavior?: string
  serverId?: string
  sequenceColumn?: string
  partialColumnUpdate?: boolean
  sharedTableWriteAcknowledged?: boolean
  /**
   * 是否启用实时 ETL。
   *
   * 缺省等同 false；启用还要求服务端开关 `dataark.etl.enabled=true`，否则接口 403。
   */
  etlEnabled?: boolean
}

export interface TaskValidationResult {
  valid: boolean
  problems: string[]
  yamlPreview?: string
  /** 不阻断保存、但必须知道的风险（如同表另一个任务写了重叠的列） */
  warnings?: string[]
}

/** schema change 行为的中文说明（与后端引擎白名单一致）。 */
export const SCHEMA_CHANGE_OPTIONS: { value: string; label: string; hint: string }[] = [
  { value: 'lenient', label: '宽松（默认）', hint: '结构变更尽量自动跟进，失败时告警但不中断' },
  { value: 'evolve', label: '演进', hint: '自动在 Doris 侧新增列，保持同步' },
  { value: 'ignore', label: '忽略', hint: '忽略源端结构变更' },
  { value: 'exception', label: '报错', hint: '遇到结构变更直接失败，最严格' },
]

/** 运行状态（与后端 RunStatus 对齐）。 */
export type RunStatus =
  | 'QUEUED'
  | 'SUBMITTING'
  | 'RUNNING'
  | 'STOPPING'
  | 'STOPPED'
  | 'CANCELED'
  | 'FAILED'
  | 'FINISHED'

/** 一次提交/恢复的运行记录。 */
/** 保存点状态（B03）：ACTIVE 可用 / DELETING 删除中 / DELETED 已删 / FAILED 删除失败。 */
export type SavepointStatus = 'ACTIVE' | 'DELETING' | 'DELETED' | 'FAILED'

/** 一个已登记的保存点（B03）。 */
export interface SavepointView {
  id: number
  taskId: string
  runId?: string
  path: string
  status: SavepointStatus
  message?: string
  createdAt: string
  deletedAt?: string
  /** 正被活跃运行使用：此时不允许删除（删了下一次升级可能无法回滚） */
  inUse: boolean
}

/**
 * 编排状态（B18/ADR-0031）：「暂停实时 → 补数 → 恢复」。
 *
 * 两个失败态含义不同，前端不能混为一谈：
 * - FAILED_BACKFILL：补数没跑成，但**实时已恢复**（不断流），可重跑补数；
 * - FAILED_RESUME：恢复失败，**同步当前没在跑**，需要立刻处理。
 */
export type OrchestrationStatus =
  | 'PENDING'
  | 'PAUSING'
  | 'PAUSED'
  | 'BACKFILLING'
  | 'BACKFILL_DONE'
  | 'RESUMING'
  | 'SUCCEEDED'
  | 'FAILED_BACKFILL'
  | 'FAILED_RESUME'
  | 'CANCELED'

export const ORCHESTRATION_STATUS_LABEL: Record<OrchestrationStatus, string> = {
  PENDING: '待确认',
  PAUSING: '正在停止实时',
  PAUSED: '实时已停止',
  BACKFILLING: '补数执行中',
  BACKFILL_DONE: '补数完成',
  RESUMING: '正在恢复实时',
  SUCCEEDED: '已完成',
  FAILED_BACKFILL: '补数失败（实时已恢复）',
  FAILED_RESUME: '恢复失败（同步未运行）',
  CANCELED: '已取消',
}

/** 进度条语义：给用户一个"走到第几步"的直觉，纯展示，不参与判断。 */
export const ORCHESTRATION_STATUS_TAG: Record<OrchestrationStatus, string> = {
  PENDING: 'info',
  PAUSING: 'warning',
  PAUSED: 'warning',
  BACKFILLING: 'primary',
  BACKFILL_DONE: 'primary',
  RESUMING: 'warning',
  SUCCEEDED: 'success',
  FAILED_BACKFILL: 'danger',
  FAILED_RESUME: 'danger',
  CANCELED: 'info',
}

/** 一次编排（B18）。 */
export interface OrchestrationView {
  id: string
  taskId: string
  taskVersion: number
  status: OrchestrationStatus
  pausedRunId?: string
  savepointPath?: string
  backfillJobId?: string
  resumeRunId?: string
  message?: string
  createdAt: string
  updatedAt: string
  finishedAt?: string
  active: boolean
}

/** 创建编排的补数参数（与后端 CreateBackfillRequest 对齐）。 */
export interface OrchestrationPayload {
  tableName: string
  mode: 'KEY' | 'TIME'
  rangeColumn: string
  rangeStart: string
  rangeEnd: string
  shardCount?: number
  batchSize?: number
}

export interface RunView {
  /** B16：排队序号（只在排队时有值，越小越先被调度）。 */
  queueSeq?: number
  id: string
  taskId: string
  taskName: string
  taskVersion: number
  jobId?: string
  status: RunStatus
  /**
   * Flink 原始作业状态（RUNNING / RESTARTING / FAILING …）。
   *
   * <p>`status` 把 RESTARTING 归入 RUNNING，所以必须看这个字段才能发现"崩溃重启中"。
   */
  flinkState?: string | null
  trigger: 'SUBMIT' | 'RESUME'
  parallelism?: number
  savepointPath?: string
  /** B18：停止时只拿到 triggerId、路径还没出来时，巡检凭它续查 */
  savepointTriggerId?: string
  message?: string
  createdAt: string
  startedAt?: string
  endedAt?: string
  updatedAt: string
}

/**
 * 任务维度的实时指标（V0.3.2）。
 *
 * 口径与首页总览一致：processedRows 是**窗口内** Source 读取行数增量，
 * 不是"新增目标行数"；所以界面必须把 `window` 一起显示出来。
 */
export interface TaskMetricsView {
  taskId: string
  /** 窗口标识（1h/24h/7d），必须显示，否则 0 会被误读成"从没同步过" */
  window: string
  available: boolean
  processedRows?: number
  /** 最近一次 CDC 延迟（毫秒） */
  cdcLagMs?: number
  /** 该延迟的采样时间（过时读数要提示） */
  cdcLagAt?: string
  /** 最近一次 checkpoint 耗时（毫秒） */
  checkpointMs?: number
  throughput: { bucket: string; rows: number }[]
}

/**
 * checkpoint 状态视图（V0.3.1）。
 *
 * `available === false` 表示后端还没采到（引擎未配置 / 作业刚启动 / 作业已结束），
 * 界面要显示"未采集"，不能把 null 画成 0。
 */
export interface CheckpointView {
  runId?: string
  taskId: string
  available: boolean
  /** NONE=还没做过 checkpoint，HEALTHY=正常，FAILING=有失败且没成功过 */
  status: 'NONE' | 'HEALTHY' | 'FAILING'
  completed?: number
  failed?: number
  restored?: number
  inProgress?: number
  total?: number
  lastId?: number
  lastSizeBytes?: number
  /** 后端已格式化好的大小（如 "1.8 KB"），前端直接显示 */
  lastSizeText?: string
  lastDurationMs?: number
  /** 后端已格式化好的耗时（如 "19 ms"） */
  lastDurationText?: string
  lastCompletedAt?: string
  /** 落盘路径（file:/... 或 hdfs:/...），排障时最有用 */
  externalPath?: string
  collectedAt?: string
}

export const RUN_STATUS_LABEL: Record<RunStatus, string> = {
  QUEUED: '排队中',
  SUBMITTING: '提交中',
  RUNNING: '运行中',
  STOPPING: '停止中',
  STOPPED: '已停止',
  CANCELED: '已取消',
  FAILED: '失败',
  FINISHED: '已结束',
}

export const RUN_STATUS_TAG: Record<RunStatus, 'success' | 'info' | 'warning' | 'danger'> = {
  QUEUED: 'warning',
  SUBMITTING: 'warning',
  RUNNING: 'success',
  STOPPING: 'warning',
  STOPPED: 'info',
  CANCELED: 'info',
  FAILED: 'danger',
  FINISHED: 'info',
}

// ---------------------------------------------------------------- 补数（T007）

export type BackfillStatus = 'PLANNED' | 'RUNNING' | 'SUCCEEDED' | 'PARTIAL' | 'FAILED' | 'CANCELED'
export type BackfillShardStatus = 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED'

export interface BackfillJob {
  id: string
  taskId: string
  taskName: string
  taskVersion: number
  tableName: string
  sinkTable: string
  mode: 'TIME' | 'KEY' | 'KEYS'
  rangeColumn: string
  /** KEYS 模式下无起止值（后端允许为空） */
  rangeStart?: string
  rangeEnd?: string
  /** 作业说明（如「覆盖 N 个差异键、多余键补不了」）；执行期不被 message 覆盖 */
  notes?: string
  shardCount: number
  batchSize: number
  maxAttempts: number
  status: BackfillStatus
  cancelRequested: boolean
  totalShards: number
  succeededShards: number
  failedShards: number
  rowsLoaded: number
  message?: string
  createdAt: string
  startedAt?: string
  endedAt?: string
  updatedAt: string
}

export interface BackfillShard {
  shardIndex: number
  predicate: string
  status: BackfillShardStatus
  attempts: number
  rowsRead: number
  rowsLoaded: number
  lastError?: string
}

export interface BackfillPayload {
  tableName: string
  mode: 'TIME' | 'KEY' | 'KEYS'
  rangeColumn: string
  /** KEYS 模式下无起止值（后端允许为空） */
  rangeStart?: string
  rangeEnd?: string
  /** 作业说明（如「覆盖 N 个差异键、多余键补不了」）；执行期不被 message 覆盖 */
  notes?: string
  shardCount: number
  batchSize: number
  maxAttempts: number
}

export const BACKFILL_STATUS_LABEL: Record<BackfillStatus, string> = {
  PLANNED: '排队中',
  RUNNING: '执行中',
  SUCCEEDED: '全部成功',
  PARTIAL: '部分成功',
  FAILED: '失败',
  CANCELED: '已取消',
}

export const BACKFILL_STATUS_TAG: Record<BackfillStatus, 'success' | 'info' | 'warning' | 'danger'> = {
  PLANNED: 'info',
  RUNNING: 'warning',
  SUCCEEDED: 'success',
  PARTIAL: 'warning',
  FAILED: 'danger',
  CANCELED: 'info',
}

export const SHARD_STATUS_LABEL: Record<BackfillShardStatus, string> = {
  PENDING: '待执行',
  RUNNING: '执行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  SKIPPED: '已跳过',
}

/** 集群容量与排队情况（B01）。 */
export interface CapacityView {
  configured: boolean
  slotsTotal: number
  slotsAvailable: number
  slotBudget: number
  slotsInUse: number
  queuedRuns: number
  message: string
  /** B16：集群 CPU 核数合计；0 表示未取到。 */
  cpuCores: number
  /** B16：集群物理内存合计 MiB；0 表示未取到。 */
  physicalMemoryMb: number
  /** B16：集群未分配内存 MiB；0 表示未取到。 */
  freeMemoryMb: number
  /** B16：准入要求的内存余量下限 MiB（0 = 不按内存限制）。 */
  minFreeMemoryMb: number
  /**
   * B16：内存维度是否取到。
   *
   * 必须与 0 值区分开：`memoryKnown=false` 时界面要显示「未评估」，
   * 显示成「0 MiB」会让人以为集群没内存了。
   */
  memoryKnown: boolean
}

/** server-id 占用信息（B06：后端唯一性权威，前端只做提示）。 */
export interface ServerIdAssignment {
  taskId: string
  taskName: string
  serverId: string
}

// ---------------------------------------------------------------- 数据核对（T008）

export type ReconcileStatus = 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'DIFF_FOUND' | 'FAILED' | 'CANCELED'
export type ReconcileKind = 'MISSING' | 'EXTRA' | 'FIELD'

export interface ReconcileJob {
  id: string
  taskId: string
  taskName: string
  taskVersion: number
  tableName: string
  sinkTable: string
  keyColumns: string[]
  comparedColumns: string[]
  rangeMode?: string
  rangeColumn?: string
  rangeStart?: string
  rangeEnd?: string
  status: ReconcileStatus
  sourceRows: number
  sinkRows: number
  sourceKeys: number
  sinkKeys: number
  missingKeys: number
  extraKeys: number
  fieldDiffs: number
  truncated: boolean
  sequenceProtected: boolean
  /** B22：是否做过表结构对比；false 表示读不到结构，不能当作「结构一致」 */
  schemaChecked: boolean
  schemaErrors: number
  schemaWarnings: number
  /** P4：该任务版本是否启用 ETL（false 时下面两个字段恒为 0/null） */
  etlEnabled: boolean
  /** P4：ETL 规则版本（非 ETL 为 0），报告据此说明"依据哪一版口径" */
  etlRulesVersion: number
  /** P4：该版本快照的 checksum；null 表示版本已不可读（历史作业） */
  specChecksum?: string | null
  /** P4：任务此后又被改过——本结论依据旧口径，不能当成"现在也一致" */
  rulesChanged: boolean
  message?: string
  maxKeys: number
  sampleLimit: number
  /** B21：计划的分片数（1 = 单次全表扫描） */
  shardCount: number
  createdAt: string
  startedAt?: string
  endedAt?: string
  updatedAt: string
}

export interface ReconcileDiff {
  id: number
  kind: ReconcileKind
  keyValue: string
  columnName?: string
  sourceValue?: string
  sinkValue?: string
}

/**
 * 表结构差异（B22）：核对前置对比两侧列类型。
 *
 * - ERROR：结构性不兼容（缺列/类型族不同），核对结论判「发现差异」
 * - WARNING：容量收窄（长度/精度），只提示，不改判状态
 */
export type SchemaDiffSeverity = 'ERROR' | 'WARNING'
export type SchemaDiffReason =
  | 'MISSING_IN_SOURCE'
  | 'MISSING_IN_SINK'
  | 'TYPE_MISMATCH'
  | 'PRECISION_LOSS'

export interface ReconcileSchemaDiff {
  severity: SchemaDiffSeverity
  reason: SchemaDiffReason
  columnName: string
  sourceColumn?: string
  sinkColumn?: string
  sourceType?: string
  sinkType?: string
  message: string
}

export interface ReconcilePayload {
  tableName: string
  keyColumns: string[]
  comparedColumns?: string[]
  rangeMode?: string
  rangeColumn?: string
  rangeStart?: string
  rangeEnd?: string
  maxKeys?: number
  sampleLimit?: number
  /** B21：分片数；>1 时必须给 rangeColumn，容量 = shards × maxKeys */
  shards?: number
}

export const RECONCILE_STATUS_LABEL: Record<ReconcileStatus, string> = {
  PENDING: '待执行',
  RUNNING: '核对中',
  SUCCEEDED: '一致',
  DIFF_FOUND: '发现差异',
  FAILED: '失败',
  CANCELED: '已取消',
}

export const RECONCILE_STATUS_TAG: Record<ReconcileStatus, 'success' | 'info' | 'warning' | 'danger'> = {
  PENDING: 'info',
  RUNNING: 'warning',
  SUCCEEDED: 'success',
  DIFF_FOUND: 'danger',
  FAILED: 'danger',
  CANCELED: 'info',
}

export const RECONCILE_KIND_LABEL: Record<ReconcileKind, string> = {
  MISSING: '缺失键（源端有/目标端无）',
  EXTRA: '多余键（目标端有/源端无）',
  FIELD: '字段差异',
}

// ---------------------------------------------------------------- Kettle 迁移（T009）

export interface MigrationStepReport {
  name: string
  type: string
  supported: boolean
  reason?: string
}

export interface MigrationColumnMapping {
  sourceColumn: string
  sinkColumn: string
}

export interface MigrationTableMapping {
  sourceTable?: string
  sinkTable?: string
  columns: MigrationColumnMapping[]
  needsManualFix: boolean
}

export interface MigrationDraft {
  sourceHostHint?: string
  sourceDatabaseHint?: string
  suggestedName?: string
  parallelism: number
  tables: MigrationTableMapping[]
  notes: string[]
}

export interface MigrationReport {
  fileName: string
  kettleName?: string
  kind: string
  stepCount: number
  steps: MigrationStepReport[]
  tables: MigrationTableMapping[]
  warnings: string[]
  draft?: MigrationDraft
}

export interface MigrationView {
  id: string
  fileName: string
  fileSize: number
  kind: 'TRANSFORMATION' | 'JOB' | 'ZIP'
  kettleName?: string
  stepCount: number
  migratable: boolean
  unsupported: number
  report: MigrationReport
  draft?: MigrationDraft
  createdAt: string
}

// ---------------------------------------------------------------- 迁移草稿预填（B27）

/**
 * 从迁移草稿生成的建任务预填参数。
 *
 * <p>只有「能确定的部分」才会被填：数据源靠 host 提示匹配，表名按草稿里的库名补全；
 * 匹配不到的一律留空，并把原因放进 notes —— 不猜。
 */
export interface TaskPrefill {
  name?: string
  sourceDatasourceId?: string
  sinkDatasourceId?: string
  tables: TableRouteSpec[]
  notes: string[]
}

// ---------------------------------------------------------------- 结构体检（源表 ↔ 目标表）

export type SchemaIssueSeverity = 'ERROR' | 'WARN' | 'INFO'

/**
 * 一条结构问题。
 *
 * <p>`ERROR` 表示「按当前配置同步一定会失败或一定错数据」，例如目标表缺列、
 * 目标不是 UNIQUE KEY、Key 列与源主键不一致；`WARN/INFO` 不阻断保存，但必须让人看见。
 */
export interface SchemaIssue {
  severity: SchemaIssueSeverity
  code: string
  column?: string | null
  message: string
}

export interface SchemaCheckReport {
  sourceTable: string
  sinkTable: string
  /** 没有 ERROR 时为 true */
  ok: boolean
  issues: SchemaIssue[]
}

export interface SchemaCheckTable {
  sourceTable: string
  sinkTable: string
  columns: { sourceColumn: string; sinkColumn: string }[]
}

export interface SchemaCheckPayload {
  sourceDatasourceId: string
  sinkDatasourceId: string
  tables: SchemaCheckTable[]
}
