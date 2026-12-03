import { http } from './http'
import { unwrap } from './envelope'
import type { ApiEnvelope } from '@/types/api'
import type { AuthUser, LoginResult } from '@/types/auth'

const BASE = '/v1/auth'

export function login(username: string, password: string): Promise<LoginResult> {
  return unwrap(http.post<ApiEnvelope<LoginResult>>(`${BASE}/login`, { username, password }))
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

export function createUser(payload: {
  username: string
  displayName?: string
  password: string
  role: string
}): Promise<AuthUser> {
  return unwrap(http.post<ApiEnvelope<AuthUser>>(`${BASE}/users`, payload))
}
