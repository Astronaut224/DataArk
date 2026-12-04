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
 *
 * <p>超时单独放宽到 120 秒：这一步要**重新扫两侧全表取差集**（核对只存抽样差异，
 * 用抽样删等于"修一部分、假装修完"），现场几十万行的表远超全局 8 秒默认值。
 * 用 8 秒会把「后端其实已经算完并落了待确认计划」误报成失败（现场 2026-12-04：
 * 超时后重试被 409「该任务已有待确认的修复」顶住，界面上又看不到那份计划）。
 *
 * <p>后端对同一核对作业的重复请求是**幂等**的：返回已有的 `PENDING` 计划（HTTP 200），
 * 不重新复核、也不会多出一条记录。
 */
export function planRepair(taskId: string, payload: RepairPlanPayload): Promise<RepairView> {
  return unwrap(http.post<ApiEnvelope<RepairView>>(
    `${BASE}/${encodeURIComponent(taskId)}/repairs`,
    payload,
    { timeout: 120000 },
  ))
}

export function getRepair(id: string): Promise<RepairView> {
  return unwrap(http.get<ApiEnvelope<RepairView>>(`/v1/repairs/${encodeURIComponent(id)}`))
}

/**
 * 确认并执行删除（后端会在执行前再复核一次）。
 *
 * <p>超时同样放宽到 120 秒：执行前那次复核也是全表重扫，然后才分批 DELETE。
 * 8 秒会把「已经删了」误报成失败——用户很可能再点一次，得到 409「只有待确认的修复可以执行」，
 * 反而误以为"没成功"。超时后请按修复 id 查询真实状态，不要重复确认。
 */
export function confirmRepair(id: string): Promise<RepairView> {
  return unwrap(http.post<ApiEnvelope<RepairView>>(
    `/v1/repairs/${encodeURIComponent(id)}/confirm`,
    undefined,
    { timeout: 120000 },
  ))
}

export function cancelRepair(id: string): Promise<RepairView> {
  return unwrap(http.post<ApiEnvelope<RepairView>>(`/v1/repairs/${encodeURIComponent(id)}/cancel`))
}
