import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { BackfillJob, BackfillPayload, BackfillShard } from '@/types/task'

const TASK_BASE = '/v1/tasks'
const BASE = '/v1/backfills'

export function listBackfills(taskId: string): Promise<BackfillJob[]> {
  return unwrap(http.get<ApiEnvelope<BackfillJob[]>>(`${TASK_BASE}/${encodeURIComponent(taskId)}/backfills`))
}

/** 创建补数作业：只规划分片，不执行。 */
export function createBackfill(taskId: string, payload: BackfillPayload): Promise<BackfillJob> {
  return unwrap(http.post<ApiEnvelope<BackfillJob>>(
    `${TASK_BASE}/${encodeURIComponent(taskId)}/backfills`,
    payload,
  ))
}

export function getBackfill(jobId: string): Promise<BackfillJob> {
  return unwrap(http.get<ApiEnvelope<BackfillJob>>(`${BASE}/${encodeURIComponent(jobId)}`))
}

export function listShards(jobId: string): Promise<BackfillShard[]> {
  return unwrap(http.get<ApiEnvelope<BackfillShard[]>>(`${BASE}/${encodeURIComponent(jobId)}/shards`))
}

export function startBackfill(jobId: string): Promise<BackfillJob> {
  return unwrap(http.post<ApiEnvelope<BackfillJob>>(`${BASE}/${encodeURIComponent(jobId)}/start`))
}

export function cancelBackfill(jobId: string): Promise<BackfillJob> {
  return unwrap(http.post<ApiEnvelope<BackfillJob>>(`${BASE}/${encodeURIComponent(jobId)}/cancel`))
}

/** 只重试失败分片（已成功分片跳过）。 */
export function retryFailedBackfill(jobId: string): Promise<BackfillJob> {
  return unwrap(http.post<ApiEnvelope<BackfillJob>>(`${BASE}/${encodeURIComponent(jobId)}/retry-failed`))
}

/**
 * B20：按核对差异发起补数。
 *
 * <p>返回的 message 会写明「覆盖了多少键、哪些差异补不了」，界面必须展示，不能只显示成功。
 */
export function createBackfillFromReconcile(
  taskId: string,
  reconcileJobId: string,
  options?: { kinds?: string[]; batchSize?: number },
): Promise<BackfillJob> {
  return unwrap(http.post<ApiEnvelope<BackfillJob>>(
    `${TASK_BASE}/${encodeURIComponent(taskId)}/backfills/from-reconcile`,
    { reconcileJobId, ...options },
  ))
}
