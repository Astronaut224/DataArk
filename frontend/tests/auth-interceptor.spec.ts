import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AxiosHeaders, type InternalAxiosRequestConfig } from 'axios'

/**
 * axios 拦截器（B12）：请求自动带 token；401 清登录态并触发跳转。
 *
 * 刻意**通过自定义 adapter 走真实请求链路**，而不是顺手拿 `interceptors.*.handlers`：
 * 后者是 axios 内部结构（类型上也不公开），一旦 axios 小版本调整就会假红/假绿。
 * 用 adapter 注入响应，测的是「拦截器在真实调用中被触发」这件事本身。
 */
function respondWith(status: number) {
  return vi.fn(async (config: InternalAxiosRequestConfig) => {
    const response = {
      data: { code: status === 401 ? 'UNAUTHORIZED' : 'ERR', message: 'x', traceId: 't' },
      status,
      statusText: String(status),
      headers: new AxiosHeaders(),
      config,
    }
    if (status >= 400) {
      const error = Object.assign(new Error(`HTTP ${status}`), {
        isAxiosError: true,
        response,
        config,
      })
      throw error
    }
    return response
  })
}

describe('鉴权拦截器（B12）', () => {
  beforeEach(() => {
    vi.resetModules()
    sessionStorage.clear()
    localStorage.clear()
  })

  it('请求自动附加 Authorization: Bearer（有 token 时）', async () => {
    sessionStorage.setItem('dataark.token', 'tok-abc')
    const { http } = await import('@/api/http')
    const adapter = respondWith(200)
    http.defaults.adapter = adapter

    await http.get('/v1/datasources')

    const config = adapter.mock.calls[0][0]
    expect(config.headers.Authorization).toBe('Bearer tok-abc')
  })

  it('没有 token 时不附加 Authorization（避免发送 Bearer undefined）', async () => {
    const { http } = await import('@/api/http')
    const adapter = respondWith(200)
    http.defaults.adapter = adapter

    await http.get('/v1/datasources')

    const config = adapter.mock.calls[0][0]
    expect(config.headers.Authorization).toBeUndefined()
  })

  it('业务接口返回 401：清掉登录态并触发跳登录页', async () => {
    sessionStorage.setItem('dataark.token', 'tok-abc')
    sessionStorage.setItem('dataark.user', JSON.stringify({ username: 'admin' }))
    const { http, registerUnauthorizedHandler } = await import('@/api/http')
    const handle = vi.fn()
    registerUnauthorizedHandler(handle)
    http.defaults.adapter = respondWith(401)

    await expect(http.get('/v1/datasources')).rejects.toBeTruthy()

    expect(handle).toHaveBeenCalledTimes(1)
    expect(sessionStorage.getItem('dataark.token')).toBeNull()
    expect(sessionStorage.getItem('dataark.user')).toBeNull()
  })

  it('登录接口自身的 401 不清登录态（那只是密码错，不能当成掉线）', async () => {
    sessionStorage.setItem('dataark.token', 'tok-abc')
    const { http, registerUnauthorizedHandler } = await import('@/api/http')
    const handle = vi.fn()
    registerUnauthorizedHandler(handle)
    http.defaults.adapter = respondWith(401)

    await expect(http.post('/v1/auth/login', { username: 'a', password: 'b' })).rejects.toBeTruthy()

    expect(handle).not.toHaveBeenCalled()
    expect(sessionStorage.getItem('dataark.token')).toBe('tok-abc')
  })

  it('换票接口的 401 同样不清登录态（票据过期 ≠ 当前会话失效）', async () => {
    // 真实故障场景：用户本来已登录，点了身份源里一个过期的入口 →
    // 若把这次 401 当成掉线处理，用户会被登出，而且落地页的错误提示被跳转盖掉。
    sessionStorage.setItem('dataark.token', 'tok-valid')
    const { http, registerUnauthorizedHandler } = await import('@/api/http')
    const handle = vi.fn()
    registerUnauthorizedHandler(handle)
    http.defaults.adapter = respondWith(401)

    await expect(http.post('/v1/auth/sso/exchange', { ticket: 'expired' })).rejects.toBeTruthy()

    expect(handle).not.toHaveBeenCalled()
    expect(sessionStorage.getItem('dataark.token')).toBe('tok-valid')
  })

  it('非 401 错误不触发跳转（避免网络抖动就把人踢出去）', async () => {
    const { http, registerUnauthorizedHandler } = await import('@/api/http')
    const handle = vi.fn()
    registerUnauthorizedHandler(handle)
    http.defaults.adapter = respondWith(500)

    await expect(http.get('/v1/datasources')).rejects.toBeTruthy()
    expect(handle).not.toHaveBeenCalled()
  })
})
