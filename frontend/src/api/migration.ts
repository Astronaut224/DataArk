import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { MigrationView } from '@/types/task'

const BASE = '/v1/migrations'

/** 上传 .kjb / .ktr / .zip；zip 内多个文件会返回多条记录。 */
export function uploadMigration(file: File): Promise<MigrationView[]> {
  const form = new FormData()
  form.append('file', file)
  return unwrap(http.post<ApiEnvelope<MigrationView[]>>(BASE, form, {
    headers: { 'Content-Type': 'multipart/form-data' },
  }))
}

export function listMigrations(limit = 50): Promise<MigrationView[]> {
  return unwrap(http.get<ApiEnvelope<MigrationView[]>>(`${BASE}?limit=${limit}`))
}

export function getMigration(id: string): Promise<MigrationView> {
  return unwrap(http.get<ApiEnvelope<MigrationView>>(`${BASE}/${encodeURIComponent(id)}`))
}

/** 单表映射（重算草稿的输入）。 */
export interface DraftTableInput {
  sourceTable: string
  sinkTable: string
  columns: { sourceColumn: string; sinkColumn: string }[]
}

/**
 * 用人工修正后的映射重算草稿（V0.3.0 迁移向导闭环）。
 *
 * 整体替换 tables 而不是打补丁：接口语义简单，也避免"改了一半"的歧义。
 * 后端只改 draft，原始 report 保持不变。
 */
export function updateMigrationDraft(id: string, tables: DraftTableInput[]): Promise<MigrationView> {
  return unwrap(
    http.post<ApiEnvelope<MigrationView>>(`${BASE}/${encodeURIComponent(id)}/draft`, { tables }),
  )
}
