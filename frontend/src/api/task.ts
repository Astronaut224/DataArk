import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type {
  CapacityView,
  CheckpointView,
  TaskMetricsView,
  OrchestrationPayload,
  OrchestrationView,
  RunView,
  SavepointView,
  ServerIdAssignment,
  SchemaCheckPayload,
  SchemaCheckReport,
  SyncTask,
  TaskPayload,
  TaskValidationResult,
  TaskVersion,
} from '@/types/task'

const BASE = '/v1/tasks'

export function listTasks(): Promise<SyncTask[]> {
  return unwrap(http.get<ApiEnvelope<SyncTask[]>>(BASE))
}

export function getTask(id: string): Promise<SyncTask> {
  return unwrap(http.get<ApiEnvelope<SyncTask>>(`${BASE}/${encodeURIComponent(id)}`))
}

/** 新建任务：产生 v1。 */
export function createTask(payload: TaskPayload): Promise<SyncTask> {
  return unwrap(http.post<ApiEnvelope<SyncTask>>(BASE, payload))
}

/** 修改任务：追加新版本，历史版本不变。 */
export function updateTask(id: string, payload: TaskPayload): Promise<SyncTask> {
  return unwrap(http.put<ApiEnvelope<SyncTask>>(`${BASE}/${encodeURIComponent(id)}`, payload))
}

export function deleteTask(id: string): Promise<void> {
  return unwrap(http.delete<ApiEnvelope<void>>(`${BASE}/${encodeURIComponent(id)}`)).then(() => undefined)
}

/** 草稿试校验：不落库，返回问题列表与脱敏 YAML。 */
export function validateDraft(payload: TaskPayload): Promise<TaskValidationResult> {
  return unwrap(http.post<ApiEnvelope<TaskValidationResult>>(`${BASE}/validate`, payload))
}

/** 对已保存任务的当前版本重新校验。 */
export function validateStored(id: string): Promise<TaskValidationResult> {
  return unwrap(http.post<ApiEnvelope<TaskValidationResult>>(`${BASE}/${encodeURIComponent(id)}/validate`))
}

export function listServerIds(): Promise<ServerIdAssignment[]> {
  return unwrap(http.get<ApiEnvelope<ServerIdAssignment[]>>(`${BASE}/server-ids`))
}

export function listVersions(id: string): Promise<TaskVersion[]> {
  return unwrap(http.get<ApiEnvelope<TaskVersion[]>>(`${BASE}/${encodeURIComponent(id)}/versions`))
}

export function getVersion(id: string, version: number): Promise<TaskVersion> {
  return unwrap(http.get<ApiEnvelope<TaskVersion>>(
    `${BASE}/${encodeURIComponent(id)}/versions/${version}`,
  ))
}

// ---------------------------------------------------------------- 运行（T006）

/**
 * 提交任务当前版本；可选 savepointPath（等价恢复）。
 *
 * <p>超时单独放宽到 60 秒：提交要读源/目标表结构、探测时区、再让 Flink 接受作业，
 * 现场实测常超过全局 8 秒默认值。用 8 秒会把"已经在后台提交成功"误报成失败
 * （现场 2026-12-04：红色"请求超时"，过一会任务却正常跑起来了）。
 */
export function submitTask(id: string, savepointPath?: string): Promise<RunView> {
  return unwrap(http.post<ApiEnvelope<RunView>>(
    `${BASE}/${encodeURIComponent(id)}/submit`,
    savepointPath ? { savepointPath } : {},
    { timeout: 60000 },
  ))
}

/** 从保存点恢复（必须提供 savepointPath）。 */
export function resumeTask(id: string, savepointPath: string): Promise<RunView> {
  return unwrap(http.post<ApiEnvelope<RunView>>(
    `${BASE}/${encodeURIComponent(id)}/resume`,
    { savepointPath },
  ))
}

/** 某任务的编排记录（B18）。 */
export function listOrchestrations(taskId: string): Promise<OrchestrationView[]> {
  return unwrap(http.get<ApiEnvelope<OrchestrationView[]>>(
    `${BASE}/${encodeURIComponent(taskId)}/orchestrations`,
  ))
}

/**
 * 创建编排（B18）：只落 PENDING，**不会**立即停实时。
 *
 * 停生产同步必须由人再点一次「确认开始」，所以这里刻意拆成两个动作。
 */
export function createOrchestration(
  taskId: string,
  payload: OrchestrationPayload,
): Promise<OrchestrationView> {
  return unwrap(http.post<ApiEnvelope<OrchestrationView>>(
    `${BASE}/${encodeURIComponent(taskId)}/orchestrations`,
    payload,
  ))
}

export function confirmOrchestration(id: string): Promise<OrchestrationView> {
  return unwrap(http.post<ApiEnvelope<OrchestrationView>>(
    `/v1/orchestrations/${encodeURIComponent(id)}/confirm`,
  ))
}

