import { computed, ref } from 'vue'
import { fetchMe, exchangeSsoTicket, login as loginApi, logout as logoutApi } from '@/api/auth'
import type { AuthUser } from '@/types/auth'

/**
 * 登录状态（B12）。
 *
 * 为什么 token 放 sessionStorage 而不是 localStorage：
 * - localStorage 在浏览器关闭后仍存在，共用电脑时下一个人打开就是已登录状态；
 * - sessionStorage 跟随标签页，关掉即失效，配合服务端 12 小时 TTL 更符合「管理后台」的场景。
 *
 * 为什么不放内存变量：刷新页面就掉登录态，体验太差。
 *
 * 已知边界：sessionStorage 仍可被同源 XSS 读取，因此**后端必须做真正的鉴权**
 * （已做），token 存储方式只影响「被偷后能活多久」。
 */
const TOKEN_KEY = 'dataark.token'
const USER_KEY = 'dataark.user'

const token = ref<string>(sessionStorage.getItem(TOKEN_KEY) ?? '')
const currentUser = ref<AuthUser | null>(readStoredUser())

function readStoredUser(): AuthUser | null {
  const raw = sessionStorage.getItem(USER_KEY)
  if (!raw) {
    return null
  }
  try {
    return JSON.parse(raw) as AuthUser
  } catch {
    // 存储被污染时按未登录处理，不要让它把整个应用卡住
    sessionStorage.removeItem(USER_KEY)
    return null
  }
}

function persist(nextToken: string, user: AuthUser | null) {
  token.value = nextToken
  currentUser.value = user
  if (nextToken) {
    sessionStorage.setItem(TOKEN_KEY, nextToken)
  } else {
    sessionStorage.removeItem(TOKEN_KEY)
  }
  if (user) {
    sessionStorage.setItem(USER_KEY, JSON.stringify(user))
  } else {
    sessionStorage.removeItem(USER_KEY)
  }
}

export function useAuth() {
  const isAuthenticated = computed(() => Boolean(token.value))
  const canWrite = computed(() => {
    const role = currentUser.value?.role
    return role === 'ADMIN' || role === 'OPERATOR'
  })
  const isAdmin = computed(() => currentUser.value?.role === 'ADMIN')

  async function login(username: string, password: string) {
    const result = await loginApi(username, password)
    persist(result.token, result.user)
    return result
  }

  /**
   * 统一登录换票：拿到 token 后与账号密码登录走**同一条**持久化路径。
   *
   * 返回结果里的 `landingPath` 由服务端归一化，调用方直接用它跳转（不要信任 URL 参数）。
   */
  async function loginWithSsoTicket(ticket: string) {
    const result = await exchangeSsoTicket(ticket)
    persist(result.token, result.user)
    return result
  }

  /** 登出：即使服务端调用失败也要清本地，避免卡在「登不出去」的状态。 */
  async function logout() {
    try {
      await logoutApi()
    } catch {
      // 忽略：token 可能已过期或服务不可达，本地清理才是关键
    } finally {
      persist('', null)
    }
  }

  /** 校验当前 token 是否仍有效（刷新页面时调用）。 */
  async function refresh() {
    if (!token.value) {
      return null
    }
    try {
      const user = await fetchMe()
      persist(token.value, user)
      return user
    } catch {
      persist('', null)
      return null
    }
  }

  return { token, currentUser, isAuthenticated, canWrite, isAdmin, login, loginWithSsoTicket, logout, refresh }
}

/** 供 axios 拦截器读取（不进响应式，避免循环依赖）。 */
export function currentToken(): string {
  return token.value || sessionStorage.getItem(TOKEN_KEY) || ''
}

export function clearAuth() {
  persist('', null)
}
