import { DOMWrapper, flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as repairApi from '@/api/repair'
import { ApiError } from '@/api/errors'
import { confirmDanger, notifyError, notifyInfo } from '@/utils/feedback'
import ExtraKeyRepairDialog from '@/components/ExtraKeyRepairDialog.vue'
import type { RepairView } from '@/types/repair'

/**
 * 多余键修复的界面入口（B29）——**删除生产数据**。
 *
 * 用例钉的是"不该发生的删除"，而不是"删除按钮能用"：
 *   - 不勾选风险确认 / 不填原因 → 计划按钮禁用，一个请求都不发；
 *   - 计划阶段只调 planRepair（不删），且请求必须带 acknowledgeDestructive；
 *   - 执行阶段必须先过危险确认框；点取消则不调 confirmRepair；
 *   - 结果显示实际删除行数与"跳过"（执行前复核发现已不需要删的键）。
 */
vi.mock('@/api/repair', () => ({
  listRepairs: vi.fn(),
  planRepair: vi.fn(),
  getRepair: vi.fn(),
  confirmRepair: vi.fn(),
  cancelRepair: vi.fn(),
}))

vi.mock('@/utils/feedback', () => ({
  confirmDanger: vi.fn(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  notifyInfo: vi.fn(),
  notifyWarning: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

const planMock = vi.mocked(repairApi.planRepair)
const listMock = vi.mocked(repairApi.listRepairs)
const confirmMock = vi.mocked(repairApi.confirmRepair)
const cancelMock = vi.mocked(repairApi.cancelRepair)
const getMock = vi.mocked(repairApi.getRepair)
const confirmDangerMock = vi.mocked(confirmDanger)
const notifyErrorMock = vi.mocked(notifyError)
const notifyInfoMock = vi.mocked(notifyInfo)

function repair(overrides: Partial<RepairView> = {}): RepairView {
  return {
    id: 'rep_1',
    taskId: 'task_1',
    reconcileJobId: 'rec_1',
    repairType: 'EXTRA_KEYS',
    sinkTable: 'ods.orders',
    keyColumns: 'id',
    status: 'PENDING',
    plannedKeys: 2,
    deletedRows: 0,
    skippedKeys: 0,
    reason: '清理历史残留',
    message: '待确认',
    snapshotSample: [
      { key: '2', values: ['2', 'name-2'] },
      { key: '3', values: ['3', 'name-3'] },
    ],
    canConfirm: true,
    createdAt: '2026-11-25T00:00:00Z',
    updatedAt: '2026-11-25T00:00:00Z',
    ...overrides,
  }
}

function render(props: Record<string, unknown> = {}) {
  return mount(ExtraKeyRepairDialog, {
    props: {
      modelValue: true,
      taskId: 'task_1',
      reconcileJobId: 'rec_1',
      extraKeys: 3,
      ...props,
    },
    global: { plugins: [ElementPlus] },
  })
}

/**
 * 弹窗是 `append-to-body`（嵌在核对弹窗里需要，否则会被裁切），内容会被 teleport 到 body，
 * `wrapper.find` 看不见。所以这里统一从 document.body 取元素——测的正是真实配置。
 */
function q(selector: string): DOMWrapper<Element> {
  const element = document.body.querySelector(selector)
  if (!element) {
    throw new Error(`找不到元素：${selector}`)
  }
  return new DOMWrapper(element)
}

function has(selector: string): boolean {
  return document.body.querySelector(selector) !== null
}

/**
 * Element Plus 会把 `data-test` 透传到内部控件上（textarea / input 自己带了这个属性），
 * 所以这里按标签兜底取真正的输入元素，不依赖那一层 DOM 结构。
 */
function input(selector: string, tag: 'TEXTAREA' | 'INPUT'): DOMWrapper<Element> {
  const element = document.body.querySelector(selector)
  if (!element) {
    throw new Error(`找不到元素：${selector}`)
  }
  if (element.tagName === tag) {
    return new DOMWrapper(element)
  }
  const inner = element.querySelector(tag.toLowerCase())
  if (!inner) {
    throw new Error(`元素内部没有 ${tag}：${selector}`)
  }
  return new DOMWrapper(inner)
}

async function fillAckAndReason(reason = '清理历史残留') {
  await input('[data-test="repair-ack"]', 'INPUT').setValue(true)
  await input('[data-test="repair-reason"]', 'TEXTAREA').setValue(reason)
  await flushPromises()
}

beforeEach(() => {
  vi.clearAllMocks()
  confirmDangerMock.mockResolvedValue(true)
  // 默认：后端没有已存在的修复记录（个别用例按需覆盖）
  listMock.mockReset()
  listMock.mockResolvedValue([])
})

describe('ExtraKeyRepairDialog', () => {
  it('未勾选风险确认时不能生成计划（按钮禁用，不发请求）', async () => {
    render()
    await flushPromises()

    expect(q('[data-test="repair-plan"]').attributes('disabled')).toBeDefined()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    expect(planMock).not.toHaveBeenCalled()
  })

  it('勾选了但没填原因，仍然不能生成计划（审计需要"为什么删"）', async () => {
    render()
    await flushPromises()

    await input('[data-test="repair-ack"]', 'INPUT').setValue(true)
    await flushPromises()

    expect(q('[data-test="repair-plan"]').attributes('disabled')).toBeDefined()
    expect(planMock).not.toHaveBeenCalled()
  })

  it('只生成计划：请求必须显式带 acknowledgeDestructive，且不调用删除', async () => {
    planMock.mockResolvedValue(repair())
    render()
    await flushPromises()
    await fillAckAndReason('  清理历史残留  ')

    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    expect(planMock).toHaveBeenCalledWith('task_1', {
      reconcileJobId: 'rec_1',
      reason: '清理历史残留',
      acknowledgeDestructive: true,
    })
    expect(confirmMock).not.toHaveBeenCalled()
    // 计划阶段必须明确写出"尚未删除"
    expect(q('[data-test="repair-pending-tip"]').text()).toContain('尚未删除')
  })

  it('计划结果展示要删的键数与快照样本（让人看清删什么）', async () => {
    planMock.mockResolvedValue(repair())
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    expect(q('[data-test="repair-planned"]').text()).toBe('2')
    expect(q('[data-test="repair-snapshot"]').text()).toContain('name-2')
    expect(has('[data-test="repair-confirm"]')).toBe(true)
  })

  it('执行前必须过危险确认框；点取消就不发删除请求', async () => {
    planMock.mockResolvedValue(repair())
    confirmDangerMock.mockResolvedValue(false)
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    await q('[data-test="repair-confirm"]').trigger('click')
    await flushPromises()

    expect(confirmDangerMock).toHaveBeenCalled()
    const message = confirmDangerMock.mock.calls[0][0] as string
    expect(message).toContain('不可自动回滚')
    expect(confirmMock).not.toHaveBeenCalled()
  })

  it('确认后显示实际删除行数与"跳过"数量', async () => {
    planMock.mockResolvedValue(repair())
    confirmMock.mockResolvedValue(repair({
      status: 'SUCCEEDED',
      deletedRows: 1,
      skippedKeys: 1,
      canConfirm: false,
      message: '已删除 1 行（跳过 1 个执行前已不再多余的键）',
    }))
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()
    await q('[data-test="repair-confirm"]').trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalledWith('rep_1')
    expect(q('[data-test="repair-deleted"]').text()).toBe('1')
    expect(q('[data-test="repair-skipped"]').text()).toBe('1')
    expect(q('[data-test="repair-message"]').text()).toContain('跳过 1 个')
  })

  it('取消计划调用 cancelRepair（未删除任何数据）', async () => {
    planMock.mockResolvedValue(repair())
    cancelMock.mockResolvedValue(repair({ status: 'CANCELED', canConfirm: false }))
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    await q('[data-test="repair-cancel"]').trigger('click')
    await flushPromises()

    expect(cancelMock).toHaveBeenCalledWith('rep_1')
    expect(has('[data-test="repair-status"]')).toBe(true)
  })

  it('执行失败要红字如实展示（不谎报成功）', async () => {
    planMock.mockResolvedValue(repair())
    confirmMock.mockResolvedValue(repair({
      status: 'FAILED',
      deletedRows: 0,
      canConfirm: false,
      message: '删除失败：DELETE is not allowed on this table；已删除的行不会自动回滚',
    }))
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()
    await q('[data-test="repair-confirm"]').trigger('click')
    await flushPromises()

    expect(q('[data-test="repair-failed-tip"]').text()).toContain('不会自动回滚')
    expect(notifyErrorMock).toHaveBeenCalled()
  })

  it('生成计划失败时给出可读错误，且不进入确认阶段', async () => {
    planMock.mockRejectedValue(new Error('该核对达到扫描上限（未完整核对）'))
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).toHaveBeenCalledWith('该核对达到扫描上限（未完整核对）')
    expect(has('[data-test="repair-confirm"]')).toBe(false)
  })

  it('重新打开时清空上一次的计划与理由（避免沿用别人的确认）', async () => {
    planMock.mockResolvedValue(repair())
    const wrapper = render()
    await flushPromises()
    await fillAckAndReason('第一次的理由')
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()
    // 生成计划后进入"确认"阶段
    expect(has('[data-test="repair-confirm"]')).toBe(true)

    await wrapper.setProps({ modelValue: false })
    await wrapper.setProps({ modelValue: true })
    await flushPromises()

    // 重开后回到"生成计划"的表单，上一次的确认不会被沿用
    expect(has('[data-test="repair-form"]')).toBe(true)
    expect(has('[data-test="repair-confirm"]')).toBe(false)
    const textarea = input('[data-test="repair-reason"]', 'TEXTAREA').element as HTMLTextAreaElement
    expect(textarea.value).toBe('')
  })

  // ---------------------------------------------------------------- 超时 / 409 的恢复路径
  //
  // 现场 2026-12-04：复核要重扫两侧全表，前端 8 秒超时后提示"后端超时"，
  // 但后端其实已经算完并落了 PENDING；用户再点一次就被 409「该任务已有待确认的修复」
  // 顶回去，而界面上根本看不到那份计划 —— 只能取消接口手动作业。下面四条钉住恢复路径。

  it('打开时载入后端已存在的待确认计划（超时后不再是死路）', async () => {
    listMock.mockResolvedValue([repair()])
    render()
    await flushPromises()

    // 不重新复核、也不重新生成：直接进入"确认/取消"阶段
    expect(planMock).not.toHaveBeenCalled()
    expect(has('[data-test="repair-confirm"]')).toBe(true)
    expect(q('[data-test="repair-id"]').text()).toBe('rep_1')
    expect(notifyInfoMock).toHaveBeenCalledWith(expect.stringContaining('未确认的计划'))
  })

  it('生成计划超时：走中性提示并尝试载入已有计划，不弹红色失败', async () => {
    // axios 超时的形状：isAxiosError + code=ECONNABORTED
    planMock.mockRejectedValue(Object.assign(new Error('timeout of 120000ms exceeded'), {
      isAxiosError: true,
      code: 'ECONNABORTED',
    }))
    // 打开时后端还没有计划（表单可见）；请求超时之后那份计划才"出现"
    listMock.mockResolvedValueOnce([]).mockResolvedValue([repair()])
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    expect(notifyInfoMock).toHaveBeenCalledWith(expect.stringContaining('超时不代表失败'))
    expect(notifyErrorMock).not.toHaveBeenCalled()
    // 已经落库的那一份被载入，用户可以直接确认或取消
    expect(has('[data-test="repair-confirm"]')).toBe(true)
  })

  it('409「已有待确认的修复」：载入那一份，而不是只弹一句错误', async () => {
    planMock.mockRejectedValue(
      new ApiError('该任务已有待确认的修复（rep_old）；请先确认或取消它', 'http', 409, 'CONFLICT'),
    )
    // 打开时还没有计划；409 之后才拿到那一份
    listMock.mockResolvedValueOnce([]).mockResolvedValue([repair({ id: 'rep_old' })])
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).not.toHaveBeenCalled()
    expect(q('[data-test="repair-id"]').text()).toBe('rep_old')
    expect(has('[data-test="repair-confirm"]')).toBe(true)
  })

  it('「载入待确认计划」一键恢复：没有计划时给中性提示，不报错', async () => {
    listMock.mockResolvedValue([])
    render()
    await flushPromises()

    await q('[data-test="repair-reload"]').trigger('click')
    await flushPromises()

    expect(notifyInfoMock).toHaveBeenCalledWith(expect.stringContaining('没有待确认'))
    expect(notifyErrorMock).not.toHaveBeenCalled()
  })

  it('确认执行超时：中性提示并按 id 回查真实状态（不能让人以为"没删"）', async () => {
    planMock.mockResolvedValue(repair())
    confirmMock.mockRejectedValue(Object.assign(new Error('timeout of 120000ms exceeded'), {
      isAxiosError: true,
      code: 'ECONNABORTED',
    }))
    // 回查时后端已经删完：1 行删除 + 1 个跳过
    getMock.mockResolvedValue(repair({
      status: 'SUCCEEDED',
      deletedRows: 1,
      skippedKeys: 1,
      canConfirm: false,
      message: '已删除 1 行（跳过 1 个执行前已不再多余的键）',
    }))
    render()
    await flushPromises()
    await fillAckAndReason()
    await q('[data-test="repair-plan"]').trigger('click')
    await flushPromises()

    await q('[data-test="repair-confirm"]').trigger('click')
    await flushPromises()

    expect(notifyInfoMock).toHaveBeenCalledWith(expect.stringContaining('不要重复确认'))
    expect(getMock).toHaveBeenCalledWith('rep_1')
    expect(q('[data-test="repair-deleted"]').text()).toBe('1')
    expect(has('[data-test="repair-confirm"]')).toBe(false)
  })
})
