/**
 * 只读查询的类型（ADR-0042）。
 *
 * 单元格取值的约定（后端保证，前端不要自行猜测）：
 * - `null` = SQL NULL，**与空串 `''` 不是一回事**；
 * - 字符串 = 文本 / 超出 2^53-1 的 BIGINT / DECIMAL / 日期时间 / 二进制十六进制预览；
 * - 数字 = 安全范围内的整数或浮点。
 * 所以渲染时不要对"看起来像数字"的字符串做 `Number()` 转换，会把精度丢掉。
 */

export interface QueryColumn {
  name: string
  /** 数据库类型原文，如 BIGINT、decimalv3(12, 2) */
  type: string
}

export type QueryCell = string | number | boolean | null

export interface QueryResult {
  columns: QueryColumn[]
  rows: QueryCell[][]
  rowCount: number
  /** 被行数或字节上限截断：必须提示"这不是全部数据" */
  truncated: boolean
  elapsedMs: number
  warnings: string[]
}

export interface RunQueryPayload {
  sql: string
  maxRows?: number
  timeoutSeconds?: number
}

export interface TableRowsQuery {
  limit?: number
  offset?: number
  orderBy?: string
  order?: 'ASC' | 'DESC'
}

/** 数据页默认每页行数：与后端默认上限同量级，翻页时由用户显式调整。 */
export const PAGE_SIZES = [50, 100, 200, 500] as const
export const DEFAULT_PAGE_SIZE = 100

/** 最近执行过的 SQL 保留条数（只存在浏览器本地，不落库） */
export const SQL_HISTORY_LIMIT = 10
