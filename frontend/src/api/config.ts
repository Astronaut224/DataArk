export const DEFAULT_API_BASE_URL = '/api'

/**
 * 归一化 API 基础路径：
 * - 空值回落到 /api
 * - 去掉结尾的斜杠，避免拼出 //v1/health
 * - 纯斜杠（如 "/"）保留为 "/"
 */
export function normalizeBaseUrl(raw: string | null | undefined): string {
  const value = (raw ?? '').trim()
  if (value === '') {
    return DEFAULT_API_BASE_URL
  }
  const trimmed = value.replace(/\/+$/, '')
  return trimmed === '' ? '/' : trimmed
}

export const API_BASE_URL = normalizeBaseUrl(import.meta.env.VITE_API_BASE_URL)
