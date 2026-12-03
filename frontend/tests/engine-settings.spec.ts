import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as engineApi from '@/api/engine'
import * as taskApi from '@/api/task'
import type { EngineSettingsView } from '@/types/engine'
import type { CapacityView } from '@/types/task'
import EngineSettingsViewComponent from '@/views/EngineSettingsView.vue'

/**
 * 引擎设置页（ADR-0041）。
 *
 * 要守住的是「策略」与「集群容量」在界面上不被混为一谈：
 * 调大 slot 上限**不会**多出 slot，界面必须说清楚，否则用户会以为是平台在卡他。
 * 同时验证权限：非 ADMIN 能看不能改。
 */
const role = { value: 'ADMIN' as string }

vi.mock('@/composables/useAuth', () => ({
  useAuth: () => ({
    currentUser: { value: { id: 'usr_1', username: 'admin', displayName: '管理员', role: role.value } },
    isAuthenticated: { value: true },
  }),
}))

vi.mock('@/api/engine', () => ({
  getEngineSettings: vi.fn(),
  updateEngineSettings: vi.fn(),
}))

vi.mock('@/api/task', () => ({
  getCapacity: vi.fn(),
}))

const getSettingsMock = vi.mocked(engineApi.getEngineSettings)
const updateSettingsMock = vi.mocked(engineApi.updateEngineSettings)
const getCapacityMock = vi.mocked(taskApi.getCapacity)

function settingsView(overrides: Partial<EngineSettingsView> = {}): EngineSettingsView {
  return {
    slotBudget: 4,
    minFreeMemoryMb: 1024,
    queueEnabled: true,
    queueIntervalSeconds: 10,
    queueTimeoutSeconds: 600,
    maxParallelismPerTask: 32,
    overridden: ['slot-budget'],
    defaults: {
      slotBudget: null,
      minFreeMemoryMb: 512,
      queueEnabled: true,
      queueIntervalSeconds: 20,
      queueTimeoutSeconds: 3600,
      maxParallelismPerTask: 64,
    },
    ...overrides,
  }
}

function capacityView(overrides: Partial<CapacityView> = {}): CapacityView {
  return {
    configured: true,
    slotsTotal: 5,
    slotsAvailable: 3,
    slotBudget: 4,
    slotsInUse: 2,
    queuedRuns: 0,
    message: 'ok',
    cpuCores: 48,
    physicalMemoryMb: 47560,
    freeMemoryMb: 1844,
    minFreeMemoryMb: 512,
    memoryKnown: true,
    ...overrides,
  }
}

async function render() {
  const wrapper = mount(EngineSettingsViewComponent, { global: { plugins: [ElementPlus] } })
  await flushPromises()
  return wrapper
}

describe('引擎设置页', () => {
  beforeEach(() => {
    role.value = 'ADMIN'
    getSettingsMock.mockReset()
    updateSettingsMock.mockReset()
    getCapacityMock.mockReset()
    getSettingsMock.mockResolvedValue(settingsView())
    getCapacityMock.mockResolvedValue(capacityView())
  })

  it('展示生效值、默认值与「已修改」标记，容量与实际数字分开显示', async () => {
    const wrapper = await render()

    const numbers = wrapper.findAllComponents({ name: 'ElInputNumber' })
    // 6 个可配项：slot 上限、内存下限、排队间隔、排队超时、并行度上限（排队开关是 switch）
    expect(numbers.length).toBe(5)
    expect(numbers[0].props('modelValue')).toBe(4)
    expect(wrapper.get('[data-test="capacity"]').text()).toContain('5')
    expect(wrapper.text()).toContain('已修改')
    expect(wrapper.text()).toContain('只会放开闸门，不会多出 slot')
  })

  it('保存时提交当前表单值，并刷新容量', async () => {
    const wrapper = await render()
    const countsBefore = getCapacityMock.mock.calls.length

    const numbers = wrapper.findAllComponents({ name: 'ElInputNumber' })
    // 模拟用户把平台 slot 上限从 4 改成 8
    numbers[0].vm.$emit('update:modelValue', 8)
    await flushPromises()

    updateSettingsMock.mockResolvedValue(settingsView({ slotBudget: 8 }))
    await wrapper.get('[data-test="engine-save"]').trigger('click')
    await flushPromises()

    expect(updateSettingsMock).toHaveBeenCalledTimes(1)
    const payload = updateSettingsMock.mock.calls[0][0]
    expect(payload.slotBudget).toBe(8)
    expect(payload.maxParallelismPerTask).toBe(32)
    expect(getCapacityMock.mock.calls.length).toBeGreaterThan(countsBefore)
  })

  it('非 ADMIN：能看不能改（没有保存按钮，表单禁用）', async () => {
    role.value = 'OPERATOR'
    const wrapper = await render()

    expect(wrapper.find('[data-test="engine-save"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('只读（仅 ADMIN 可修改）')
    // Element Plus 的 disabled 是通过 provide 下发的 prop，不会落成原生属性，
    // 所以断言组件的 props 而不是 attributes（后者永远 undefined）
    const form = wrapper.findComponent({ name: 'ElForm' })
    expect(form.props('disabled')).toBe(true)
  })

  it('没有空闲 slot 且有人排队时，明确说是容量不足而不是排队坏了', async () => {
    getCapacityMock.mockResolvedValue(capacityView({ slotsAvailable: 0, queuedRuns: 3 }))
    const wrapper = await render()

    expect(wrapper.text()).toContain('这是容量不足，不是排队功能坏了')
  })
})
