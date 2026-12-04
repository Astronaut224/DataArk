/**
 * CSV 生成与下载（供「差异清单」导出用）。
 *
 * 为什么不用现成库：只需要 RFC4180 的引号转义规则，为此引入依赖不值得；
 * 而 Excel 打开中文 CSV 必须带 UTF-8 BOM，否则中文列名会变乱码——这点库也常常漏。
 */

/** 需要引用包裹的情形：含逗号、引号、换行、或首尾空白。 */
function needsQuote(value: string): boolean {
  return /[",\r\n]/.test(value) || value !== value.trim()
}

/** 单个单元格转义：双引号翻倍，并按需加引号。 */
export function csvCell(value: unknown): string {
  if (value === null || value === undefined) {
    return ''
  }
  const text = String(value)
  return needsQuote(text) ? `"${text.replace(/"/g, '""')}"` : text
}

/**
 * 生成 CSV 文本（不含 BOM）。
 *
 * @param header 表头（列名）
 * @param rows   数据行；每个单元格按需转义
 */
export function toCsv(header: string[], rows: Array<Array<unknown>>): string {
  const lines = [header.map(csvCell).join(',')]
  for (const row of rows) {
    lines.push(row.map(csvCell).join(','))
  }
  return lines.join('\r\n')
}

/** 下载为文件：加 UTF-8 BOM，Excel 双击打开不乱码。 */
export function downloadCsv(filename: string, csv: string): void {
  // BOM：Excel 依据它判定 UTF-8，否则中文表头会显示为乱码
  const blob = new Blob([`\ufeff${csv}`], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  try {
    const link = document.createElement('a')
    link.href = url
    link.download = filename
    link.style.display = 'none'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
  } finally {
    URL.revokeObjectURL(url)
  }
}

/** 文件名用时间戳，避免多次导出互相覆盖。 */
export function csvTimestamp(now: Date = new Date()): string {
  const pad = (value: number) => String(value).padStart(2, '0')
  return `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}`
    + `-${pad(now.getHours())}${pad(now.getMinutes())}${pad(now.getSeconds())}`
}