export function cancelOrchestration(id: string): Promise<OrchestrationView> {
  return unwrap(http.post<ApiEnvelope<OrchestrationView>>(
    `/v1/orchestrations/${encodeURIComponent(id)}/cancel`,
  ))
}

/** 恢复失败后的重试（FAILED_RESUME 专用）。 */
export function retryOrchestrationResume(id: string): Promise<OrchestrationView> {
  return unwrap(http.post<ApiEnvelope<OrchestrationView>>(
    `/v1/orchestrations/${encodeURIComponent(id)}/retry-resume`,
  ))
}

/** 某任务的保存点清单（B03）。 */
export function listSavepoints(taskId: string): Promise<SavepointView[]> {
  return unwrap(http.get<ApiEnvelope<SavepointView[]>>(
    `${BASE}/${encodeURIComponent(taskId)}/savepoints`,
  ))
}

/**
 * 删除一个保存点（B03）：由 Flink 执行真实删除。
 *
 * 失败时后端返回冲突并保留真实状态（不会先标记已删除再祈祷），前端据 message 提示。
 */
export function deleteSavepoint(id: number): Promise<SavepointView> {
  return unwrap(http.delete<ApiEnvelope<SavepointView>>(
    `/v1/savepoints/${encodeURIComponent(String(id))}`,
  ))
}

export function listRuns(taskId: string): Promise<RunView[]> {
  return unwrap(http.get<ApiEnvelope<RunView[]>>(`${BASE}/${encodeURIComponent(taskId)}/runs`))
}

export function listActiveRuns(): Promise<RunView[]> {
  return unwrap(http.get<ApiEnvelope<RunView[]>>('/v1/runs/active'))
}

export function refreshRun(runId: string): Promise<RunView> {
  return unwrap(http.post<ApiEnvelope<RunView>>(`/v1/runs/${encodeURIComponent(runId)}/refresh`))
}

export function stopRun(runId: string): Promise<RunView> {
  return unwrap(http.post<ApiEnvelope<RunView>>(`/v1/runs/${encodeURIComponent(runId)}/stop`))
}

export function cancelRun(runId: string): Promise<RunView> {
  return unwrap(http.post<ApiEnvelope<RunView>>(`/v1/runs/${encodeURIComponent(runId)}/cancel`))
}

/** 集群容量与排队情况。 */
export function getCapacity(): Promise<CapacityView> {
  return unwrap(http.get<ApiEnvelope<CapacityView>>('/v1/engine/capacity'))
}

/** 手动重试排队中的运行（容量够则立即提交）。 */
export function retryQueuedRun(runId: string): Promise<RunView> {
  return unwrap(http.post<ApiEnvelope<RunView>>(`/v1/runs/${encodeURIComponent(runId)}/retry`))
}

/** 手动推进排队队列（不必等定时器）。 */
export function drainQueue(): Promise<number> {
  return unwrap(http.post<ApiEnvelope<number>>('/v1/engine/queue/drain'))
}

/**
 * 某次运行的 checkpoint 状态（V0.3.1）。
 *
 * 读的是后端巡检采集到的快照（30 秒一轮），不实时打 Flink——
 * 详情页刷新不该依赖集群可用性。
 */
export function getRunCheckpoints(runId: string): Promise<CheckpointView> {
  return unwrap(http.get<ApiEnvelope<CheckpointView>>(`/v1/runs/${encodeURIComponent(runId)}/checkpoints`))
}

/** 任务维度的实时指标（处理量 / CDC 延迟 / checkpoint 耗时 / 吞吐趋势）。 */
export function getTaskMetrics(taskId: string, window = '24h'): Promise<TaskMetricsView> {
  return unwrap(
    http.get<ApiEnvelope<TaskMetricsView>>(
      `/v1/tasks/${encodeURIComponent(taskId)}/metrics?window=${encodeURIComponent(window)}`,
    ),
  )
}

/** 有 checkpoint 异常的任务 id（列表页红点用，一次请求拿全部，避免 N+1）。 */
export function listCheckpointAlerts(): Promise<string[]> {
  return unwrap(http.get<ApiEnvelope<string[]>>('/v1/tasks/checkpoint-alerts'))
}

/** 任务最近一次运行的 checkpoint 状态（不必先知道 runId）。 */
export function getTaskCheckpoints(taskId: string): Promise<CheckpointView> {
  return unwrap(http.get<ApiEnvelope<CheckpointView>>(`/v1/tasks/${encodeURIComponent(taskId)}/checkpoints`))
}

/**
 * 建任务前的结构体检：源表（MySQL）vs 目标表（Doris），只读。
 *
 * 逐表返回问题（缺列/窄列/非 UNIQUE KEY/Key 列不一致/源表无主键…），
 * 单表读取失败只影响该表的报告。
 */
export function checkSchema(payload: SchemaCheckPayload): Promise<SchemaCheckReport[]> {
  return unwrap(http.post<ApiEnvelope<SchemaCheckReport[]>>('/v1/tasks/schema-check', payload))
}
