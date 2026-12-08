export interface TableInfo {
  name: string
  type?: string
  comment?: string
  /** 统计信息估算行数，可能缺失或过期，仅作参考 */
  estimatedRows?: number
}

export interface ColumnInfo {
  name: string
  dataType: string
  nullable: boolean
  defaultValue?: string
  /** PRI / UNI / MUL；Doris 常为空 */
  columnKey: string
  comment: string
  position: number
}

export interface IndexInfo {
  name: string
  unique: boolean
  columns: string[]
}

/** Doris Key 模型：决定更新/覆盖语义，界面上必须显式展示 */
export interface DorisKeyModel {
  type: 'UNIQUE' | 'DUPLICATE' | 'AGGREGATE' | string
  keyColumns: string[]
  distributionColumns: string[]
  buckets?: number
  replicationNum?: number
  /** enable_unique_key_merge_on_write；undefined 表示后端没解析到（未知，不等于 false） */
  mergeOnWrite?: boolean
  /** enable_mow_light_delete；为 true 时 DELETE 会删行但自报 0 行（见 B68） */
  mowLightDelete?: boolean
}

export interface TableSchema {
  database: string
  table: string
  tableType?: string
  tableComment?: string
  engine?: string
  columns: ColumnInfo[]
  indexes: IndexInfo[]
  keyModel?: DorisKeyModel
  ddl?: string
  truncated: boolean
}

export const KEY_MODEL_HINTS: Record<string, string> = {
  UNIQUE:
    'UNIQUE KEY：按 Key 覆盖写入。若没有 Sequence Column，历史旧版本可能覆盖较新版本，补数前需确认版本策略。',
  DUPLICATE: 'DUPLICATE KEY：仅追加，不做去重，适合日志类数据。',
  AGGREGATE: 'AGGREGATE KEY：按聚合函数合并同 Key 数据，写入语义与明细表不同。',
}
