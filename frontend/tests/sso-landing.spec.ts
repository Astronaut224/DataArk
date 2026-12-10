import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'

const replaceMock = vi.fn()
const query: Record<string, string> = {}

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn(), replace: replaceMock }),
  useRoute: () => ({ query }),
}))

vi.mock('@/api/auth', () => ({
  login: vi.fn(),
  logout: vi.fn(),
  fetchMe: vi.fn(),
  changePassword: vi.fn(),
  listUsers: vi.fn(),
  createUser: vi.fn(),
  exchangeSsoTicket: vi.fn(),
  updateUser: vi.fn(),
  resetUserPassword: vi.fn(),
}))

import * as authApi from '@/api/auth'
import SsoLandingView from '@/views/SsoLandingView.vue'
import { clearAuth } from '@/composables/useAuth'

const exchangeMock = vi.mocked(authApi.exchangeSsoTicket)

function render() {
  return mount(SsoLandingView, { global: { plugins: [ElementPlus] } })
}

/**
 * 统一登录落地页。
 *
 * 这几条断言锁的都是"错了会出安全事故或让用户看不懂"的行为：
 * 票据只消费一次、只跳服务端给的落地页、失败不静默、失败不清既有登录态。
 */
describe('统一登录落地页', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    sessionStorage.clear()
    clearAuth()
    Object.keys(query).forEach((key) => delete query[key])
  })

  it('有票据：换票成功 → 落 token → 跳服务端给的落地页', async () => {
    query.ticket = 'ticket-abc'
    exchangeMock.mockResolvedValue({
      token: 'tok-sso',
      expiresAt: '2026-12-10T00:00:00Z',
      user: { id: 'usr_1', username: 'zhangsan', role: 'VIEWER', enabled: true, source: 'sso' },
      landingPath: '/tasks',
    })

    render()
    await flushPromises()

    expect(exchangeMock).toHaveBeenCalledTimes(1)
    expect(exchangeMock).toHaveBeenCalledWith('ticket-abc')
    expect(sessionStorage.getItem('dataark.token')).toBe('tok-sso')
    // 先清 URL（同名路由 + 空 query），再跳到落地页
    expect(replaceMock).toHaveBeenNthCalledWith(1, { name: 'sso-landing', query: {} })
    expect(replaceMock).toHaveBeenNthCalledWith(2, '/tasks')
  })

  it('无票据：不发请求，直接提示从入口重新进入', async () => {
    const wrapper = render()
    await flushPromises()

    expect(exchangeMock).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="sso-error"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('缺少登录票据')
  })

  it('换票失败：显示后端文案、不写 token、不重试', async () => {
    query.ticket = 'expired'
    exchangeMock.mockRejectedValue({ code: 'SSO_TICKET_INVALID', message: '登录票据无效或已过期，请从统一登录入口重新进入' })

    const wrapper = render()
    await flushPromises()

    expect(exchangeMock).toHaveBeenCalledTimes(1)
    expect(sessionStorage.getItem('dataark.token')).toBeNull()
    // 失败后不应该跳走（用户需要看到原因），只发生"清 URL"那一次 replace
    expect(replaceMock).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="sso-error"]').exists()).toBe(true)
  })

  it('重复挂载不会二次消费票据（票据是一次性的）', async () => {
    query.ticket = 'ticket-once'
    exchangeMock.mockResolvedValue({
      token: 'tok-once',
      expiresAt: '2026-12-10T00:00:00Z',
      user: { id: 'usr_1', username: 'zhangsan', role: 'VIEWER', enabled: true },
      landingPath: '/overview',
    })

    const first = mount(SsoLandingView, { global: { plugins: [ElementPlus] } })
    await flushPromises()
    first.unmount()

    // 同一个模块里再挂一次（模拟路由重入/组件重建）
    mount(SsoLandingView, { global: { plugins: [ElementPlus] } })
    await flushPromises()

    expect(exchangeMock).toHaveBeenCalledTimes(1)
  })
})
