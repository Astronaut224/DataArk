import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
  useRoute: () => ({ name: 'ops-sso', query: {} }),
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
  getSsoSetting: vi.fn(),
  saveSsoSetting: vi.fn(),
}))

// ElMessageBox 是命令式弹层，jsdom 里不好点；这里按仓库既有做法替换为桩
vi.mock('@/utils/feedback', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/feedback')>()
  return {
    ...actual,
    notifySuccess: vi.fn(),
    errorMessage: actual.errorMessage,
  }
})

import * as authApi from '@/api/auth'
import { ApiError } from '@/api/errors'
import SsoSettingsView from '@/views/SsoSettingsView.vue'
import { useAuth } from '@/composables/useAuth'

const getMock = vi.mocked(authApi.getSsoSetting)
const saveMock = vi.mocked(authApi.saveSsoSetting)

const ENV_SETTING = {
  enabled: true,
  verifyUrl: 'http://idp:19119/api/sso/verify',
  pskConfigured: true,
  pskDecryptFailed: false,
  autoProvision: true,
  defaultLandingPath: '/overview',
  source: 'ENV' as const,
  updatedBy: null,
  updatedAt: null,
}

const UI_SETTING = { ...ENV_SETTING, source: 'UI' as const, updatedBy: 'admin', updatedAt: '2026-12-10T02:00:00Z' }

function render() {
  return mount(SsoSettingsView, { global: { plugins: [ElementPlus] } })
}

/**
 * 统一登录设置页。
 *
 * 断言集中在"会不会误伤"上：留空保存不能把密钥清掉、密钥不能回显、来源要能看出来。
 */
describe('统一登录设置页（P1）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    sessionStorage.clear()
    const auth = useAuth()
    auth.currentUser.value = { id: 'usr_admin', username: 'admin', role: 'ADMIN', enabled: true }
    getMock.mockResolvedValue(ENV_SETTING)
  })

  it('回显当前配置，并标明来源是环境变量', async () => {
    const wrapper = render()
    await flushPromises()

    expect((wrapper.find('input[data-test="sso-verify-url"]').element as HTMLInputElement).value).toBe(
      'http://idp:19119/api/sso/verify',
    )
    expect(wrapper.find('[data-test="sso-source"]').text()).toBe('环境变量生效')
  })

  it('密钥永不回显：已配置时输入框为空、占位提示「已配置（留空保持）」', async () => {
    const wrapper = render()
    await flushPromises()

    const input = wrapper.find('input[data-test="sso-psk"]')
    expect((input.element as HTMLInputElement).value).toBe('')
    expect(input.attributes('placeholder')).toContain('已配置（留空保持）')
  })

  it('留空保存不提交 psk（否则等于把密钥清掉）', async () => {
    saveMock.mockResolvedValue(UI_SETTING)
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="sso-save"]').trigger('click')
    await flushPromises()

    const payload = saveMock.mock.calls[0]![0]
    expect(payload).not.toHaveProperty('psk')
    expect(payload).not.toHaveProperty('clearPsk')
    expect(payload.enabled).toBe(true)
  })

  it('填了密钥才提交 psk', async () => {
    saveMock.mockResolvedValue(UI_SETTING)
    const wrapper = render()
    await flushPromises()

    await wrapper.find('input[data-test="sso-psk"]').setValue('  new-secret-value  ')
    await wrapper.find('[data-test="sso-save"]').trigger('click')
    await flushPromises()

    // 前后空格要去掉：复制粘贴常带空格，带着空格存进去就会验票失败
    expect(saveMock.mock.calls[0]![0].psk).toBe('new-secret-value')
  })

  it('保存成功后来源变为「界面配置生效」', async () => {
    saveMock.mockResolvedValue(UI_SETTING)
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="sso-save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="sso-source"]').text()).toBe('界面配置生效')
    expect(wrapper.find('[data-test="sso-updated-at"]').exists()).toBe(true)
  })

  it('密钥解不开时给出可操作的告警', async () => {
    getMock.mockResolvedValue({ ...ENV_SETTING, pskDecryptFailed: true, pskConfigured: false })
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sso-decrypt-failed"]').exists()).toBe(true)
  })

  it('保存失败时展示后端文案，不改界面状态', async () => {
    saveMock.mockRejectedValue(new ApiError('验票地址不是合法的 URL', 'http', 400, 'BAD_REQUEST'))
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="sso-save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="sso-error"]').text()).toContain('验票地址不是合法的 URL')
    // 来源不应变成 UI（保存没成功）
    expect(wrapper.find('[data-test="sso-source"]').text()).toBe('环境变量生效')
  })
})
