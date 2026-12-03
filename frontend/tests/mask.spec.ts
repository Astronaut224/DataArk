import { describe, expect, it } from 'vitest'
import { maskSensitive, maskSummary } from '@/utils/mask'

/**
 * 脱敏用例（V0.3.0）。
 *
 * 这些断言的价值在于：每一条都对应一次"审计页面把口令漏出去"的真实风险。
 */
describe('maskSensitive', () => {
  it('键值对里的口令/令牌被打码，字段名保留', () => {
    expect(maskSensitive('name=订单,password=Abc123!@#,host=10.0.0.1')).toBe(
      'name=订单,password=***,host=10.0.0.1',
    )
    expect(maskSensitive('token=eyJhbGciOiJIUzI1NiJ9')).toBe('token=***')
    expect(maskSensitive('pwd: 123456')).toBe('pwd: ***')
    expect(maskSensitive('secret=topsecret')).toBe('secret=***')
  })

  it('连接串里的口令被打码，但账号与主机会保留（排障需要）', () => {
    expect(maskSensitive('jdbc:mysql://sync:Passw0rd@10.0.0.5:3306/demo')).toBe(
      'jdbc:mysql://sync:***@10.0.0.5:3306/demo',
    )
  })

  it('Bearer / Basic 认证头的凭据被打码', () => {
    expect(maskSensitive('Authorization: Bearer abcdef123456')).toContain('Bearer ***')
    expect(maskSensitive('Basic dXNlcjpwYXNz')).toBe('Basic ***')
  })

  it('不含敏感内容时逐字不变（不做无意义的改写）', () => {
    const plain = 'table=orders,rows=4,truncated=false'
    expect(maskSensitive(plain)).toBe(plain)
  })

  it('null / 空串安全返回', () => {
    expect(maskSensitive(null)).toBe('')
    expect(maskSensitive(undefined)).toBe('')
    expect(maskSensitive('')).toBe('')
  })

  it('多处敏感内容全部打码', () => {
    const text = 'password=a1,token=t2,url=jdbc:mysql://u:p@h:1/d'
    const masked = maskSensitive(text)
    expect(masked).not.toContain('a1')
    expect(masked).not.toContain('t2')
    expect(masked).not.toContain(':p@')
  })
})

describe('maskSummary', () => {
  it('先脱敏再截断：不能因为截断漏掉后半段口令', () => {
    const long = `password=${'x'.repeat(80)},host=10.0.0.1`
    const summary = maskSummary(long, 20)
    expect(summary).not.toContain('x'.repeat(10))
    expect(summary.endsWith('…')).toBe(true)
  })

  it('短文本原样返回，不额外加省略号', () => {
    expect(maskSummary('table=orders')).toBe('table=orders')
  })

  it('换行被压成单行（列表里不能撑高行）', () => {
    expect(maskSummary('a=1\nb=2')).toBe('a=1 b=2')
  })
})
