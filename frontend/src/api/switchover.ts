import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { SwitchoverPayload, SwitchoverView } from '@/types/switchover'

const BASE = '/v1/tasks'

/** 某任务的切换记录（B04）。 */
export function listSwitchovers(taskId: string): Promise<SwitchoverView[]> {
  return unwrap(http.get<ApiEnvelope<SwitchoverView[]>>(
    `${BASE}/${encodeURIComponent(taskId)}/switchovers`,
  ))
}

/**
 * 创建切换：只落 PENDING，**不会**启动新版本。
 *
 * 启动第二个写同一张表的作业必须由人再点一次「确认」，所以这里刻意拆成两个动作。
 */
export function createSwitchover(taskId: string, payload: SwitchoverPayload): Promise<SwitchoverView> {
  return unwrap(http.post<ApiEnvelope<SwitchoverView>>(
    `${BASE}/${encodeURIComponent(taskId)}/switchovers`,
    payload,
  ))
}

export function getSwitchover(id: string): Promise<SwitchoverView> {
  return unwrap(http.get<ApiEnvelope<SwitchoverView>>(
    `/v1/switchovers/${encodeURIComponent(id)}`,
  ))
}

export function confirmSwitchover(id: string): Promise<SwitchoverView> {
  return unwrap(http.post<ApiEnvelope<SwitchoverView>>(
    `/v1/switchovers/${encodeURIComponent(id)}/confirm`,
  ))
}

export function cancelSwitchover(id: string): Promise<SwitchoverView> {
  return unwrap(http.post<ApiEnvelope<SwitchoverView>>(
    `/v1/switchovers/${encodeURIComponent(id)}/cancel`,
  ))
}
