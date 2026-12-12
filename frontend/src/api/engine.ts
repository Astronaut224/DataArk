import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type {
  DedicatedClusterCapacity,
  DestroyClusterResult,
  EngineSettingsPayload,
  EngineSettingsView,
} from '@/types/engine'

const BASE = '/v1/engine'

/** 当前生效的准入策略（读：所有登录用户可见）。 */
export function getEngineSettings(): Promise<EngineSettingsView> {
  return unwrap(http.get<ApiEnvelope<EngineSettingsView>>(`${BASE}/settings`))
}

/** 保存准入策略（仅 ADMIN；写审计）。 */
export function updateEngineSettings(payload: EngineSettingsPayload): Promise<EngineSettingsView> {
  return unwrap(http.put<ApiEnvelope<EngineSettingsView>>(`${BASE}/settings`, payload))
}

/** 专属集群容量与实例清单（S1 方案 A；未开启时 enabled=false、清单为空）。 */
export function getDedicatedClusters(): Promise<DedicatedClusterCapacity> {
  return unwrap(http.get<ApiEnvelope<DedicatedClusterCapacity>>(`${BASE}/clusters`))
}

/**
 * 强制销毁某个专属集群（仅 ADMIN）。
 *
 * 不是正常停止：不生成保存点，只回收资源。正常停机走运行的「停止」。
 */
export function destroyDedicatedCluster(clusterId: string): Promise<DestroyClusterResult> {
  return unwrap(http.post<ApiEnvelope<DestroyClusterResult>>(`${BASE}/clusters/${clusterId}/destroy`, {}))
}
