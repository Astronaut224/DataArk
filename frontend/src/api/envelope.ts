import type { AxiosResponse } from 'axios'
import type { ApiEnvelope } from '@/types/api'
import { ApiError, toApiError } from './errors'

/**
 * 解包统一响应：只有 `code = OK` 才返回 data。
 *
 * 后端契约漂移（缺 data / 非 OK）时抛 `contract` 错误，避免页面把 undefined
 * 渲染成“成功”。服务端返回的业务错误码与字段错误会透传给表单。
 */
export async function unwrap<T>(request: Promise<AxiosResponse<ApiEnvelope<T>>>): Promise<T> {
  let response: AxiosResponse<ApiEnvelope<T>>
  try {
    response = await request
  } catch (error) {
    throw toApiError(error)
  }

  const envelope = response.data
  if (!envelope || envelope.code !== 'OK') {
    throw new ApiError(
      envelope?.message || '后端响应不符合接口契约',
      'contract',
      response.status,
      envelope?.code,
      envelope?.errors ?? undefined,
    )
  }
  return envelope.data
}
