import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type {
  ReconcileDiff,
  ReconcileJob,
  ReconcileKind,
  ReconcilePayload,
  ReconcileSchemaDiff,
} from '@/types/task'

const TASK_BASE = '/v1/tasks'
const BASE = '/v1/reconciliations'

export function listReconciliations(taskId: string): Promise<ReconcileJob[]> {
  return unwrap(http.get<ApiEnvelope<ReconcileJob[]>>(
    `${TASK_BASE}/${encodeURIComponent(taskId)}/reconciliations`,
  ))
}

/** 创建核对：只落库，不执行。 */
export function createReconcile(taskId: string, payload: ReconcilePayload): Promise<ReconcileJob> {
  return unwrap(http.post<ApiEnvelope<ReconcileJob>>(
    `${TASK_BASE}/${encodeURIComponent(taskId)}/reconciliations`,
    payload,
  ))
}

export function getReconcile(jobId: string): Promise<ReconcileJob> {
  return unwrap(http.get<ApiEnvelope<ReconcileJob>>(`${BASE}/${encodeURIComponent(jobId)}`))
}

export function startReconcile(jobId: string): Promise<ReconcileJob> {
  return unwrap(http.post<ApiEnvelope<ReconcileJob>>(`${BASE}/${encodeURIComponent(jobId)}/start`))
}

/**
 * 断点续跑（B21）：只重跑未成功的分片，已成功的片与其差异样本保留。
 * 与 startReconcile 的区别：start 是「全部重来」。
 */
export function retryReconcile(jobId: string): Promise<ReconcileJob> {
  return unwrap(http.post<ApiEnvelope<ReconcileJob>>(`${BASE}/${encodeURIComponent(jobId)}/retry`))
}

/**
 * 表结构差异明细（B22）：与数据差异分开取。
 *
 * 二者是不同性质的问题（结构错 vs 数据错），混在一个列表里会让人分不清该改哪边。
 */
export function listReconcileSchemaDiffs(jobId: string): Promise<ReconcileSchemaDiff[]> {
  return unwrap(http.get<ApiEnvelope<ReconcileSchemaDiff[]>>(
    `${BASE}/${encodeURIComponent(jobId)}/schema-diffs`,
  ))
}

/** 差异样本（kind 可筛选；计数不受 limit 影响）。 */
export function listReconcileDiffs(
  jobId: string,
  kind?: ReconcileKind,
  limit = 100,
): Promise<ReconcileDiff[]> {
  const query = new URLSearchParams()
  if (kind) {
    query.set('kind', kind)
  }
  query.set('limit', String(limit))
  return unwrap(http.get<ApiEnvelope<ReconcileDiff[]>>(
    `${BASE}/${encodeURIComponent(jobId)}/diffs?${query.toString()}`,
  ))
}
