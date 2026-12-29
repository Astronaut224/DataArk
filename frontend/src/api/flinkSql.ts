import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type {
  FlinkSqlCapabilities,
  FlinkSqlRun,
  FlinkSqlSaveTaskPayload,
  FlinkSqlTask,
  FlinkSqlTaskVersion,
  FlinkSqlValidatePayload,
  FlinkSqlValidateResult,
} from '@/types/flinkSql'

const BASE = '/v1/flink-sql'

/**
 * 能力清单（服务端唯一真源）。
 *
 * 功能开关关闭时服务端返回 403 + FLINK_SQL_DISABLED；调用方据此隐藏入口。
 */
export function getFlinkSqlCapabilities(): Promise<FlinkSqlCapabilities> {
  return unwrap(http.get<ApiEnvelope<FlinkSqlCapabilities>>(`${BASE}/capabilities`))
}

/**
 * 草稿校验（不保存、不提交作业）。
 *
 * L4 首次会加载 Flink/连接器类并编译，给足 45s 超时；静态错误会在 200 的
 * `status/problems` 中返回，只有网络/开关等请求级错误才 reject。
 */
export function validateFlinkSql(payload: FlinkSqlValidatePayload): Promise<FlinkSqlValidateResult> {
  return unwrap(
    http.post<ApiEnvelope<FlinkSqlValidateResult>>(`${BASE}/validate`, payload, { timeout: 45000 }),
  )
}

/** 判断是否为“功能未启用”的 403（用于提示/隐藏，而不是当成校验失败）。 */
export function isFlinkSqlDisabled(error: unknown): boolean {
  const candidate = error as { response?: { status?: number; data?: { code?: string } } }
  return (
    candidate?.response?.status === 403 &&
    candidate?.response?.data?.code === 'FLINK_SQL_DISABLED'
  )
}

const TASKS = `${BASE}/tasks`

/** 创建 Flink SQL 任务与不可变版本 1（服务端重新校验/派生；不提交作业）。 */
export function createFlinkSqlTask(payload: FlinkSqlSaveTaskPayload): Promise<FlinkSqlTask> {
  return unwrap(http.post<ApiEnvelope<FlinkSqlTask>>(TASKS, payload, { timeout: 45000 }))
}

export function listFlinkSqlTasks(): Promise<FlinkSqlTask[]> {
  return unwrap(http.get<ApiEnvelope<FlinkSqlTask[]>>(TASKS))
}

export function getFlinkSqlTask(id: string): Promise<FlinkSqlTask> {
  return unwrap(http.get<ApiEnvelope<FlinkSqlTask>>(`${TASKS}/${encodeURIComponent(id)}`))
}

/** 更新任务：服务端重新校验并追加新版本，历史版本不可变。 */
export function updateFlinkSqlTask(
  id: string,
  payload: FlinkSqlSaveTaskPayload,
): Promise<FlinkSqlTask> {
  return unwrap(
    http.put<ApiEnvelope<FlinkSqlTask>>(`${TASKS}/${encodeURIComponent(id)}`, payload, { timeout: 45000 }),
  )
}

export function deleteFlinkSqlTask(id: string): Promise<void> {
  return unwrap(http.delete<ApiEnvelope<void>>(`${TASKS}/${encodeURIComponent(id)}`)).then(() => undefined)
}

export function listFlinkSqlTaskVersions(id: string): Promise<FlinkSqlTaskVersion[]> {
  return unwrap(
    http.get<ApiEnvelope<FlinkSqlTaskVersion[]>>(`${TASKS}/${encodeURIComponent(id)}/versions`),
  )
}

export function getFlinkSqlTaskVersion(id: string, version: number): Promise<FlinkSqlTaskVersion> {
  return unwrap(
    http.get<ApiEnvelope<FlinkSqlTaskVersion>>(
      `${TASKS}/${encodeURIComponent(id)}/versions/${version}`,
    ),
  )
}

/** 以已保存当前版本复验；结构漂移返回 FAILED + F180，不修改历史版本。 */
export function validateStoredFlinkSqlTask(id: string): Promise<FlinkSqlValidateResult> {
  return unwrap(
    http.post<ApiEnvelope<FlinkSqlValidateResult>>(`${TASKS}/${encodeURIComponent(id)}/validate`, null, {
      timeout: 45000,
    }),
  )
}

/** 启动一次运行：服务端重验、申请专属集群并用 SQL Client 提交；可能等待较久。 */
export function startFlinkSqlRun(taskId: string): Promise<FlinkSqlRun> {
  return unwrap(
    http.post<ApiEnvelope<FlinkSqlRun>>(
      `${TASKS}/${encodeURIComponent(taskId)}/runs`,
      null,
      { timeout: 200_000 },
    ),
  )
}

export function listFlinkSqlRuns(taskId: string): Promise<FlinkSqlRun[]> {
  return unwrap(
    http.get<ApiEnvelope<FlinkSqlRun[]>>(`${TASKS}/${encodeURIComponent(taskId)}/runs`, {
      timeout: 20_000,
    }),
  )
}

export function getFlinkSqlRun(runId: string): Promise<FlinkSqlRun> {
  return unwrap(
    http.get<ApiEnvelope<FlinkSqlRun>>(`${BASE}/runs/${encodeURIComponent(runId)}`, {
      timeout: 20_000,
    }),
  )
}

/** 停止 = 取消（不生成保存点）；服务端取消后回收专属集群。 */
export function stopFlinkSqlRun(runId: string): Promise<FlinkSqlRun> {
  return unwrap(
    http.post<ApiEnvelope<FlinkSqlRun>>(
      `${BASE}/runs/${encodeURIComponent(runId)}/stop`,
      null,
      { timeout: 30_000 },
    ),
  )
}
