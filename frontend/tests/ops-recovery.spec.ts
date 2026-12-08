import { DOMWrapper, flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as recoveryApi from '@/api/recovery'
import { confirmDanger, notifyError, notifySuccess } from '@/utils/feedback'
import OpsRecoveryView from '@/views/OpsRecoveryView.vue'
import type { RecoveryCandidate, RecoveryJob } from '@/types/recovery'

/**
 * 作业恢复面板（B69 A3 / ADR-0057）。
 *
 * <p>钉的是"不该发生的事"，不是"按钮好看"：
 *   - **创建计划不提交作业**：点「创建」只能调 createJob，绝不能顺带调 startJob；
 *   - **启动/取消都要二次确认**：取消确认则一个请求都不发；
 *   - **没有恢复源不提交**：NEED_DECISION 行只给「确认全量重扫」，且原因必填；
 *   - **终态会话不能再启动/取消**；
 *   - **失败要如实提示**，不能静默当作成功。
 */
vi.mock('@/api/recovery', () => ({
  listCandidates: vi.fn(),
  createJob: vi.fn(),
  listJobs: vi.fn(),
  getJob: vi.fn(),
  startJob: vi.fn(),
  cancelJob: vi.fn(),
  confirmFullRestart: vi.fn(),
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

const listCandidatesMock = vi.mocked(recoveryApi.listCandidates)
const listJobsMock = vi.mocked(recoveryApi.listJobs)
const createJobMock = vi.mocked(recoveryApi.createJob)
const startJobMock = vi.mocked(recoveryApi.startJob)
const cancelJobMock = vi.mocked(recoveryApi.cancelJob)
const confirmFullRestartMock = vi.mocked(recoveryApi.confirmFullRestart)
const confirmDangerMock = vi.mocked(confirmDanger)

/**
 * 弹窗内容的位置取决于是否 `append-to-body`。
 *
 * <p>本弹窗没有设 `append-to-body`（不嵌在别的弹窗里，不会被裁切），Element Plus 就地渲染；
 * 但 `extra-key-repair.spec.ts` 里那个是 teleport 到 body 的。所以这里两边都找一遍——
 * 换配置不会让用例莫名其妙红掉，而"到底渲染在哪"本身不是被测语义。
 */
function q(wrapper: ReturnType<typeof mount>, selector: string): DOMWrapper<Element> {
  const element = wrapper.element.querySelector(selector) ?? document.body.querySelector(selector)
  if (!element) {
    throw new Error(`弹窗里找不到元素：${selector}`)
  }
  return new DOMWrapper(element)
}

function candidate(overrides: Partial<RecoveryCandidate> = {}): RecoveryCandidate {
  return {
    taskId: 'task_1',
    taskName: '订单同步',
    lostRunId: 'run_1',
    lostAt: '2026-12-08T05:00:00Z',
    lostFromStatus: 'RUNNING',
    lostTaskVersion: 1,
    currentVersion: 1,
    versionChanged: false,
    source: 'SAVEPOINT',
    sourcePath: 'hdfs://nn:8020/flink/sp/a',
    recommendedAction: 'RESUME_FROM_SOURCE',
    notes: [],
    ...overrides,
  }
}

function job(overrides: Partial<RecoveryJob> = {}): RecoveryJob {
  return {
    id: 'rec_1',
    status: 'PENDING',
    strategy: 'CHECKPOINT_FIRST',
    total: 1,
    succeeded: 0,
    failed: 0,
    skipped: 0,
    actor: 'admin',
    message: '已计划 1 个任务；尚未提交任何作业',
    createdAt: '2026-12-08T05:10:00Z',
    items: [
      {
        id: 11,
        taskId: 'task_1',
        taskName: '订单同步',
        lostRunId: 'run_1',
        source: 'SAVEPOINT',
        sourcePath: 'hdfs://nn:8020/flink/sp/a',
        taskVersion: 1,
        status: 'PENDING',
        message: null,
      },
    ],
    ...overrides,
  }
}

async function mountView(): Promise<ReturnType<typeof mount>> {
  const wrapper = mount(OpsRecoveryView, {
    global: {
      plugins: [ElementPlus],
      // 子导航依赖路由，本用例只关心恢复逻辑 → 打桩掉
      stubs: { OpsTabs: true, LiveBadge: true },
    },
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  listCandidatesMock.mockResolvedValue([])
  listJobsMock.mockResolvedValue([])
  confirmDangerMock.mockResolvedValue(true)
})

describe('作业恢复面板', () => {
  it('没有候选时不能创建计划，并说明原因', async () => {
    const wrapper = await mountView()

    const create = wrapper.get('[data-test="recovery-create"]')
    expect(create.attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="recovery-create-hint"]').text()).toContain('当前没有需要恢复的作业')
  })

  it('创建计划只调 createJob，不调 startJob（两步式的关键）', async () => {
    listCandidatesMock.mockResolvedValue([candidate()])
    createJobMock.mockResolvedValue(job())
    const wrapper = await mountView()

    await wrapper.get('[data-test="recovery-create"]').trigger('click')
    await flushPromises()

    expect(confirmDangerMock).toHaveBeenCalled()
    expect(createJobMock).toHaveBeenCalledTimes(1)
    // 创建阶段绝不能提交作业
    expect(startJobMock).not.toHaveBeenCalled()
    expect(notifySuccess).toHaveBeenCalledWith(expect.stringContaining('尚未提交任何作业'))
  })

  it('二次确认取消时不创建会话', async () => {
    listCandidatesMock.mockResolvedValue([candidate()])
    confirmDangerMock.mockResolvedValue(false)
    const wrapper = await mountView()

    await wrapper.get('[data-test="recovery-create"]').trigger('click')
    await flushPromises()

    expect(createJobMock).not.toHaveBeenCalled()
  })

  it('已有未结束会话时不能再建（避免两个会话抢同一批任务）', async () => {
    listCandidatesMock.mockResolvedValue([candidate()])
    listJobsMock.mockResolvedValue([job()])
    const wrapper = await mountView()

    expect(wrapper.get('[data-test="recovery-create"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="recovery-create-hint"]').text()).toContain('已有未结束的恢复会话')
  })

  it('启动会话要二次确认，确认后调 startJob', async () => {
    listCandidatesMock.mockResolvedValue([candidate()])
    listJobsMock.mockResolvedValue([job()])
    startJobMock.mockResolvedValue(job({ status: 'RUNNING' }))
    const wrapper = await mountView()

    await wrapper.get('[data-test="recovery-start"]').trigger('click')
    await flushPromises()

    expect(confirmDangerMock).toHaveBeenCalled()
    expect(startJobMock).toHaveBeenCalledWith('rec_1')
  })

  it('终态会话不能再启动或取消', async () => {
    listCandidatesMock.mockResolvedValue([])
    listJobsMock.mockResolvedValue([job({ status: 'COMPLETED' })])
    const wrapper = await mountView()

    expect(wrapper.get('[data-test="recovery-start"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="recovery-cancel"]').attributes('disabled')).toBeDefined()
  })

  it('取消会话要二次确认，确认后调 cancelJob', async () => {
    listCandidatesMock.mockResolvedValue([candidate()])
    listJobsMock.mockResolvedValue([job({ status: 'RUNNING' })])
    cancelJobMock.mockResolvedValue(job({ status: 'CANCELED' }))
    const wrapper = await mountView()

    await wrapper.get('[data-test="recovery-cancel"]').trigger('click')
    await flushPromises()

    expect(confirmDangerMock).toHaveBeenCalled()
    expect(cancelJobMock).toHaveBeenCalledWith('rec_1')
    expect(startJobMock).not.toHaveBeenCalled()
  })

  it('启动失败要提示错误，不能静默当成功', async () => {
    listCandidatesMock.mockResolvedValue([candidate()])
    listJobsMock.mockResolvedValue([job()])
    startJobMock.mockRejectedValue(new Error('已有未结束的恢复会话'))
    const wrapper = await mountView()

    await wrapper.get('[data-test="recovery-start"]').trigger('click')
    await flushPromises()

    expect(notifyError).toHaveBeenCalledWith(expect.stringContaining('已有未结束的恢复会话'))
    expect(notifySuccess).not.toHaveBeenCalled()
  })

  it('NEED_DECISION 明细：原因必填，填了才提交全量重扫', async () => {
    const needDecision = job({
      status: 'COMPLETED',
      skipped: 1,
      items: [
        {
          id: 21,
          taskId: 'task_2',
          taskName: '退款同步',
          lostRunId: 'run_2',
          source: 'NONE',
          sourcePath: null,
          taskVersion: 1,
          status: 'NEED_DECISION',
          message: '没有可用的 checkpoint 或同版本保存点',
        },
      ],
    })
    listCandidatesMock.mockResolvedValue([])
    listJobsMock.mockResolvedValue([needDecision])
    confirmFullRestartMock.mockResolvedValue(needDecision)
    const wrapper = await mountView()

    // 提示必须出现：这类任务一行都没提交
    expect(wrapper.get('[data-test="recovery-need-decision"]').text()).toContain('没有恢复源')

    await wrapper.get('[data-test="recovery-confirm-21"]').trigger('click')
    await flushPromises()

    // 原因为空 → 提交按钮不可用
    expect(q(wrapper, '[data-test="recovery-confirm-submit"]').attributes('disabled')).toBeDefined()

    // data-test 直接落在内部 <textarea> 上（Element Plus 把属性透传给输入元素）
    await q(wrapper, 'textarea[data-test="recovery-confirm-reason"]').setValue('表数据已全乱')
    await flushPromises()
    expect(q(wrapper, '[data-test="recovery-confirm-submit"]').attributes('disabled')).toBeUndefined()

    await q(wrapper, '[data-test="recovery-confirm-submit"]').trigger('click')
    await flushPromises()

    expect(confirmFullRestartMock).toHaveBeenCalledWith('rec_1', 21, '表数据已全乱')
  })
})
