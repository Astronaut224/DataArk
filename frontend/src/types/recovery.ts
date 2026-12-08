/**
 * 作业恢复（ADR-0057 / B69 A3）。
 *
 * <p>语义要点，界面必须体现，不能只当普通列表渲染：
 * - `source=NONE` 表示**没有恢复源**：平台不会替人决定全量重扫，必须人确认（`NEED_DECISION`）；
 * - `succeeded` 是"已提交"（含排队），**不等于作业在跑**——要确认得看 `runAfter` 对应的运行；
 * - 会话是两步式：创建只做计划，启动才提交作业。
 */

/** 恢复源：checkpoint → 同版本保存点 → 无。`FULL_RESTART` 只在人确认后出现。 */
export type RecoverySource = 'CHECKPOINT' | 'SAVEPOINT' | 'NONE' | 'FULL_RESTART'

/** 建议动作：能接上就用状态恢复；否则必须人来决定。 */
export type RecoveryAction = 'RESUME_FROM_SOURCE' | 'NEED_DECISION'

export interface RecoveryCandidate {
  taskId: string
  taskName: string
  lostRunId: string
  lostAt: string
  lostFromStatus: string
  lostTaskVersion: number
  currentVersion: number
  versionChanged: boolean
  source: RecoverySource
  sourcePath?: string | null
  recommendedAction: RecoveryAction
  notes: string[]
}

export type RecoveryJobStatus = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'CANCELED' | 'INTERRUPTED'

export type RecoveryItemStatus =
  | 'PENDING'
  | 'SUBMITTED'
  | 'QUEUED'
  | 'SKIPPED'
  | 'FAILED'
  | 'NEED_DECISION'

export interface RecoveryItem {
  id: number
  taskId: string
  taskName: string
  lostRunId: string
  source: RecoverySource
  sourcePath?: string | null
  taskVersion: number
  status: RecoveryItemStatus
  runAfter?: string | null
  message?: string | null
}

export interface RecoveryJob {
  id: string
  status: RecoveryJobStatus
  strategy: string
  total: number
  succeeded: number
  failed: number
  skipped: number
  actor?: string | null
  message?: string | null
  createdAt: string
  startedAt?: string | null
  endedAt?: string | null
  items: RecoveryItem[]
}

export const RECOVERY_SOURCE_LABEL: Record<RecoverySource, string> = {
  CHECKPOINT: 'checkpoint',
  SAVEPOINT: '保存点',
  NONE: '无',
  FULL_RESTART: '全量重扫',
}

/** 恢复源标签色：checkpoint/保存点算好事（能接上），无/全量重扫要人掂量。 */
export const RECOVERY_SOURCE_TAG: Record<RecoverySource, 'success' | 'info' | 'warning' | 'danger'> = {
  CHECKPOINT: 'success',
  SAVEPOINT: 'success',
  NONE: 'danger',
  FULL_RESTART: 'warning',
}

export const RECOVERY_JOB_STATUS_LABEL: Record<RecoveryJobStatus, string> = {
  PENDING: '已计划（未提交）',
  RUNNING: '恢复中',
  COMPLETED: '已完成',
  CANCELED: '已取消',
  INTERRUPTED: '已中断（可继续）',
}

export const RECOVERY_JOB_STATUS_TAG: Record<RecoveryJobStatus, 'success' | 'info' | 'warning' | 'danger'> = {
  PENDING: 'info',
  RUNNING: 'warning',
  COMPLETED: 'success',
  CANCELED: 'info',
  INTERRUPTED: 'danger',
}

export const RECOVERY_ITEM_STATUS_LABEL: Record<RecoveryItemStatus, string> = {
  PENDING: '待提交',
  SUBMITTED: '已提交',
  QUEUED: '排队中',
  SKIPPED: '已跳过',
  FAILED: '失败',
  NEED_DECISION: '需人工决定',
}

export const RECOVERY_ITEM_STATUS_TAG: Record<RecoveryItemStatus, 'success' | 'info' | 'warning' | 'danger'> = {
  PENDING: 'info',
  SUBMITTED: 'success',
  QUEUED: 'warning',
  SKIPPED: 'info',
  FAILED: 'danger',
  NEED_DECISION: 'warning',
}
