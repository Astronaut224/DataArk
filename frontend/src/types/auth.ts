/**
 * 鉴权相关类型（B12）。
 *
 * 注意：{@link AuthUser} **没有** passwordHash 字段 —— 后端视图也不含该字段，
 * 前端连「拿到哈希」的可能都不保留。
 */
export interface AuthUser {
  id: string
  username: string
  displayName?: string
  role: 'ADMIN' | 'OPERATOR' | 'VIEWER'
  enabled: boolean
  lastLoginAt?: string
}

export interface LoginResult {
  /** 不透明随机 token，只在登录响应里出现一次；服务端登出即失效 */
  token: string
  expiresAt: string
  user: AuthUser
}
