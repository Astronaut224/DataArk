/** 后端统一响应包装（与 docs/openapi/dataark-api-v1.yaml 保持一致）。 */
export interface ApiEnvelope<T> {
  code: string
  message: string
  data: T
  traceId: string
  /** 仅参数校验失败时出现：字段名 → 可读原因 */
  errors?: Record<string, string> | null
}
