import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { AuthUser, LoginResult, SaveSsoSettingPayload, SsoLoginResult, SsoSetting } from '@/types/auth'

const BASE = '/v1/auth'

export function login(username: string, password: string): Promise<LoginResult> {
  return unwrap(http.post<ApiEnvelope<LoginResult>>(`${BASE}/login`, { username, password }))
}

/**
 * 统一登录换票（公开接口）。
 *
 * 用 POST + JSON body 而不是查询参数：票据是一次性凭据，放进 URL 会被浏览器历史与代理日志记下来。
 */
export function exchangeSsoTicket(ticket: string): Promise<SsoLoginResult> {
  return unwrap(http.post<ApiEnvelope<SsoLoginResult>>(`${BASE}/sso/exchange`, { ticket }))
}

export function logout(): Promise<void> {
  return unwrap(http.post<ApiEnvelope<void>>(`${BASE}/logout`, {}))
}

export function fetchMe(): Promise<AuthUser> {
  return unwrap(http.get<ApiEnvelope<AuthUser>>(`${BASE}/me`))
}

export function changePassword(oldPassword: string, newPassword: string): Promise<void> {
  return unwrap(http.post<ApiEnvelope<void>>(`${BASE}/password`, { oldPassword, newPassword }))
}

export function listUsers(): Promise<AuthUser[]> {
  return unwrap(http.get<ApiEnvelope<AuthUser[]>>(`${BASE}/users`))
}

/** 用户管理 PATCH：只提交要改的字段（未提交的保持不变）。 */
export function updateUser(
  id: string,
  payload: {
    displayName?: string
    role?: string
    enabled?: boolean
    ssoLoginAllowed?: boolean
  },
): Promise<AuthUser> {
  return unwrap(http.patch<ApiEnvelope<AuthUser>>(`${BASE}/users/${id}`, payload))
}

/** 管理员重置他人密码（成功后该用户全部会话失效）。 */
export function resetUserPassword(id: string, newPassword: string): Promise<void> {
  return unwrap(http.post<ApiEnvelope<void>>(`${BASE}/users/${id}/password`, { newPassword }))
}

/** 读取统一登录设置（仅 ADMIN）。密钥只回"是否已配置"，不回显。 */
export function getSsoSetting(): Promise<SsoSetting> {
  return unwrap(http.get<ApiEnvelope<SsoSetting>>(`${BASE}/sso/setting`))
}

/** 保存统一登录设置（仅 ADMIN）。保存即生效，不需要重启。 */
export function saveSsoSetting(payload: SaveSsoSettingPayload): Promise<SsoSetting> {
  return unwrap(http.put<ApiEnvelope<SsoSetting>>(`${BASE}/sso/setting`, payload))
}

export function createUser(payload: {
  username: string
  displayName?: string
  password: string
  role: string
}): Promise<AuthUser> {
  return unwrap(http.post<ApiEnvelope<AuthUser>>(`${BASE}/users`, payload))
}
