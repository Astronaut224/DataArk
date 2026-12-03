import { describe, expect, it } from 'vitest'
import { DEFAULT_API_BASE_URL, normalizeBaseUrl } from '@/api/config'

describe('normalizeBaseUrl', () => {
  it('空值回落到默认前缀', () => {
    expect(normalizeBaseUrl(undefined)).toBe(DEFAULT_API_BASE_URL)
    expect(normalizeBaseUrl(null)).toBe(DEFAULT_API_BASE_URL)
    expect(normalizeBaseUrl('   ')).toBe(DEFAULT_API_BASE_URL)
  })

  it('去掉结尾斜杠，避免拼出 //v1/health', () => {
    expect(normalizeBaseUrl('/api/')).toBe('/api')
    expect(normalizeBaseUrl('/api///')).toBe('/api')
    expect(normalizeBaseUrl('http://127.0.0.1:8080/api/')).toBe('http://127.0.0.1:8080/api')
  })

  it('纯斜杠保留为根路径', () => {
    expect(normalizeBaseUrl('/')).toBe('/')
  })
})
