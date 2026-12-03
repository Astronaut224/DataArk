import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { QueryResult, RunQueryPayload, TableRowsQuery } from '@/types/query'

const BASE = '/v1/datasources'

/** 分页浏览表数据（SQL 由服务端拼接，前端只传表名与排序/分页参数）。 */
export function browseTableRows(
  datasourceId: string,
  table: string,
  query: TableRowsQuery = {},
): Promise<QueryResult> {
  return unwrap(
    http.get<ApiEnvelope<QueryResult>>(
      `${BASE}/${encodeURIComponent(datasourceId)}/tables/${encodeURIComponent(table)}/rows`,
      { params: query },
    ),
  )
}

/** 执行只读 SQL（后端守卫会拒绝任何写操作）。 */
export function runReadOnlyQuery(datasourceId: string, payload: RunQueryPayload): Promise<QueryResult> {
  return unwrap(
    http.post<ApiEnvelope<QueryResult>>(`${BASE}/${encodeURIComponent(datasourceId)}/query`, payload),
  )
}
