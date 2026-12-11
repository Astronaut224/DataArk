import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { EtlCapabilities, EtlValidatePayload, EtlValidateResult } from '@/types/etl'

const BASE = '/v1/etl'

/**
 * 能力清单。
 *
 * 函数白名单、可用类型与禁止项全部来自服务端（引擎的能力定义），
 * **前端不维护第二套规则**——否则两边一旦漂移，用户会在界面上看到"能用"却被后端拒绝。
 *
 * 开关关闭时服务端返回 403（ETL_DISABLED），调用方据此隐藏入口。
 */
export function getEtlCapabilities(): Promise<EtlCapabilities> {
  return unwrap(http.get<ApiEnvelope<EtlCapabilities>>(`${BASE}/capabilities`))
}

/**
 * 校验 + 可选样本试算。
 *
 * - 静态校验与 L4 编译校验都在服务端**离线**完成，**不会提交 Flink 作业**，
 *   所以用户频繁点"校验"不会在集群上堆作业；
 * - `sampleTrial=true` 才会真的查一次源库（只读、限行、有审计）。
 */
export function validateEtl(payload: EtlValidatePayload): Promise<EtlValidateResult> {
  return unwrap(http.post<ApiEnvelope<EtlValidateResult>>(`${BASE}/validate`, payload, { timeout: 20000 }))
}

/** 判断是否为"能力未启用"的 403（用于隐藏入口，而不是报错）。 */
export function isEtlDisabled(error: unknown): boolean {
  const candidate = error as { response?: { status?: number; data?: { code?: string } } }
  return candidate?.response?.status === 403 && candidate?.response?.data?.code === 'ETL_DISABLED'
}
