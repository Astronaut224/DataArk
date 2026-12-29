import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type {
  FlinkSqlCapabilities,
  FlinkSqlValidatePayload,
  FlinkSqlValidateResult,
} from '@/types/flinkSql'

const BASE = '/v1/flink-sql'

/**
 * 能力清单（服务端唯一真源）。
 *
 * 功能开关关闭时服务端返回 403 + FLINK_SQL_DISABLED；调用方据此隐藏入口。
 */
export function getFlinkSqlCapabilities(): Promise<FlinkSqlCapabilities> {
  return unwrap(http.get<ApiEnvelope<FlinkSqlCapabilities>>(`${BASE}/capabilities`))
}

/**
 * 草稿校验（不保存、不提交作业）。
 *
 * L4 首次会加载 Flink/连接器类并编译，给足 45s 超时；静态错误会在 200 的
 * `status/problems` 中返回，只有网络/开关等请求级错误才 reject。
 */
export function validateFlinkSql(payload: FlinkSqlValidatePayload): Promise<FlinkSqlValidateResult> {
  return unwrap(
    http.post<ApiEnvelope<FlinkSqlValidateResult>>(`${BASE}/validate`, payload, { timeout: 45000 }),
  )
}

/** 判断是否为“功能未启用”的 403（用于提示/隐藏，而不是当成校验失败）。 */
export function isFlinkSqlDisabled(error: unknown): boolean {
  const candidate = error as { response?: { status?: number; data?: { code?: string } } }
  return (
    candidate?.response?.status === 403 &&
    candidate?.response?.data?.code === 'FLINK_SQL_DISABLED'
  )
}
