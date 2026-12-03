/**
 * 审计日志类型（B11，契约见 docs/openapi/dataark-api-v1.yaml）。
 *
 * `actor` 语义见 ADR-0021：登录用户名 / `system`（平台后台动作）/
 * `anonymous`（仅在鉴权关闭的测试环境出现）。
 */

export type AuditResult = 'SUCCESS' | 'FAILED'

export interface AuditLogEntry {
  id: number
  actor: string
  action: string
  objectType: string
  objectId: string | null
  result: AuditResult
  detail: string | null
  /** ISO-8601 UTC；页面按本地时区展示 */
  createdAt: string
}

export interface AuditLogPage {
  items: AuditLogEntry[]
  page: number
  size: number
  total: number
}

/** 查询条件：所有字段可选，空串等同于不筛选。 */
export interface AuditLogQuery {
  actor?: string
  action?: string
  objectType?: string
  objectId?: string
  result?: AuditResult | ''
  from?: string
  to?: string
  keyword?: string
  page?: number
  size?: number
}

/** 每页条数上限，与后端 AuditLogFilter.MAX_SIZE 保持一致。 */
export const AUDIT_MAX_SIZE = 200
export const AUDIT_DEFAULT_SIZE = 50

/**
 * 操作者展示名。
 *
 * 不直接显示原始值：`system` 表示平台后台动作，`anonymous` 表示无身份，
 * 中文界面里直接出现英文会让人误以为是某个叫 system 的用户。
 */
export function actorLabel(actor: string): string {
  if (actor === 'system') return '系统'
  if (actor === 'anonymous') return '匿名'
  return actor
}

/**
 * 已知动作的中文名（B42 起包含越权拒绝）。
 *
 * 未知动作原样显示：动作名是后端契约的一部分，前端不该假装认识所有值，
 * 但高频几个翻成人话能显著降低读审计的门槛。
 */
export const AUDIT_ACTION_LABELS: Record<string, string> = {
  ACCESS_DENIED: '越权被拒',
  LOGIN_SUCCESS: '登录成功',
  LOGIN_FAILED: '登录失败',
  LOGIN_LOCKED: '登录锁定',
  LOGOUT: '登出',
  DATASOURCE_CREATE: '新建数据源',
  DATASOURCE_UPDATE: '修改数据源',
  DATASOURCE_DELETE: '删除数据源',
  TASK_CREATE: '新建任务',
  TASK_UPDATE: '修改任务',
  TASK_DELETE: '删除任务',
  BACKFILL_CREATE: '发起补数',
  RECONCILE_CREATE: '发起核对',
  RECONCILE_DONE: '核对完成',
  RECONCILE_RETRY: '续跑核对',
  // B04：配置升级「先起后停」切换
  SWITCHOVER_CREATE: '创建切换',
  SWITCHOVER_CONFIRM: '确认切换',
  SWITCHOVER_START_NEW: '切换：启动新版本',
  SWITCHOVER_BOTH_RUNNING: '切换：双跑中',
  SWITCHOVER_DRAIN_OLD: '切换：停止旧作业',
  SWITCHOVER_DONE: '切换完成',
  SWITCHOVER_ABORT: '切换中止',
  SWITCHOVER_FAILED: '切换失败',
  SWITCHOVER_CANCEL: '取消切换',
  // B29：多余键修复（删生产数据，审计必须看得懂）
  REPAIR_CREATE: '创建修复计划',
  REPAIR_DONE: '修复执行完成',
  REPAIR_FAILED: '修复执行失败',
  REPAIR_CANCEL: '取消修复计划',
}

/** 动作显示名：认识的翻中文，不认识的保留原样。 */
export function actionLabel(action: string): string {
  return AUDIT_ACTION_LABELS[action] ?? action
}

export const AUDIT_RESULT_LABELS: Record<AuditResult, string> = {
  SUCCESS: '成功',
  FAILED: '失败',
}
