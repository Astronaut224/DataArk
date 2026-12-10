import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'

const replaceMock = vi.fn()

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn(), replace: replaceMock }),
  useRoute: () => ({ name: 'ops-users', query: {} }),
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
import { ApiError } from '@/api/errors'
import UserManagementView from '@/views/UserManagementView.vue'
import { useAuth } from '@/composables/useAuth'

const listMock = vi.mocked(authApi.listUsers)
const updateMock = vi.mocked(authApi.updateUser)

const ADMIN = {
  id: 'usr_admin',
  username: 'admin',
  displayName: '管理员',
  role: 'ADMIN' as const,
  enabled: true,
  ssoLoginAllowed: false,
  source: 'password' as const,
}

const SSO_USER = {
  id: 'usr_sso',
  username: 'zhangsan',
  displayName: 'zhangsan',
  role: 'VIEWER' as const,
  enabled: true,
  ssoLoginAllowed: true,
  source: 'sso' as const,
}

function render() {
  return mount(UserManagementView, { global: { plugins: [ElementPlus] } })
}

/**
 * 用户管理页（P0b）。
 *
 * 关注点是"界面上能不能做对这几件事"，而不是表格长什么样：
 * 来源可辨认、放行可勾选、护栏文案透传、失败不假成功。
 */
describe('用户管理页（P0b）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    sessionStorage.clear()
    // 让页面认为自己是管理员（否则「新建用户」按钮是禁用的）
    sessionStorage.setItem('dataark.token', 'tok-admin')
    sessionStorage.setItem(
      'dataark.user',
      JSON.stringify({ id: 'usr_admin', username: 'admin', role: 'ADMIN', enabled: true }),
    )
    // useAuth 的 token 是模块级 ref，需要重新读一次 storage
    const auth = useAuth()
    auth.currentUser.value = { id: 'usr_admin', username: 'admin', role: 'ADMIN', enabled: true }
    listMock.mockResolvedValue([ADMIN, SSO_USER])
  })

  it('列表区分账号来源：手工建的显示「密码」，自动建的显示「统一登录」', async () => {
    const wrapper = render()
    await flushPromises()

    const sources = wrapper.findAll('[data-test="user-source"]').map((node) => node.text())
    expect(sources).toEqual(['密码', '统一登录'])
  })

  it('勾选放行只提交一个字段（不做整行覆盖）', async () => {
    updateMock.mockResolvedValue({ ...ADMIN, ssoLoginAllowed: true })

    const wrapper = render()
    await flushPromises()

    const switches = wrapper.findAll('[data-test="user-sso-allowed"]')
    expect(switches.length).toBe(2)
    // 第一个是 admin（未放行），点一下应该变成"放行 admin"
    await switches[0]!.trigger('click')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledWith('usr_admin', { ssoLoginAllowed: true })
  })

  it('后端 409（最后一个管理员）时原样展示文案，不自己造句', async () => {
    // 用 ApiError 而不是普通对象：真实链路上 unwrap/toApiError 会把 axios 错误转成 ApiError，
    // 而 errorMessage() 只认 Error 实例——mock 成裸对象就测不到真实行为
    updateMock.mockRejectedValue(
      new ApiError('不能停用或降级最后一个可用的管理员，请先指定另一位管理员', 'http', 409, 'LAST_ADMIN_PROTECTED'),
    )

    const wrapper = render()
    await flushPromises()

    // 走角色下拉改角色这条路径：把 admin 降级 → 触发 409
    // 用组件名查找（ElSelect 不是原生 select，无法用 setValue 触发 change）。
    // 注意 el-dialog 默认不懒渲染，所以弹窗里那个 select 也在 DOM 里；
    // 取第一个 = 表格第一行（admin）的角色下拉。
    const selects = wrapper.findAllComponents({ name: 'ElSelect' })
    expect(selects.length).toBeGreaterThan(0)
    await (selects[0]!.vm as unknown as { $emit: (event: string, value: string) => void }).$emit('change', 'VIEWER')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledWith('usr_admin', { role: 'VIEWER' })
    expect(wrapper.find('[data-test="users-error"]').text()).toContain('最后一个可用的管理员')
  })

  it('失败后回读整表：界面不留在"看起来改了"的状态', async () => {
    updateMock.mockRejectedValue(new ApiError('不行', 'http', 409, 'LAST_ADMIN_PROTECTED'))

    const wrapper = render()
    await flushPromises()
    expect(listMock).toHaveBeenCalledTimes(1)

    const selects = wrapper.findAllComponents({ name: 'ElSelect' })
    expect(selects.length).toBeGreaterThan(0)
    await (selects[0]!.vm as unknown as { $emit: (event: string, value: string) => void }).$emit('change', 'VIEWER')
    await flushPromises()

    expect(listMock).toHaveBeenCalledTimes(2)
  })

  it('新建用户：提交用户名/显示名/初始密码/角色', async () => {
    const createMock = vi.mocked(authApi.createUser)
    createMock.mockResolvedValue({ ...SSO_USER, id: 'usr_new', username: 'newbie', source: 'password' })

    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="create-user"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="create-username"]').setValue('newbie')
    await wrapper.find('[data-test="create-password"]').setValue('Newbie-Pass-9')
    await wrapper.find('[data-test="create-submit"]').trigger('click')
    await flushPromises()

    expect(createMock).toHaveBeenCalledWith({
      username: 'newbie',
      displayName: undefined,
      password: 'Newbie-Pass-9',
      role: 'VIEWER',
    })
  })
})
