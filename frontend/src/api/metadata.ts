import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { TableInfo, TableSchema } from '@/types/metadata'

const BASE = '/v1/datasources'

export function listTables(datasourceId: string): Promise<TableInfo[]> {
  return unwrap(http.get<ApiEnvelope<TableInfo[]>>(`${BASE}/${encodeURIComponent(datasourceId)}/tables`))
}

export function readTableSchema(datasourceId: string, table: string): Promise<TableSchema> {
  return unwrap(
    http.get<ApiEnvelope<TableSchema>>(`${BASE}/${encodeURIComponent(datasourceId)}/schema`, {
      params: { table },
    }),
  )
}
