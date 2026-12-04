import { isAxiosError } from 'axios'

export type ApiErrorKind = 'network' | 'timeout' | 'http' | 'contract'

/**
 * 面向用户的可读错误。
 *
 * - 不携带后端堆栈、SQL、连接串；
 * - `fieldErrors` 用于表单逐字段提示（后端 VALIDATION_FAILED 时返回）。
 */
export class ApiError extends Error {
  constructor(
    message: string,
    readonly kind: ApiErrorKind,
    readonly status?: number,
    readonly code?: string,
    readonly fieldErrors?: Record<string, string>,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

/** 是否为「请求超时」——注意它不等于失败：后端可能仍在继续，需要按"待确认"处理。 */
export function isTimeoutError(error: unknown): boolean {
  return toApiError(error).kind === 'timeout'
}

export function toApiError(error: unknown): ApiError {
  if (error instanceof ApiError) {
    return error
  }
  if (!isAxiosError(error)) {
    return new ApiError(error instanceof Error ? error.message : '未知错误', 'network')
  }
  if (error.code === 'ECONNABORTED' || error.code === 'ETIMEDOUT') {
    return new ApiError('请求超时：后端服务未在预期时间内响应', 'timeout')
  }
  if (error.response) {
    const body = error.response.data as { code?: string; message?: string; errors?: Record<string, string> } | undefined
    return new ApiError(
      body?.message || `后端返回 HTTP ${error.response.status}`,
      'http',
      error.response.status,
      body?.code,
      body?.errors ?? undefined,
    )
  }
  return new ApiError('无法连接后端服务，请确认 dataark-server 已启动且端口可达', 'network')
}
