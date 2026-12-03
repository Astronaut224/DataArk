import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import ElementPlus from 'element-plus'
import OverviewView from '@/views/OverviewView.vue'
import type { OverviewSummary } from '@/types/overview'

// vi.mock 的工厂会被提升到文件顶部，直接引用普通 const 会踩暂时性死区，
// 所以这里用 vi.hoisted 把 mock 一起提升。
const mocks = vi.hoisted(() => ({ getOverviewSummary: vi.fn(), listRuns: vi.fn() }))

vi.mock('@/api/overview', () => ({
  getOverviewSummary: mocks.getOverviewSummary,
  listRuns: mocks.listRuns,
}))

const getOverviewSummary = mocks.getOverviewSummary

/** 后端确实没有采集的指标：value 必须是 null，state 必须显式说明。 */
function summary(overrides: Partial<OverviewSummary> = {}): OverviewSummary {
  return {
    collectedAt: '2026-11-30T09:00:00Z',
    window: '24h',
    tasks: { total: 3, running: 1, queued: 0, failed: 1, stopped: 1 },
    abnormalTaskCount: 1,
    datasources: { total: 2, mysql: 1, doris: 1, up: 2, down: 0, unknown: 0 },
    reconciliation: { checked: 2, passed: 1, failed: 1, lastFinishedAt: '2026-11-30T08:00:00Z', state: 'OK' },
    backfill: { active: 0, failedShards: 0, state: 'OK' },
    capacity: {
      configured: true,
      slotsTotal: 8,
      slotsAvailable: 7,
      slotBudget: 0,
      slotsInUse: 1,
      queuedRuns: 0,
      message: 'ok',
      cpuCores: 4,
      physicalMemoryMb: 16384,
      freeMemoryMb: 6864,
      minFreeMemoryMb: 1024,
      memoryKnown: true,
    },
    capacityState: 'OK',
    metrics: {
      processedRows: { value: null, state: 'NOT_AVAILABLE', unit: 'rows', definition: 'source_reads', reason: '未采集读取行数' },
      cdcLagSeconds: { value: null, state: 'NOT_AVAILABLE', unit: 'seconds', reason: '未采集 CDC 延迟' },
      throughputTrend: { state: 'NOT_AVAILABLE', points: [], reason: '无吞吐采样' },
      checkpointDuration: { value: null, state: 'NOT_AVAILABLE', unit: 'ms', reason: '尚未完成 checkpoint' },
      backpressure: { value: null, state: 'NOT_AVAILABLE', unit: 'ms', reason: '未采集背压' },
    },
    metricsCollection: { state: 'OK', consecutiveFailures: 0, lastSuccessAt: null, lastError: null },
    recentRuns: [
      {
        id: 'run_1',
        taskId: 'task_1',
        taskName: '订单同步',
        status: 'FAILED',
        trigger: 'SUBMIT',
        message: '提交失败',
        createdAt: '2026-11-30T08:30:00Z',
        startedAt: null,
        endedAt: '2026-11-30T08:31:00Z',
      },
    ],
    abnormalTasks: [
      {
        taskId: 'task_1',
        taskName: '订单同步',
        lastRunStatus: 'FAILED',
        lastRunAt: '2026-11-30T08:31:00Z',
        message: '提交失败',
      },
    ],
    recentReconciliations: [
      { jobId: 'rec_1', taskId: 'task_1', taskName: '订单同步', status: 'DIFF_FOUND', finishedAt: '2026-11-30T08:00:00Z' },
    ],
    recentBackfills: [],
    ...overrides,
  }
}

function mountView() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'overview', component: { template: '<div />' } },
      { path: '/tasks', name: 'tasks', component: { template: '<div />' } },
      { path: '/datasources', name: 'datasources', component: { template: '<div />' } },
      { path: '/tasks/:id', name: 'task-detail', component: { template: '<div />' } },
    ],
  })
  return mount(OverviewView, { global: { plugins: [ElementPlus, router] } })
}

