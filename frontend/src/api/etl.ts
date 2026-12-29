import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type {
  EtlCapabilities,
  EtlConvertPayload,
  EtlConvertResult,
  EtlImpactResult,
  EtlPublishState,
  EtlPublishStrategy,
  EtlPublishView,
  EtlTableConfig,
  EtlValidatePayload,
  EtlValidateResult,
} from '@/types/etl'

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

/**
 * T07 编辑方式转换（构建器 ↔ SQL）。
 *
 * 只读生成候选路由，不保存、不执行；返回 problems 时调用方不得应用 route。
 */
export function convertEtl(payload: EtlConvertPayload): Promise<EtlConvertResult> {
  return unwrap(http.post<ApiEnvelope<EtlConvertResult>>(`${BASE}/convert`, payload, { timeout: 20000 }))
}

/**
 * 影响预览（P5）：保存**之前**看这条规则会把目标端改成什么样。
 *
 * 为什么必须调服务端：行过滤是「当前状态型」语义，收紧条件会**删除**目标端既有行。
 * 前端算不出"会删多少行"（要在两侧库上 COUNT），所以这里的数字全部来自服务端，前端不再加工。
 */
export function previewEtlImpact(
  taskId: string,
  tableName: string,
  etl: EtlTableConfig | null,
): Promise<EtlImpactResult> {
  return unwrap(
    http.post<ApiEnvelope<EtlImpactResult>>(
      `/v1/etl/tasks/${taskId}/impact-preview`,
      { tableName, etl },
      { timeout: 20000 },
    ),
  )
}

/** 发布预览：只看变更与风险，不落记录（向导第一步）。 */
export function previewEtlPublish(taskId: string): Promise<EtlPublishView> {
  return unwrap(http.get<ApiEnvelope<EtlPublishView>>(`${BASE}/tasks/${taskId}/publish-preview`))
}

/** 发布 ETL 规则：显式选择存量数据怎么处理（GL7 §6.3）。 */
export function publishEtlRules(
  taskId: string,
  payload: {
    strategy: EtlPublishStrategy
    acknowledgeHighRisk?: boolean
    rangeColumn?: string
    rangeStart?: string
    rangeEnd?: string
    note?: string
  },
): Promise<EtlPublishView> {
  return unwrap(http.post<ApiEnvelope<EtlPublishView>>(`${BASE}/tasks/${taskId}/publish`, payload))
}

/** 任务当前的混合口径状态。 */
export function getEtlPublishState(taskId: string): Promise<EtlPublishState> {
  return unwrap(http.get<ApiEnvelope<EtlPublishState>>(`${BASE}/tasks/${taskId}/publish-state`))
}

/** 判断是否为"能力未启用"的 403（用于隐藏入口，而不是报错）。 */
export function isEtlDisabled(error: unknown): boolean {
  const candidate = error as { response?: { status?: number; data?: { code?: string } } }
  return candidate?.response?.status === 403 && candidate?.response?.data?.code === 'ETL_DISABLED'
}
