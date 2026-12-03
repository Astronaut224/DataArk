import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as switchoverApi from '@/api/switchover'
import { confirmDanger, notifyError } from '@/utils/feedback'
import SwitchoverPanel from '@/components/SwitchoverPanel.vue'
import type { SwitchoverView } from '@/types/switchover'
import type { SyncTask } from '@/types/task'

/**
 * 配置升级「先起后停」切换的界面入口（B04）。
 *
 * 界面在这里的职责是**不让人误点**，所以用例主要钉这些：
 *   - 创建只落 PENDING（不启动作业），文案要说清"还没开始"；
 *   - 确认要过一次危险确认框，取消则一个请求都不发；
 *   - `DRAINING_OLD` 时**没有**取消按钮（取消会把两个作业都停掉）；
 *   - `ABORTED` / `FAILED` 的状态语义要在界面上说人话。
 */
vi.mock('@/api/switchover', () => ({
  listSwitchovers: vi.fn(),
  createSwitchover: vi.fn(),
  getSwitchover: vi.fn(),
  confirmSwitchover: vi.fn(),
  cancelSwitchover: vi.fn(),
}))

vi.mock('@/utils/feedback', () => ({
  confirmDanger: vi.fn(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

const listMock = vi.mocked(switchoverApi.listSwitchovers)
const createMock = vi.mocked(switchoverApi.createSwitchover)
const confirmMock = vi.mocked(switchoverApi.confirmSwitchover)
const cancelMock = vi.mocked(switchoverApi.cancelSwitchover)
const confirmDangerMock = vi.mocked(confirmDanger)
const notifyErrorMock = vi.mocked(notifyError)

const task = { id: 'task_1', name: '订单同步', currentVersion: 2 } as SyncTask

function view(overrides: Partial<SwitchoverView> = {}): SwitchoverView {
  return {
    id: 'sw_1',
    taskId: 'task_1',
    taskVersion: 2,
    previousRunId: 'run_old',
    status: 'PENDING',
    settleSeconds: 120,
    message: '',
    createdAt: '2026-11-25T00:00:00Z',
    updatedAt: '2026-11-25T00:00:00Z',
    active: true,
    ...overrides,
  }
}

function render() {
  return mount(SwitchoverPanel, {
    props: { task, visible: true },
    global: { plugins: [ElementPlus] },
  })
}

beforeEach(() => {
  listMock.mockResolvedValue([])
  confirmDangerMock.mockResolvedValue(true)
})

describe('SwitchoverPanel', () => {
  it('没有切换时提供新建入口，创建后提示"待确认"（不会启动作业）', async () => {
    createMock.mockResolvedValue(view())
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sw-new"]').exists()).toBe(true)
    await wrapper.find('[data-test="sw-new"]').trigger('click')
    expect(wrapper.find('[data-test="sw-form"]').exists()).toBe(true)

    await wrapper.find('[data-test="sw-settle"] input').setValue('90')
    await wrapper.find('[data-test="sw-submit"]').trigger('click')
    await flushPromises()

    expect(createMock).toHaveBeenCalledWith('task_1', { settleSeconds: 90 })
  })

  it('稳定时长下限由输入框强制：填 0 会被夹到 1 秒，不会发出非法值', async () => {
    createMock.mockResolvedValue(view())
    const wrapper = render()
    await flushPromises()
    await wrapper.find('[data-test="sw-new"]').trigger('click')

    // el-input-number 的 min=1 在交互层就挡住了非法值（后端还有 settleSeconds<=0 → 400 兜底）
    await wrapper.find('[data-test="sw-settle"] input').setValue('0')
    await wrapper.find('[data-test="sw-submit"]').trigger('click')
    await flushPromises()

    expect(createMock).toHaveBeenCalledWith('task_1', { settleSeconds: 1 })
  })

  it('PENDING 只提供"确认启动新版本"，确认后才调 confirm', async () => {
    listMock.mockResolvedValue([view({ status: 'PENDING' })])
    confirmMock.mockResolvedValue(view({ status: 'STARTING_NEW' }))
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sw-confirm"]').exists()).toBe(true)
    await wrapper.find('[data-test="sw-confirm"]').trigger('click')
    await flushPromises()

    // 危险确认框必须过一次，且文案要提到"双跑"
    expect(confirmDangerMock).toHaveBeenCalled()
    const message = confirmDangerMock.mock.calls[0][0] as string
    expect(message).toContain('同时运行')
    expect(confirmMock).toHaveBeenCalledWith('sw_1')
  })

  it('在危险确认框点取消，就不发任何确认请求', async () => {
    listMock.mockResolvedValue([view({ status: 'PENDING' })])
    confirmDangerMock.mockResolvedValue(false)
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="sw-confirm"]').trigger('click')
    await flushPromises()

    expect(confirmMock).not.toHaveBeenCalled()
  })

  it('DRAINING_OLD 时没有取消按钮（取消会让两个作业都停）', async () => {
    listMock.mockResolvedValue([view({ status: 'DRAINING_OLD' })])
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sw-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="sw-no-cancel"]').exists()).toBe(true)
  })

  it('RUNNING_BOTH 显示双跑消耗告警，并且可以取消（尚未开始停旧作业）', async () => {
    listMock.mockResolvedValue([view({ status: 'RUNNING_BOTH' })])
    cancelMock.mockResolvedValue(view({ status: 'RUNNING_BOTH', message: '已请求取消新作业' }))
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sw-tip-both"]').exists()).toBe(true)
    await wrapper.find('[data-test="sw-cancel"]').trigger('click')
    await flushPromises()

    expect(cancelMock).toHaveBeenCalledWith('sw_1')
  })

  it('创建失败时给出可读错误，不把失败当成成功', async () => {
    createMock.mockRejectedValue(new Error('该任务未配置 sequence 列，不能「先起后停」'))
    const wrapper = render()
    await flushPromises()
    await wrapper.find('[data-test="sw-new"]').trigger('click')
    await wrapper.find('[data-test="sw-submit"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).toHaveBeenCalledWith('该任务未配置 sequence 列，不能「先起后停」')
  })

  it('ABORTED 说明旧作业仍在同步，且不提供取消', async () => {
    listMock.mockResolvedValue([
      view({ status: 'ABORTED', active: false, message: '新作业已结束；旧作业继续同步' }),
    ])
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sw-tip-aborted"]').text()).toContain('旧作业仍在同步')
    expect(wrapper.find('[data-test="sw-cancel"]').exists()).toBe(false)
  })

  it('FAILED 用红色告警要求人工（两个作业可能同时在写）', async () => {
    listMock.mockResolvedValue([
      view({ status: 'FAILED', active: false, message: '旧作业未在 180 秒内停止' }),
    ])
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="sw-tip-failed"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="sw-tip-failed"]').text()).toContain('人工')
  })

  it('监听打开事件后重新拉取列表（弹窗复用不会显示旧数据）', async () => {
    const wrapper = render()
    await flushPromises()
    expect(listMock).toHaveBeenCalledTimes(1)

    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true })
    await flushPromises()

    expect(listMock).toHaveBeenCalledTimes(2)
  })

  it('接口异常时不炸掉整个运行弹窗（切换区块降级为空）', async () => {
    listMock.mockRejectedValue(new Error('旧后端没有该端点'))
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="switchover-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="sw-new"]').exists()).toBe(true)
  })
})
