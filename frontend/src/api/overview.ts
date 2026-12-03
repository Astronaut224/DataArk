import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { OverviewRunItem, OverviewSummary } from '@/types/overview'

/**
 * 运行总览（V0.3.0 只读聚合）。
 *
 * 为什么不在前端拼多个接口：
 * 1. 首页要「异常任务数」，现有接口只有 `/runs/active`（不含已结束的失败运行），拿不到；
 * 2. 逐任务拉 `/tasks/{id}/runs` 会变成 N+1 次请求，任务多了首页就打不动；
 * 3. 让服务端一次 SQL 聚合，才能保证「数值」与「状态」同源（不会数值说有、状态说没有）。
 */

/** 总览聚合一屏所需的全部数据。 */
export function getOverviewSummary(window = '24h'): Promise<OverviewSummary> {
  return unwrap(http.get<ApiEnvelope<OverviewSummary>>('/v1/overview/summary', { params: { window } }))
}

export interface RunsQuery {
  limit?: number
  taskId?: string
  status?: string
}

/** 跨任务运行记录（运维中心 → 运行日志）。 */
export function listRuns(query: RunsQuery = {}): Promise<OverviewRunItem[]> {
  return unwrap(
    http.get<ApiEnvelope<{ items: OverviewRunItem[] }>>('/v1/runs', {
      params: {
        limit: query.limit ?? 50,
        ...(query.taskId ? { taskId: query.taskId } : {}),
        ...(query.status ? { status: query.status } : {}),
      },
    }),
  ).then((data) => data.items)
}
