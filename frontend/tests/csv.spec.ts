import { describe, expect, it } from 'vitest'
import { csvCell, csvTimestamp, toCsv } from '@/utils/csv'

/**
 * CSV 导出（差异清单）。
 *
 * 现场需求 2026-12-04：核对出的多余键只能在页面上看/复制，几百个就没法操作了，
 * 要能导出成表格去核对、去分批删。转义错了会串列，比不导出更糟。
 */
describe('CSV 导出', () => {
  it('普通值不加引号', () => {
    expect(csvCell('t_order_attachment')).toBe('t_order_attachment')
    expect(csvCell(123)).toBe('123')
    expect(csvCell(null)).toBe('')
    expect(csvCell(undefined)).toBe('')
  })

  it('含逗号/引号/换行必须加引号并转义引号', () => {
    expect(csvCell('a,b')).toBe('"a,b"')
    expect(csvCell('he said "hi"')).toBe('"he said ""hi"""')
    expect(csvCell('line1\nline2')).toBe('"line1\nline2"')
  })

  it('首尾空白也加引号（否则 Excel 会吃掉空格）', () => {
    expect(csvCell(' pad ')).toBe('" pad "')
  })

  it('整体：表头 + 行，CRLF 分隔', () => {
    const csv = toCsv(['键', '源端'], [['1', 'a,b'], ['2', '']])
    expect(csv).toBe('键,源端\r\n1,"a,b"\r\n2,')
  })

  it('时间戳格式固定为 yyyyMMdd-HHmmss', () => {
    expect(csvTimestamp(new Date(2026, 11, 4, 13, 5, 7))).toBe('20261204-130507')
  })
})
