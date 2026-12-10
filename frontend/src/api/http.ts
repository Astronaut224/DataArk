import axios from 'axios'
import { API_BASE_URL } from './config'
import { clearAuth, currentToken } from '@/composables/useAuth'

/**
 * 全局 axios 实例。
 *
 * 约定：
 * - 基础路径由 VITE_API_BASE_URL 决定（默认 /api），开发期由 Vite 代理转发；
 * - 超时 8 秒，避免首屏被不可达后端长时间阻塞；
 * - 不在前端保存任何数据库凭据（T001 起即为红线）。
 * - B12：自动带上 Authorization: Bearer <token>；收到 401 统一清理登录态并跳登录页。
 */
export const http = axios.create({
  baseURL: API_BASE_URL,
  timeout: 8000,
  headers: {
    Accept: 'application/json',
  },
})

/** 401 时的跳转回调：由 router 注册，避免 http 模块直接依赖 router（循环依赖）。 */
let onUnauthorized: (() => void) | null = null

/**
 * 这些接口的 401 属于「本次请求的凭据不对」，不代表当前登录态失效。
 *
 * 集中成一张表而不是散在判断里：将来再加公开/凭据类接口，只改这一处。
 */
const PUBLIC_AUTH_CALLS = ['/auth/login', '/auth/sso/exchange'] as const

export function registerUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler
}

http.interceptors.request.use((config) => {
  const token = currentToken()
  if (token) {
    config.headers = config.headers ?? {}
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (response) => response,
  (error) => {
    const status = error?.response?.status
    if (status === 401) {
      // 这些接口的 401 是「凭据不对」，不是「掉登录态」，不能触发全局登出：
      // - /auth/login：用户名或密码不正确
      // - /auth/sso/exchange：票据无效/已过期。若当成掉登录态处理，会出现两个真实故障：
      //   ① 落地页的错误提示被强制跳转盖掉，用户看不到"票据已过期"的原因；
      //   ② 本来已登录的人点一个过期链接，反而把自己**有效**的会话清掉了。
      const url: string = error?.config?.url ?? ''
      if (!PUBLIC_AUTH_CALLS.some((path) => url.includes(path))) {
        clearAuth()
        onUnauthorized?.()
      }
    }
    return Promise.reject(error)
  },
)
