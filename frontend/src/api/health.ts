import type { ApiEnvelope } from '@/types/api'
import { http } from './http'
import { ApiError, toApiError } from './errors'
import type { HealthData } from '@/types/health'

/**
 * 读取后端健康状态，并做最小契约校验。
 *
 * 之所以在前端校验 code/data，是为了在后端契约漂移时立即报错，
 * 而不是把 undefined 当成“健康”渲染（避免假成功）。
 */
export async function fetchHealth(): Promise<ApiEnvelope<HealthData>> {
  let response
  try {
    response = await http.get<ApiEnvelope<HealthData>>('/v1/health')
  } catch (error) {
    throw toApiError(error)
  }

  const envelope = response.data
  if (!envelope || envelope.code !== 'OK' || !envelope.data || typeof envelope.data.status !== 'string') {
    throw new ApiError('健康检查响应不符合接口契约（缺少 code=OK 或 data.status）', 'contract', response.status)
  }
  return envelope
}
