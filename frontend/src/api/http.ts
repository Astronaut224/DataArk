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
      // 登录接口自身的 401 是「用户名或密码不正确」，不能当成掉登录态处理
      const url: string = error?.config?.url ?? ''
      if (!url.includes('/auth/login')) {
        clearAuth()
        onUnauthorized?.()
      }
    }
    return Promise.reject(error)
  },
)
