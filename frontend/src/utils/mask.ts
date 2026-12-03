/**
 * 敏感信息脱敏（V0.3.0）。
 *
 * 为什么在**展示层**做而不是在审计落库时做：
 * 1. 审计记录必须保持完整可追责，落库前打码就再也无法复原"当时到底传了什么"；
 * 2. 脱敏是"给谁看"的问题——列表页、详情抽屉、将来的导出都应走同一套规则，
 *    放在前端入口处最不容易漏；
 * 3. 真正不能落库的东西（明文密码）后端本来就不会写进 detail。
 *
 * 规则尽量保守：宁可多打码，也不要漏一条。命中后保留字段名便于判断"改的是哪个字段"。
 */

const PLACEHOLDER = '***'

/** 键值对形式的凭据：password=xxx / pwd: xxx / token=xxx / secret=xxx / apiKey=xxx */
/*
 * 注意：这里**不包含** authorization —— 它是认证方案（Bearer/Basic），
 * 由下面的 AUTH_HEADER 单独处理；放进键值规则会先把 "Bearer" 打码，
 * 变成 "Authorization: *** ***" 这种既难看又丢信息的输出。
 */
const KV_SECRET =
  /((?:password|passwd|pwd|secret|token|access[_-]?key|secret[_-]?key|api[_-]?key)\s*[=:]\s*)("[^"]*"|'[^']*'|[^\s,;&)\]}"']+)/gi

/** JDBC / HTTP 连接串里的账号口令：jdbc:mysql://user:pass@host 或 http://user:pass@host */
const URL_CREDENTIAL = /(\/\/)([^/\s:@]+):([^/\s@]+)@/g

/** Bearer / Basic 认证头 */
const AUTH_HEADER = /\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{6,}/gi

/**
 * 对任意文本打码。null/undefined 原样返回，避免调用方到处判空。
 */
export function maskSensitive(text: string | null | undefined): string {
  if (text === null || text === undefined || text === '') {
    return ''
  }
  return text
    .replace(AUTH_HEADER, (_all, scheme: string) => `${scheme} ${PLACEHOLDER}`)
    .replace(URL_CREDENTIAL, (_all, slashes: string, user: string) => `${slashes}${user}:${PLACEHOLDER}@`)
    .replace(KV_SECRET, (_all, key: string) => `${key}${PLACEHOLDER}`)
}

/**
 * 生成列表用的短摘要：单行、限长，**先脱敏再截断**。
 *
 * 顺序很重要：先截断再脱敏，会把"password=abc12345"截成"password=abc"而漏掉后半段，
 * 也会让正则匹配不到完整键值对。
 */
export function maskSummary(text: string | null | undefined, limit = 60): string {
  const masked = maskSensitive(text).replace(/\s+/g, ' ').trim()
  if (masked.length <= limit) {
    return masked
  }
  return `${masked.slice(0, limit)}…`
}
