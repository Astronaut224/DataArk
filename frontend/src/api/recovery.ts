import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { RecoveryCandidate, RecoveryJob } from '@/types/recovery'

/**
 * 作业恢复（ADR-0057 / B69）。
 *
 * <p>两步式是刻意的：`createJob` **不提交任何作业**，只是把当前候选快照成计划；
 * 真正提交要再调 `startJob`。误点一下不该等于把几十个作业同时拉起来。
 */
const BASE = '/v1/recovery'

/** 可恢复候选（作业被判定「在 Flink 中已不存在」）。 */
export function listCandidates(): Promise<RecoveryCandidate[]> {
  return unwrap(http.get<ApiEnvelope<RecoveryCandidate[]>>(`${BASE}/candidates`))
}

/** 创建恢复会话：只做计划，**不提交作业**。已有未结束会话时后端返回 409。 */
export function createJob(): Promise<RecoveryJob> {
  return unwrap(http.post<ApiEnvelope<RecoveryJob>>(`${BASE}/jobs`))
}

/** 最近的恢复会话（新的在前）。 */
export function listJobs(limit = 10): Promise<RecoveryJob[]> {
  return unwrap(http.get<ApiEnvelope<RecoveryJob[]>>(`${BASE}/jobs`, { params: { limit } }))
}

export function getJob(id: string): Promise<RecoveryJob> {
  return unwrap(http.get<ApiEnvelope<RecoveryJob>>(`${BASE}/jobs/${encodeURIComponent(id)}`))
}

/**
 * 启动会话：后台单线程逐条提交，接口立即返回。
 *
 * <p>超时放宽到 30 秒：接口只是派发，但后端要抢启动权并落库；
 * 全局 8 秒在慢磁盘上偶发不够。真正的进度靠轮询 `getJob`。
 */
export function startJob(id: string): Promise<RecoveryJob> {
  return unwrap(http.post<ApiEnvelope<RecoveryJob>>(
    `${BASE}/jobs/${encodeURIComponent(id)}/start`,
    undefined,
    { timeout: 30000 },
  ))
}

/** 取消会话：未执行的条目不提交（已提交的不回滚）。 */
export function cancelJob(id: string): Promise<RecoveryJob> {
  return unwrap(http.post<ApiEnvelope<RecoveryJob>>(`${BASE}/jobs/${encodeURIComponent(id)}/cancel`))
}

/**
 * 确认「全量重扫」：只对 `NEED_DECISION` 的明细有效，`reason` 必填。
 *
 * <p>这是平台唯一一个"替人执行全量重扫"的入口，所以原因要写进审计
 * （审计动作 `RECOVERY_FULL_RESTART`）。超时放宽：提交同样要读表结构、
 * 探测时区、让 Flink 接受，现场常超 8 秒。
 */
export function confirmFullRestart(jobId: string, itemId: number, reason: string): Promise<RecoveryJob> {
  return unwrap(http.post<ApiEnvelope<RecoveryJob>>(
    `${BASE}/jobs/${encodeURIComponent(jobId)}/items/${itemId}/confirm`,
    { reason },
    { timeout: 120000 },
  ))
}
