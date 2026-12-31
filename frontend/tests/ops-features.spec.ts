import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * 运维中心 → 功能开关页（ADR-0066）。
 *
 * 要守住的是开关的边界，而不是"能点"：
 * 1. 每项同时显示当前状态 / 配置默认 / 是否覆盖（调完以后能说清值从哪来）；
 * 2. 关闭前必须二次确认（取消则一个请求都不发）；
 * 3. 修改以服务端返回为准：失败要如实报错并重新拉取；
 * 4. 非 ADMIN 只读（开关禁用、没有恢复默认入口）。
 */
vi.mock('vue-router', () => ({
  useRoute: () => ({ name: 'ops-features', query: {} }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}))

vi.mock('@/composables/useAuth', () => ({
  useAuth: () => ({
    currentUser: { value: { id: 'usr_admin', username: 'admin', role: role.value } },
    isAuthenticated: { value: true },
  }),
}))

vi.mock('@/api/features', () => ({
  getFeatureSwitches: vi.fn(),
  updateFeatureSwitch: vi.fn(),
}))

vi.mock('@/utils/feedback', () => ({
  confirmDanger: vi.fn(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  notifyWarning: vi.fn(),
  notifyInfo: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

import * as featureApi from '@/api/features'
import type { FeatureSwitchView } from '@/types/feature'
import { confirmDanger, notifySuccess } from '@/utils/feedback'
import OpsFeaturesView from '@/views/OpsFeaturesView.vue'

const role = { value: 'ADMIN' as string }
const getMock = vi.mocked(featureApi.getFeatureSwitches)
const updateMock = vi.mocked(featureApi.updateFeatureSwitch)
const confirmMock = vi.mocked(confirmDanger)
const successMock = vi.mocked(notifySuccess)

function feature(overrides: Partial<FeatureSwitchView> = {}): FeatureSwitchView {
  return {
    key: 'flink-sql',
    name: 'Flink SQL 流式任务',
    description: '开启后，同步任务页显示「Flink SQL 流式」页签。',
    effectHint: '关闭时入口隐藏，/api/v1/flink-sql/** 返回 403；已运行的作业不会被自动终止。',
    enabled: false,
    defaultEnabled: false,
    overridden: false,
    updatedBy: null,
    updatedAt: null,
    ...overrides,
  }
}

function render() {
  return mount(OpsFeaturesView, {
    global: {
      plugins: [ElementPlus],
      stubs: { RouterLink: { template: '<a><slot /></a>' } },
    },
  })
}

describe('运维中心 → 功能开关（ADR-0066）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    role.value = 'ADMIN'
    getMock.mockResolvedValue([feature()])
  })

  it('展示当前状态、配置默认与跟随配置说明', async () => {
    const wrapper = render()
    await flushPromises()

    expect(getMock).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('Flink SQL 流式任务')
    expect(wrapper.text()).toContain('已关闭')
    expect(wrapper.text()).toContain('配置默认：关闭')
    expect(wrapper.text()).toContain('当前跟随配置文件')
    expect(wrapper.find('[data-test="feature-flink-sql-override"]').exists()).toBe(false)
  })

  it('服务端返回 ETL 项时渲染第二个开关（通用页面不写死 Flink SQL）', async () => {
    getMock.mockResolvedValue([
      feature(),
      feature({
        key: 'etl',
        name: 'ETL 数据转换（CDC 任务）',
        description: '开启后，CDC 任务的编辑表单开放 ETL 配置与校验。',
        effectHint: '关闭不会自动终止已运行作业，也不会删除已保存的任务、版本或运行记录。',
      }),
    ])
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="feature-etl"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('ETL 数据转换（CDC 任务）')
    expect(wrapper.find('[data-test="feature-etl-switch"]').exists()).toBe(true)
  })

  it('管理员打开开关：调用 PUT，成功后以服务端返回更新页面', async () => {
    updateMock.mockResolvedValue(
      feature({ enabled: true, overridden: true, updatedBy: 'admin', updatedAt: '2026-12-30T02:00:00Z' }),
    )
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="feature-flink-sql-switch"]').trigger('click')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledWith('flink-sql', true)
    expect(wrapper.text()).toContain('已开启')
    expect(wrapper.text()).toContain('已覆盖默认值')
    expect(wrapper.text()).toContain('最近修改：admin')
    expect(successMock).toHaveBeenCalled()
    // 打开不需要危险确认
    expect(confirmMock).not.toHaveBeenCalled()
  })

  it('关闭前二次确认：取消则不发请求；确认后调用 PUT 并刷新', async () => {
    getMock.mockResolvedValue([feature({ enabled: true, overridden: true, updatedBy: 'admin', updatedAt: '2026-12-30T02:00:00Z' })])
    confirmMock.mockResolvedValue(false)
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="feature-flink-sql-switch"]').trigger('click')
    await flushPromises()
    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(updateMock).not.toHaveBeenCalled()

    confirmMock.mockResolvedValue(true)
    updateMock.mockResolvedValue(feature({ enabled: false, overridden: false }))
    await wrapper.get('[data-test="feature-flink-sql-switch"]').trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenCalledWith('flink-sql', false)
    expect(wrapper.text()).toContain('已关闭')
  })

  it('恢复默认：按配置默认值调用 PUT', async () => {
    getMock.mockResolvedValue([feature({ enabled: true, overridden: true, updatedBy: 'admin', updatedAt: '2026-12-30T02:00:00Z' })])
    confirmMock.mockResolvedValue(true)
    updateMock.mockResolvedValue(feature({ enabled: false, overridden: false }))
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="feature-flink-sql-reset"]').trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenCalledWith('flink-sql', false)
  })

  it('修改失败：展示错误并重新拉取（不假装成功）', async () => {
    updateMock.mockRejectedValue(new Error('只有 ADMIN 可以修改功能开关'))
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="feature-flink-sql-switch"]').trigger('click')
    await flushPromises()

    expect(getMock).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-test="features-error"]').text()).toContain('只有 ADMIN')
    expect(successMock).not.toHaveBeenCalled()
  })

  it('非 ADMIN 只读：开关禁用、没有恢复默认入口', async () => {
    role.value = 'OPERATOR'
    getMock.mockResolvedValue([feature({ enabled: true, overridden: true, updatedBy: 'admin', updatedAt: '2026-12-30T02:00:00Z' })])
    const wrapper = render()
    await flushPromises()

    expect(wrapper.text()).toContain('只读（仅 ADMIN 可修改）')
    const input = wrapper.get('[data-test="feature-flink-sql-switch"]').element.querySelector('input')
    expect(input?.disabled).toBe(true)
    expect(wrapper.find('[data-test="feature-flink-sql-reset"]').exists()).toBe(false)
  })
})
