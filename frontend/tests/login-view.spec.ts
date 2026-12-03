import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import LoginView from '@/views/LoginView.vue'

const pushMock = vi.fn()
const replaceMock = vi.fn()

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock, replace: replaceMock }),
  useRoute: () => ({ query: {} }),
}))

vi.mock('@/api/auth', () => ({
  login: vi.fn(),
  logout: vi.fn(),
  fetchMe: vi.fn(),
  changePassword: vi.fn(),
  listUsers: vi.fn(),
  createUser: vi.fn(),
}))

import * as authApi from '@/api/auth'
// token 是模块级状态：用例之间必须显式重置，否则上一个用例的登录态会漏到下一个
import { clearAuth } from '@/composables/useAuth'

const loginMock = vi.mocked(authApi.login)

function render() {
  return mount(LoginView, { global: { plugins: [ElementPlus] } })
}

describe('登录页（B12）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    sessionStorage.clear()
    clearAuth()
  })

  it('登录成功后跳转目标页', async () => {
    loginMock.mockResolvedValue({
      token: 'tok-123',
      expiresAt: '2026-11-25T00:00:00Z',
      user: { id: 'usr_1', username: 'admin', role: 'ADMIN', enabled: true },
    })

    const wrapper = render()
    await wrapper.find('[data-test="login-username"]').setValue('admin')
    await wrapper.find('[data-test="login-password"]').setValue('Test-Admin-Pass-1')
    await wrapper.find('[data-test="login-submit"]').trigger('click')
    await flushPromises()

    expect(loginMock).toHaveBeenCalledWith('admin', 'Test-Admin-Pass-1')
    expect(replaceMock).toHaveBeenCalledWith('/')
    // token 落 sessionStorage（关标签页即失效），不放 localStorage
    expect(sessionStorage.getItem('dataark.token')).toBe('tok-123')
    expect(localStorage.getItem('dataark.token')).toBeNull()
  })

  it('登录失败时把后端原因显示在页面上（而不是只弹一个通用错误）', async () => {
    loginMock.mockRejectedValue(new Error('用户名或密码不正确'))

    const wrapper = render()
    await wrapper.find('[data-test="login-username"]').setValue('admin')
    await wrapper.find('[data-test="login-password"]').setValue('wrong')
    await wrapper.find('[data-test="login-submit"]').trigger('click')
    await flushPromises()

    const error = wrapper.find('[data-test="login-error"]')
    expect(error.exists()).toBe(true)
    expect(error.text()).toContain('用户名或密码不正确')
    expect(replaceMock).not.toHaveBeenCalled()
    expect(sessionStorage.getItem('dataark.token')).toBeNull()
  })

  it('页面上说明初始密码从哪来，避免运维到处找', async () => {
    const wrapper = render()
    await flushPromises()

    expect(wrapper.text()).toContain('DATAARK_ADMIN_PASSWORD')
    expect(wrapper.text()).toContain('initial-admin-password.txt')
  })
})
