import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as flinkSqlApi from '@/api/flinkSql'
import FlinkSqlRunsDialog from '@/components/FlinkSqlRunsDialog.vue'
import { confirmDanger, notifyError, notifySuccess } from '@/utils/feedback'
import type { FlinkSqlRun, FlinkSqlTask } from '@/types/flinkSql'

vi.mock('@/api/flinkSql', () => ({
  startFlinkSqlRun: vi.fn(),
  listFlinkSqlRuns: vi.fn(),
  getFlinkSqlRun: vi.fn(),
  stopFlinkSqlRun: vi.fn(),
  isFlinkSqlDisabled: vi.fn(() => false),
}))

vi.mock('@/utils/feedback', () => ({
  confirmDanger: vi.fn(),
  notifyError: vi.fn(),
  notifySuccess: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

const task = { id: 'fsql_1', name: '订单宽表', currentVersion: 2 } as unknown as FlinkSqlTask
const JOB_ID = '0123456789abcdef0123456789abcdef'

function run(overrides: Partial<FlinkSqlRun> = {}): FlinkSqlRun {
  return {
    id: 'fsqlrun_1',
    taskId: 'fsql_1',
    taskName: '订单宽表',
    taskVersion: 2,
    jobId: JOB_ID,
    jobName: `dataark-flink-sql-fsql_1-v2-fsqlrun_1`,
    status: 'RUNNING',
    trigger: 'SUBMIT',
    parallelism: 1,
    message: '已提交到专属集群，等待作业运行',
    flinkState: 'RUNNING',
    clusterId: 'cl_test',
    createdBy: 'tester',
    createdAt: '2026-12-29T02:00:00Z',
    startedAt: '2026-12-29T02:00:01Z',
    endedAt: null,
    updatedAt: '2026-12-29T02:00:02Z',
    ...overrides,
  }
}

const listRunsMock = vi.mocked(flinkSqlApi.listFlinkSqlRuns)
const startRunMock = vi.mocked(flinkSqlApi.startFlinkSqlRun)
const stopRunMock = vi.mocked(flinkSqlApi.stopFlinkSqlRun)
const confirmMock = vi.mocked(confirmDanger)
const notifySuccessMock = vi.mocked(notifySuccess)
const notifyErrorMock = vi.mocked(notifyError)

let wrapper: VueWrapper | undefined

function mountDialog(): VueWrapper {
  wrapper = mount(FlinkSqlRunsDialog, {
    props: { modelValue: true, task },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  confirmMock.mockResolvedValue(true)
  listRunsMock.mockResolvedValue([])
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  document.body.innerHTML = ''
})

describe('FlinkSqlRunsDialog', () => {
  it('读取并展示运行列表；详情显示完整作业 ID、集群与失败/状态说明', async () => {
    listRunsMock.mockResolvedValue([
      run({ message: '源库连接失败：Access denied', flinkState: 'FAILED', status: 'FAILED' }),
    ])
    const current = mountDialog()
    await flushPromises()

    expect(listRunsMock).toHaveBeenCalledWith('fsql_1')
    const table = current.find('[data-test="flink-sql-runs-table"]')
    expect(table.text()).toContain('失败')
    expect(table.text()).toContain('0123456789ab')
    expect(table.text()).toContain('源库连接失败：Access denied')

    await current.find('[data-test="flink-sql-run-detail-button-fsqlrun_1"]').trigger('click')
    await flushPromises()
    const detail = current.find('[data-test="flink-sql-run-detail"]')
    expect(detail.exists()).toBe(true)
    expect(detail.text()).toContain(JOB_ID)
    expect(detail.text()).toContain('cl_test')
    expect(detail.text()).toContain('源库连接失败：Access denied')
    expect(detail.text()).toContain('v2')

    // 不提供 CDC 专属操作入口（补流/核对/编排/保存点）
    const forbiddenButtons = current.findAll('button').filter((button) =>
      /补流|补数|核对|编排|保存点/.test(button.text()),
    )
    expect(forbiddenButtons).toHaveLength(0)
  })

  it('启动：调用运行接口并刷新列表；存在活跃运行后禁用再次启动', async () => {
    const running = run()
    listRunsMock.mockResolvedValueOnce([]).mockResolvedValue([running])
    startRunMock.mockResolvedValue(running)
    const current = mountDialog()
    await flushPromises()

    const startButton = current.find('[data-test="flink-sql-run-start"]')
    expect(startButton.attributes('disabled')).toBeUndefined()
    await startButton.trigger('click')
    await flushPromises()

    expect(startRunMock).toHaveBeenCalledWith('fsql_1')
    expect(listRunsMock).toHaveBeenCalledTimes(2)
    expect(notifySuccessMock).toHaveBeenCalled()
    expect(current.find('[data-test="flink-sql-runs-table"]').text()).toContain('运行中')
    expect(current.find('[data-test="flink-sql-run-start"]').attributes('disabled')).toBeDefined()
  })

  it('平台运行中 + Flink RESTARTING：显示重启标识与最内层根因，不误报为失败终态', async () => {
    listRunsMock.mockResolvedValue([
      run({
        status: 'RUNNING',
        flinkState: 'RESTARTING',
        message: '集群侧重启中（Flink: RESTARTING）：java.lang.IllegalStateException: '
          + 'TaskManager was lost and is restarting from checkpoint',
      }),
    ])
    const current = mountDialog()
    await flushPromises()

    const table = current.find('[data-test="flink-sql-runs-table"]')
    const statusCell = current.find('[data-test="flink-sql-run-status-fsqlrun_1"]')
    expect(statusCell.text()).toContain('运行中')
    expect(statusCell.text()).toContain('Flink 重启中')
    expect(statusCell.text()).not.toContain('失败')
    expect(table.text()).toContain('TaskManager was lost')
    expect(current.find('[data-test="flink-sql-run-restarting-fsqlrun_1"]').exists()).toBe(true)

    await current.find('[data-test="flink-sql-run-detail-button-fsqlrun_1"]').trigger('click')
    await flushPromises()
    const detail = current.find('[data-test="flink-sql-run-detail"]')
    expect(detail.text()).toContain('RESTARTING')
    expect(detail.text()).toContain('TaskManager was lost')
    expect(detail.find('[data-test="flink-sql-run-detail-restarting"]').exists()).toBe(true)
    // 重启中是平台 RUNNING 的过程态，不应展示成终态失败
    expect(detail.find('.el-tag--danger').exists()).toBe(false)
  })

  it('启动返回 FAILED 时不误报成功，并展示脱敏后的失败消息', async () => {
    const failed = run({
      status: 'FAILED',
      flinkState: null,
      message: '提交失败：连接超时',
    })
    startRunMock.mockResolvedValue(failed)
    listRunsMock.mockResolvedValueOnce([]).mockResolvedValue([failed])
    const current = mountDialog()
    await flushPromises()

    await current.find('[data-test="flink-sql-run-start"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).toHaveBeenCalledWith('提交失败：连接超时')
    expect(notifySuccessMock).not.toHaveBeenCalled()
    expect(current.find('[data-test="flink-sql-runs-table"]').text()).toContain('失败')
  })

  it('启动被服务端拒绝（如专属集群未启用）时展示后端原因', async () => {
    startRunMock.mockRejectedValue(new Error('专属集群未启用，不能启动（首期不降级排队）'))
    const current = mountDialog()
    await flushPromises()

    await current.find('[data-test="flink-sql-run-start"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).toHaveBeenCalledWith(expect.stringContaining('专属集群未启用'))
    expect(current.find('[data-test="flink-sql-runs-error"]').text()).toContain('专属集群未启用')
  })

  it('停止：确认后调用取消接口并刷新；不做优雅停止/保存点', async () => {
    const running = run()
    const canceled = run({
      status: 'CANCELED',
      flinkState: 'CANCELED',
      message: '已请求取消（不生成保存点），等待专属集群收敛',
      endedAt: '2026-12-29T02:03:00Z',
    })
    listRunsMock.mockResolvedValueOnce([running]).mockResolvedValue([canceled])
    stopRunMock.mockResolvedValue(canceled)
    const current = mountDialog()
    await flushPromises()

    await current.find('[data-test="flink-sql-run-stop-fsqlrun_1"]').trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalled()
    expect(stopRunMock).toHaveBeenCalledWith('fsqlrun_1')
    expect(notifySuccessMock).toHaveBeenCalled()
    expect(current.find('[data-test="flink-sql-runs-table"]').text()).toContain('已取消')
  })
})
