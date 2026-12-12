import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as engineApi from '@/api/engine'
import * as taskApi from '@/api/task'
import type {
  DedicatedClusterCapacity,
  DedicatedClusterRow,
  EngineSettingsView,
} from '@/types/engine'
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
  getDedicatedClusters: vi.fn(),
  destroyDedicatedCluster: vi.fn(),
}))

vi.mock('@/api/task', () => ({
  getCapacity: vi.fn(),
}))

const getSettingsMock = vi.mocked(engineApi.getEngineSettings)
const updateSettingsMock = vi.mocked(engineApi.updateEngineSettings)
const getCapacityMock = vi.mocked(taskApi.getCapacity)
const getDedicatedMock = vi.mocked(engineApi.getDedicatedClusters)
const destroyDedicatedMock = vi.mocked(engineApi.destroyDedicatedCluster)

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

function dedicatedRow(overrides: Partial<DedicatedClusterRow> = {}): DedicatedClusterRow {
  return {
    id: 'cl_abc123',
    taskId: 'task_1',
    taskVersion: 2,
    runId: 'run_1',
    status: 'RUNNING',
    restUrl: 'http://127.0.0.1:18500',
    jmPid: 111,
    tmPid: 222,
    memoryMb: 1664,
    slots: 1,
    lastError: null,
    createdAt: '2026-12-12T00:00:00Z',
    ...overrides,
  }
}

function dedicatedCapacity(
  overrides: Partial<DedicatedClusterCapacity> = {},
): DedicatedClusterCapacity {
  return {
    enabled: true,
    clusters: 1,
    maxClusters: 2,
    usedMemoryMb: 1664,
    budgetMemoryMb: 8192,
    clusterMemoryMb: 1664,
    jmMemoryMb: 640,
    tmMemoryMb: 1024,
    jmMetaspaceMb: 256,
    tmMetaspaceMb: 256,
    instances: [dedicatedRow()],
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
    getDedicatedMock.mockReset()
    destroyDedicatedMock.mockReset()
    getDedicatedMock.mockResolvedValue(dedicatedCapacity())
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

  it('专属集群：展示容量、实例与进程/端口（ADMIN 可强制销毁）', async () => {
    const wrapper = await render()

    expect(wrapper.get('[data-test="dedicated-summary"]').text()).toContain('1664')
    const table = wrapper.get('[data-test="dedicated-table"]')
    expect(table.text()).toContain('cl_abc123')
    expect(table.text()).toContain('127.0.0.1:18500')
    expect(table.text()).toContain('运行中')
    expect(wrapper.find('[data-test="dedicated-destroy"]').exists()).toBe(true)
  })

  it('专属集群未开启：明确标注未开启，不显示表格（未接入 ≠ 0）', async () => {
    getDedicatedMock.mockResolvedValue(
      dedicatedCapacity({ enabled: false, clusters: 0, usedMemoryMb: 0, instances: [] }),
    )
    const wrapper = await render()

    expect(wrapper.text()).toContain('未开启')
    expect(wrapper.find('[data-test="dedicated-table"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('任务只能走共享集群')
  })

  it('非 ADMIN 看不到强制销毁入口（破坏性操作只给 ADMIN）', async () => {
    role.value = 'OPERATOR'
    const wrapper = await render()
    expect(wrapper.find('[data-test="dedicated-destroy"]').exists()).toBe(false)
  })

  it('没有空闲 slot 且有人排队时，明确说是容量不足而不是排队坏了', async () => {
    getCapacityMock.mockResolvedValue(capacityView({ slotsAvailable: 0, queuedRuns: 3 }))
    const wrapper = await render()

    expect(wrapper.text()).toContain('这是容量不足，不是排队功能坏了')
  })
})
