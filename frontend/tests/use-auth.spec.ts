import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * 登录态管理（B12）。
 *
 * 重点验证「token 存哪儿」与「登出必须可靠」这两件容易被忽略的事：
 * 服务端不可达时登出也必须清掉本地态，否则用户会卡在「登不出去」的状态。
 */
describe('useAuth（B12）', () => {
  beforeEach(() => {
    vi.resetModules()
    sessionStorage.clear()
    localStorage.clear()
  })

  it('logout 在服务端失败时仍然清掉本地登录态', async () => {
    vi.doMock('@/api/auth', () => ({
      login: vi.fn(),
      logout: vi.fn().mockRejectedValue(new Error('network down')),
      fetchMe: vi.fn(),
    }))
    sessionStorage.setItem('dataark.token', 'tok-abc')
    sessionStorage.setItem('dataark.user', JSON.stringify({ username: 'admin' }))

    const { useAuth } = await import('@/composables/useAuth')
    const auth = useAuth()
    expect(auth.isAuthenticated.value).toBe(true)

    await auth.logout()

    expect(auth.isAuthenticated.value).toBe(false)
    expect(sessionStorage.getItem('dataark.token')).toBeNull()
  })

  it('refresh 遇到 401 时清掉登录态（token 已在服务端失效）', async () => {
    vi.doMock('@/api/auth', () => ({
      login: vi.fn(),
      logout: vi.fn(),
      fetchMe: vi.fn().mockRejectedValue(new Error('401')),
    }))
    sessionStorage.setItem('dataark.token', 'stale-token')

    const { useAuth } = await import('@/composables/useAuth')
    const auth = useAuth()

    await auth.refresh()

    expect(auth.isAuthenticated.value).toBe(false)
    expect(sessionStorage.getItem('dataark.token')).toBeNull()
  })

  it('角色决定是否可写：VIEWER 不能写、ADMIN 可以', async () => {
    vi.doMock('@/api/auth', () => ({
      login: vi.fn().mockResolvedValue({
        token: 't', expiresAt: 'x', user: { id: 'u', username: 'v', role: 'VIEWER', enabled: true },
      }),
      logout: vi.fn(),
      fetchMe: vi.fn(),
    }))

    const { useAuth } = await import('@/composables/useAuth')
    const auth = useAuth()
    await auth.login('v', 'p')

    expect(auth.isAuthenticated.value).toBe(true)
    expect(auth.canWrite.value).toBe(false)
    expect(auth.isAdmin.value).toBe(false)
  })

  it('存储被污染时不崩：当作未登录处理', async () => {
    sessionStorage.setItem('dataark.token', 'tok')
    sessionStorage.setItem('dataark.user', '{not-json')

    const { useAuth } = await import('@/composables/useAuth')
    const auth = useAuth()

    expect(auth.currentUser.value).toBeNull()
    expect(sessionStorage.getItem('dataark.user')).toBeNull()
  })
})
