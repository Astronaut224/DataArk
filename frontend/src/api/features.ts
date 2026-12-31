import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { FeatureSwitchView } from '@/types/feature'

const BASE = '/v1/features'

/** 全部运行时功能开关（读：所有登录用户可见）。 */
export function getFeatureSwitches(): Promise<FeatureSwitchView[]> {
  return unwrap(http.get<ApiEnvelope<FeatureSwitchView[]>>(BASE))
}

/** 修改单个功能开关（仅 ADMIN；写审计 FEATURE_SWITCH_UPDATE）。 */
export function updateFeatureSwitch(key: string, enabled: boolean): Promise<FeatureSwitchView> {
  return unwrap(
    http.put<ApiEnvelope<FeatureSwitchView>>(`${BASE}/${encodeURIComponent(key)}`, { enabled }),
  )
}
