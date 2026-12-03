import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { AuditLogPage, AuditLogQuery } from '@/types/audit'

const BASE = '/v1/audit-logs'

/**
 * 查询审计日志（B11）。
 *
 * 只把**有值**的条件放进 query：空串会被后端当作「不筛选」，
 * 但少传参数能让 URL 与日志更短、更容易核对。
 */
export function listAuditLogs(query: AuditLogQuery = {}): Promise<AuditLogPage> {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null || value === '') {
      continue
    }
    params.set(key, String(value))
  }
  const suffix = params.toString()
  return unwrap(http.get<ApiEnvelope<AuditLogPage>>(`${BASE}${suffix ? `?${suffix}` : ''}`))
}

/** 库里实际出现过的动作，供筛选下拉。 */
export function listAuditActions(): Promise<string[]> {
  return unwrap(http.get<ApiEnvelope<string[]>>(`${BASE}/actions`))
}