describe('运行总览（V0.3.0）', () => {
  beforeEach(() => {
    getOverviewSummary.mockReset()
  })

  it('未接入的指标显示「未接入」和原因，不显示 0', async () => {
    getOverviewSummary.mockResolvedValue(summary())
    const wrapper = mountView()
    await flushPromises()

    const rows = wrapper.find('[data-test="kpi-rows"]')
    expect(rows.text()).toContain('未接入')
    // 关键：不能把"没有数据"渲染成 0 行
    expect(rows.text()).not.toMatch(/\b0\s*行/)

    const lag = wrapper.find('[data-test="kpi-lag"]')
    expect(lag.text()).toContain('未接入')
    expect(lag.text()).toContain('未采集 CDC 延迟')

    expect(wrapper.find('[data-test="overview-trend-empty"]').text()).toContain('暂无吞吐采样')
  })

  it('异常任务直接列出并可下钻，失败原因可见', async () => {
    getOverviewSummary.mockResolvedValue(summary())
    const wrapper = mountView()
    await flushPromises()

    const abnormal = wrapper.find('[data-test="overview-abnormal"]')
    expect(abnormal.text()).toContain('订单同步')
    expect(abnormal.text()).toContain('FAILED')
    expect(abnormal.text()).toContain('提交失败')
    // 一句话结论要提示"要处理"
    expect(wrapper.find('[data-test="overview-health"]').text()).toContain('1 个任务需要处理')
  })

  it('没有异常时给出明确空态，而不是留白', async () => {
    getOverviewSummary.mockResolvedValue(
      summary({
        abnormalTaskCount: 0,
        abnormalTasks: [],
        tasks: { total: 2, running: 0, queued: 0, failed: 0, stopped: 2 },
      }),
    )
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-test="overview-abnormal-empty"]').text()).toContain('没有异常任务')
    expect(wrapper.find('[data-test="overview-health"]').text()).toContain('没有运行中的任务')
  })

  it('引擎未配置时容量区明确说未配置，不伪造 slot 数字', async () => {
    getOverviewSummary.mockResolvedValue(
      summary({ capacity: null, capacityState: 'NOT_CONFIGURED' }),
    )
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-test="overview-capacity"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('引擎未配置')
  })

  it('采集连续失败时首页显式报警，而不是让数字悄悄停更', async () => {
    getOverviewSummary.mockResolvedValue(
      summary({
        metricsCollection: {
          state: 'DEGRADED',
          consecutiveFailures: 5,
          lastSuccessAt: '2026-11-30T09:00:00Z',
          lastError: '引擎 REST 无响应',
        },
      }),
    )
    const wrapper = mountView()
    await flushPromises()

    const alert = wrapper.find('[data-test="overview-collection-degraded"]')
    expect(alert.exists()).toBe(true)
    expect(alert.text()).toContain('连续失败 5 轮')
    expect(alert.text()).toContain('引擎 REST 无响应')
  })

  it('checkpoint 无数据时显示「尚无数据」，背压 0 显示 0（0 是有效值）', async () => {
    getOverviewSummary.mockResolvedValue(
      summary({
        metrics: {
          ...summary().metrics,
          checkpointDuration: { value: null, state: 'NOT_AVAILABLE', unit: 'ms', reason: '尚未完成 checkpoint' },
          backpressure: { value: 0, state: 'OK', unit: 'ms', reason: '无背压' },
        },
      }),
    )
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-test="overview-checkpoint"]').text()).toContain('尚无数据')
    // 关键：背压 0 是"确实没有背压"，不能显示成"未接入"
    expect(wrapper.find('[data-test="overview-backpressure"]').text()).toContain('0 ms')
  })

  it('有采样点时画出趋势折线，并把合计与峰值写在图上', async () => {
    getOverviewSummary.mockResolvedValue(
      summary({
        metrics: {
          processedRows: { value: 200, state: 'OK', unit: 'rows', definition: 'source_reads_window', reason: '窗口内增量' },
          cdcLagSeconds: { value: 0.5, state: 'OK', unit: 'seconds', reason: '最近一次采样' },
          throughputTrend: {
            state: 'OK',
            reason: '按小时聚合',
            points: [
              { at: '2026-11-30T01:00:00Z', rows: 120 },
              { at: '2026-11-30T02:00:00Z', rows: 80 },
            ],
          },
          checkpointDuration: { value: 850, state: 'OK', unit: 'ms', reason: '最近一次' },
          backpressure: { value: 0, state: 'OK', unit: 'ms', reason: '无背压' },
        },
      }),
    )
    const wrapper = mountView()
    await flushPromises()

    const trend = wrapper.find('[data-test="overview-trend"]')
    expect(trend.exists()).toBe(true)
    // 有数据时不该再显示空态
    expect(wrapper.find('[data-test="overview-trend-empty"]').exists()).toBe(false)
    expect(trend.text()).toContain('200')
    expect(trend.text()).toContain('峰值 120')
    expect(wrapper.find('[data-test="kpi-lag"]').text()).toContain('0.5')
  })

  it('窗口内全是 0 行时，峰值显示 0 而不是画图用的刻度下限 1', async () => {
    getOverviewSummary.mockResolvedValue(
      summary({
        metrics: {
          processedRows: { value: 0, state: 'OK', unit: 'rows', definition: 'source_reads_window', reason: '窗口内增量' },
          cdcLagSeconds: { value: 0.5, state: 'OK', unit: 'seconds', reason: '最近一次采样' },
          throughputTrend: {
            state: 'OK',
            reason: '按小时聚合',
            points: [{ at: '2026-11-30T10:00:00Z', rows: 0 }],
          },
          checkpointDuration: { value: null, state: 'NOT_AVAILABLE', unit: 'ms', reason: '尚无数据' },
          backpressure: { value: 0, state: 'OK', unit: 'ms', reason: '无背压' },
        },
      }),
    )
    const wrapper = mountView()
    await flushPromises()

    const trend = wrapper.find('[data-test="overview-trend"]')
    // 关键：作业空闲时是"处理了 0 行"，不是"峰值 1 行"——后者会让人以为有流量
    expect(trend.text()).toContain('峰值 0 行/小时')
    expect(trend.text()).not.toContain('峰值 1 行/小时')
  })

  it('接口失败时清空数据并显示错误，不保留上一次的"正常"观感', async () => {
    getOverviewSummary.mockRejectedValueOnce(new Error('后端 500'))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-test="overview-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="overview-kpis"]').exists()).toBe(false)
  })

  it('后端省略 null 字段（value 缺失）时仍显示「未接入」，不能出现 undefined', async () => {
    // 后端配置了 non_null：null 会被整个省略，前端拿到的是 undefined。
    // 这里显式模拟该形状，防止"undefined 行"这类真实事故回归。
    const s = summary()
    const broken = {
      ...s,
      metrics: {
        processedRows: { state: 'NOT_AVAILABLE', unit: 'rows', reason: '未采集读取行数' } as never,
        cdcLagSeconds: { state: 'NOT_AVAILABLE', unit: 'seconds', reason: '未采集 CDC 延迟' } as never,
        throughputTrend: s.metrics.throughputTrend,
        // 后端 non_null 序列化会把 value=null 的字段整个省掉，这几项同样要能容错
        checkpointDuration: { state: 'NOT_AVAILABLE', unit: 'ms', reason: '无' } as never,
        backpressure: { state: 'NOT_AVAILABLE', unit: 'ms', reason: '无' } as never,
      },
    }
    getOverviewSummary.mockResolvedValue(broken)
    const wrapper = mountView()
    await flushPromises()

    const html = wrapper.html()
    expect(html).not.toContain('undefined')
    expect(wrapper.find('[data-test="kpi-rows"]').text()).toContain('未接入')
    expect(wrapper.find('[data-test="kpi-lag"]').text()).toContain('未接入')
  })

  it('切换时间窗会带 window 参数重新请求', async () => {
    getOverviewSummary.mockResolvedValue(summary())
    const wrapper = mountView()
    await flushPromises()
    expect(getOverviewSummary).toHaveBeenCalledWith('24h')

    const radios = wrapper.findAll('input[type="radio"]')
    await radios[2].setValue(true)
    await flushPromises()
    expect(getOverviewSummary).toHaveBeenCalledWith('7d')
  })

  /**
   * V0.4：自动刷新之后，界面必须同时给出「刷新时间」与「数据时间」。
   *
   * 只剩「刷新于」的话，一个采集停摆的首页每 10 秒都会"更新"，看起来永远健康——
   * 这是比"页面明显是旧的"更危险的失败模式。
   */
  it('V0.4：显示数据时间，采集新鲜时不告警', async () => {
    getOverviewSummary.mockResolvedValue(summary({
      dataAsOf: new Date(Date.now() - 10_000).toISOString(),
    }))
    const wrapper = mountView()
    await flushPromises()

    const dataTime = wrapper.find('[data-test="overview-data-time"]')
    expect(dataTime.exists()).toBe(true)
    expect(dataTime.text()).toContain('数据')
    expect(wrapper.find('[data-test="overview-data-stale"]').exists()).toBe(false)
    // 徽标说明"多久自己刷一次"，否则用户不知道页面会不会自己更新
    expect(wrapper.find('[data-test="live-badge"]').exists()).toBe(true)
  })

  it('V0.4：有任务在跑但指标采样停了（超过 2 个周期）时明确告警', async () => {
    getOverviewSummary.mockResolvedValue(summary({
      dataAsOf: new Date(Date.now() - 5 * 60 * 1000).toISOString(),
      tasks: { total: 3, running: 1, queued: 0, failed: 1, stopped: 1 },
    }))
    const wrapper = mountView()
    await flushPromises()

    const stale = wrapper.find('[data-test="overview-data-stale"]')
    expect(stale.exists()).toBe(true)
    expect(stale.text()).toContain('指标数据停在')
  })

  it('V0.4：没有任务在跑时，不因"没有采样"而误报数据陈旧', async () => {
    // 没有活跃作业时采样本来就会停，这时告警属于噪音（会把真的故障淹没）
    getOverviewSummary.mockResolvedValue(summary({
      dataAsOf: new Date(Date.now() - 5 * 60 * 1000).toISOString(),
      tasks: { total: 3, running: 0, queued: 0, failed: 1, stopped: 2 },
    }))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-test="overview-data-stale"]').exists()).toBe(false)
  })
})
