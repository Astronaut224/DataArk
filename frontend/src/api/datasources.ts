import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { ConnectionTestResult, DataSource, DataSourcePayload, TableBounds } from '@/types/datasource'

const BASE = '/v1/datasources'

export function listDataSources(): Promise<DataSource[]> {
  return unwrap(http.get<ApiEnvelope<DataSource[]>>(BASE))
}

export function getDataSource(id: string): Promise<DataSource> {
  return unwrap(http.get<ApiEnvelope<DataSource>>(`${BASE}/${encodeURIComponent(id)}`))
}

export function createDataSource(payload: DataSourcePayload): Promise<DataSource> {
  return unwrap(http.post<ApiEnvelope<DataSource>>(BASE, payload))
}

export function updateDataSource(id: string, payload: DataSourcePayload): Promise<DataSource> {
  return unwrap(http.put<ApiEnvelope<DataSource>>(`${BASE}/${encodeURIComponent(id)}`, payload))
}

export function deleteDataSource(id: string): Promise<void> {
  return unwrap(http.delete<ApiEnvelope<void>>(`${BASE}/${encodeURIComponent(id)}`)).then(() => undefined)
}

/** 保存前试连：使用表单里的临时凭据，不落库。 */
export function testConnection(payload: DataSourcePayload): Promise<ConnectionTestResult> {
  return unwrap(http.post<ApiEnvelope<ConnectionTestResult>>(`${BASE}/test`, payload))
}

/** 测试已保存的数据源；password 仅在临时覆盖时传入（不写库）。 */
export function testStoredDataSource(id: string, password?: string): Promise<ConnectionTestResult> {
  const body = password ? { password } : {}
  return unwrap(http.post<ApiEnvelope<ConnectionTestResult>>(`${BASE}/${encodeURIComponent(id)}/test`, body))
}

/**
 * 单列取值区间（补数/核对一键填充）。
 *
 * 后端只执行 `SELECT MIN(col), MAX(col)`，并按左闭右开给出建议起止值，
 * 免去「去数据库写 SQL 查 max(id)」这一步。
 */
export function fetchTableBounds(id: string, table: string, column: string): Promise<TableBounds> {
  return unwrap(
    http.post<ApiEnvelope<TableBounds>>(`${BASE}/${encodeURIComponent(id)}/bounds`, { table, column }),
  )
}
