/**
 * 配置升级「先起后停」切换（B04，ADR-0036）。
 *
 * 语义要点（决定界面上能不能点那个按钮）：
 *   - 创建只是 PENDING，**不会**启动新版本；必须再确认；
 *   - `DRAINING_OLD` 之后**不能取消**——旧作业已经在停，取消会把两个作业都停掉；
 *   - `ABORTED` 表示"新作业没起来，旧作业还在同步"（安全侧，不是灾难）；
 *   - `FAILED` 才是需要人工的：旧作业停不下来，两个作业可能同时在写。
 */
export type SwitchoverStatus =
  | 'PENDING'
  | 'STARTING_NEW'
  | 'RUNNING_BOTH'
  | 'DRAINING_OLD'
  | 'SUCCEEDED'
  | 'ABORTED'
  | 'FAILED'

export const SWITCHOVER_STATUS_LABEL: Record<SwitchoverStatus, string> = {
  PENDING: '待确认（未启动新版本）',
  STARTING_NEW: '正在启动新版本',
  RUNNING_BOTH: '双跑中（新旧并存）',
  DRAINING_OLD: '正在停止旧作业',
  SUCCEEDED: '切换完成',
  ABORTED: '已中止（旧作业继续同步）',
  FAILED: '失败（可能两个作业都在写，需人工）',
}

export const SWITCHOVER_STATUS_TAG: Record<SwitchoverStatus, 'info' | 'warning' | 'primary' | 'success' | 'danger'> = {
  PENDING: 'info',
  STARTING_NEW: 'warning',
  RUNNING_BOTH: 'primary',
  DRAINING_OLD: 'warning',
  SUCCEEDED: 'success',
  ABORTED: 'info',
  FAILED: 'danger',
}

/** 一次切换（与后端 SwitchoverView 对齐）。 */
export interface SwitchoverView {
  id: string
  taskId: string
  taskVersion: number
  previousRunId: string
  newRunId?: string
  status: SwitchoverStatus
  settleSeconds: number
  settleUntil?: string
  message?: string
  createdAt: string
  updatedAt: string
  finishedAt?: string
  active: boolean
}

/** 创建切换的请求：settle 窗口可覆盖平台默认（120 秒）。 */
export interface SwitchoverPayload {
  settleSeconds?: number
}

/** PENDING 才能确认；此后再点没有意义（后端也会 409）。 */
export function canConfirmSwitchover(view: SwitchoverView | null | undefined): boolean {
  return view?.status === 'PENDING'
}

/**
 * 何时能取消：仍在推进、且旧作业**还没开始停**。
 *
 * `DRAINING_OLD` 必须排除：那时旧作业正在优雅停止，取消会把新的也停掉 = 主动断流。
 */
export function canCancelSwitchover(view: SwitchoverView | null | undefined): boolean {
  return view != null && view.active && view.status !== 'DRAINING_OLD'
}

/** 是否需要人工介入（只有 FAILED：两个作业可能同时在写）。 */
export function needsAttention(view: SwitchoverView | null | undefined): boolean {
  return view?.status === 'FAILED'
}
