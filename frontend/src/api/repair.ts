import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { RepairPlanPayload, RepairView } from '@/types/repair'

const BASE = '/v1/tasks'

/** 某任务的修复记录（B29）。 */
export function listRepairs(taskId: string): Promise<RepairView[]> {
  return unwrap(http.get<ApiEnvelope<RepairView[]>>(
    `${BASE}/${encodeURIComponent(taskId)}/repairs`,
  ))
}

/**
 * 创建修复计划：**不删除任何数据**，只做复核 + 落快照 + 返回预览。
 *
 * 必须带 `acknowledgeDestructive: true` 与非空 `reason`（后端 400 兜底），
 * 删除要再调 `confirmRepair`。
 */
export function planRepair(taskId: string, payload: RepairPlanPayload): Promise<RepairView> {
  return unwrap(http.post<ApiEnvelope<RepairView>>(
    `${BASE}/${encodeURIComponent(taskId)}/repairs`,
    payload,
  ))
}

export function getRepair(id: string): Promise<RepairView> {
  return unwrap(http.get<ApiEnvelope<RepairView>>(`/v1/repairs/${encodeURIComponent(id)}`))
}

/** 确认并执行删除（后端会在执行前再复核一次）。 */
export function confirmRepair(id: string): Promise<RepairView> {
  return unwrap(http.post<ApiEnvelope<RepairView>>(`/v1/repairs/${encodeURIComponent(id)}/confirm`))
}

export function cancelRepair(id: string): Promise<RepairView> {
  return unwrap(http.post<ApiEnvelope<RepairView>>(`/v1/repairs/${encodeURIComponent(id)}/cancel`))
}
