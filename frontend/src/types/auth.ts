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
  /**
   * 是否允许通过统一登录（SSO）进入。
   *
   * 用可选字段：老后端（未升级）不会返回它，前端按 `undefined` 当"未放行"处理即可，
   * 不能让一个字段缺失把整张用户表渲染挂掉。
   */
  ssoLoginAllowed?: boolean
  /** 账号来源：人工创建 / 统一登录自动创建（只读事实，不是开关）。 */
  source?: 'password' | 'sso'
}

export interface LoginResult {
  /** 不透明随机 token，只在登录响应里出现一次；服务端登出即失效 */
  token: string
  expiresAt: string
  user: AuthUser
}

/**
 * 统一登录换票结果：与 {@link LoginResult} 同构，另带**服务端归一化**后的落地页。
 *
 * 前端只信 `landingPath`，绝不自己从 URL 参数决定跳转——否则就是一个开放重定向。
 */
export interface SsoLoginResult extends LoginResult {
  landingPath: string
}

/**
 * 统一登录设置（运维中心页面）。
 *
 * `pskConfigured` 只是"有没有配"，**永远拿不到密钥明文**——这是后端「密钥只写不读」的直接体现。
 */
export interface SsoSetting {
  enabled: boolean
  verifyUrl: string
  pskConfigured: boolean
  /** 密文解不开（通常是换了主密钥），界面要提示重新录入 */
  pskDecryptFailed: boolean
  autoProvision: boolean
  defaultLandingPath: string
  /** 当前生效来源：界面已接管 / 环境变量 */
  source: 'UI' | 'ENV'
  updatedBy?: string | null
  updatedAt?: string | null
}

export interface SaveSsoSettingPayload {
  enabled?: boolean
  verifyUrl?: string
  /** 非空 = 保存/轮换；留空 + 不清除 = 保持原密钥 */
  psk?: string
  clearPsk?: boolean
  autoProvision?: boolean
  defaultLandingPath?: string
}
