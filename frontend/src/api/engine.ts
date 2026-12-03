import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { EngineSettingsPayload, EngineSettingsView } from '@/types/engine'

const BASE = '/v1/engine'

/** 当前生效的准入策略（读：所有登录用户可见）。 */
export function getEngineSettings(): Promise<EngineSettingsView> {
  return unwrap(http.get<ApiEnvelope<EngineSettingsView>>(`${BASE}/settings`))
}

/** 保存准入策略（仅 ADMIN；写审计）。 */
export function updateEngineSettings(payload: EngineSettingsPayload): Promise<EngineSettingsView> {
  return unwrap(http.put<ApiEnvelope<EngineSettingsView>>(`${BASE}/settings`, payload))
}
