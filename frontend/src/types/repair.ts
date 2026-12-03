/**
 * 多余键修复（B29，ADR-0037）——**删除生产数据**。
 *
 * 界面必须体现三件事，否则用户会误点：
 *   1. 计划阶段一行都不删（`PENDING`）；
 *   2. 删的是「源端已不存在、目标端还有」的键，删除前留了快照；
 *   3. 不可自动回滚，`skippedKeys` 表示"执行前复核发现已经不需要删了"。
 */
export type RepairStatus = 'PENDING' | 'SUCCEEDED' | 'FAILED' | 'CANCELED'

export const REPAIR_STATUS_LABEL: Record<RepairStatus, string> = {
  PENDING: '待确认（尚未删除）',
  SUCCEEDED: '已执行',
  FAILED: '执行失败',
  CANCELED: '已取消',
}

export const REPAIR_STATUS_TAG: Record<RepairStatus, 'info' | 'success' | 'danger'> = {
  PENDING: 'info',
  SUCCEEDED: 'success',
  FAILED: 'danger',
  CANCELED: 'info',
}

/** 快照条目：删除前看到的这一行（键 + 映射列值）。 */
export interface RepairSnapshotEntry {
  key: string
  values?: string[]
}

/** 一次修复（与后端 RepairView 对齐）。 */
export interface RepairView {
  id: string
  taskId: string
  reconcileJobId: string
  repairType: 'EXTRA_KEYS'
  sinkTable?: string
  keyColumns?: string
  status: RepairStatus
  plannedKeys: number
  deletedRows: number
  skippedKeys: number
  reason?: string
  message?: string
  snapshotSample?: RepairSnapshotEntry[]
  canConfirm: boolean
  createdAt: string
  updatedAt: string
  finishedAt?: string
}

/** 创建修复计划的请求（三字段缺一不可：后端会 400）。 */
export interface RepairPlanPayload {
  reconcileJobId: string
  reason: string
  acknowledgeDestructive: boolean
}

/** 只有 PENDING 可执行；重复确认后端会 409。 */
export function canConfirmRepair(view: RepairView | null | undefined): boolean {
  return view?.status === 'PENDING'
}

/** 取消只对 PENDING 有意义（已执行的删除无法"取消"）。 */
export function canCancelRepair(view: RepairView | null | undefined): boolean {
  return view?.status === 'PENDING'
}
