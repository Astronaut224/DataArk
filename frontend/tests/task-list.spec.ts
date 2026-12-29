import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import * as taskApi from '@/api/task'
import * as datasourceApi from '@/api/datasources'
import * as backfillApi from '@/api/backfill'
import * as reconcileApi from '@/api/reconcile'
import * as flinkSqlApi from '@/api/flinkSql'
import { listTables, readTableSchema } from '@/api/metadata'
import { confirmDanger, notifyError, notifyInfo, notifySuccess } from '@/utils/feedback'
import { ApiError } from '@/api/errors'
import TaskListView from '@/views/TaskListView.vue'
import type { DataSource } from '@/types/datasource'
import type { RunView, SyncTask } from '@/types/task'
import type { FlinkSqlCapabilities } from '@/types/flinkSql'

// B04：运行弹窗内嵌切换区块，这里显式 mock，避免测试里悄悄发真实 HTTP
vi.mock('@/api/switchover', () => ({
  listSwitchovers: vi.fn().mockResolvedValue([]),
  createSwitchover: vi.fn(),
  getSwitchover: vi.fn(),
  confirmSwitchover: vi.fn(),
  cancelSwitchover: vi.fn(),
}))

vi.mock('@/api/task', () => ({
  listTasks: vi.fn(),
  getTask: vi.fn(),
  createTask: vi.fn(),
  updateTask: vi.fn(),
  deleteTask: vi.fn(),
  validateDraft: vi.fn(),
  validateStored: vi.fn(),
  listVersions: vi.fn(),
  getVersion: vi.fn(),
  listServerIds: vi.fn(),
  listActiveRuns: vi.fn(),
  listCheckpointAlerts: vi.fn(),
  getCapacity: vi.fn(),
  retryQueuedRun: vi.fn(),
  drainQueue: vi.fn(),
  submitTask: vi.fn(),
  resumeTask: vi.fn(),
  listRuns: vi.fn(),
  listSavepoints: vi.fn().mockResolvedValue([]),
  deleteSavepoint: vi.fn(),
  listOrchestrations: vi.fn().mockResolvedValue([]),
  createOrchestration: vi.fn(),
  confirmOrchestration: vi.fn(),
  cancelOrchestration: vi.fn(),
  retryOrchestrationResume: vi.fn(),
  refreshRun: vi.fn(),
  stopRun: vi.fn(),
  cancelRun: vi.fn(),
}))

vi.mock('@/api/datasources', () => ({
  listDataSources: vi.fn(),
  createDataSource: vi.fn(),
  updateDataSource: vi.fn(),
  deleteDataSource: vi.fn(),
  testConnection: vi.fn(),
  testStoredDataSource: vi.fn(),
}))

vi.mock('@/api/reconcile', () => ({
  listReconciliations: vi.fn().mockResolvedValue([]),
  createReconcile: vi.fn(),
  getReconcile: vi.fn(),
  startReconcile: vi.fn(),
  retryReconcile: vi.fn(),
  listReconcileSchemaDiffs: vi.fn().mockResolvedValue([]),
  listReconcileDiffs: vi.fn().mockResolvedValue([]),
}))

vi.mock('@/api/backfill', () => ({
  listBackfills: vi.fn().mockResolvedValue([]),
  createBackfillFromReconcile: vi.fn(),
  createBackfill: vi.fn(),
  getBackfill: vi.fn(),
  listShards: vi.fn().mockResolvedValue([]),
  startBackfill: vi.fn(),
  cancelBackfill: vi.fn(),
  retryFailedBackfill: vi.fn(),
}))

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn().mockResolvedValue([]),
  readTableSchema: vi.fn(),
}))

vi.mock('@/api/flinkSql', () => ({
  getFlinkSqlCapabilities: vi.fn(),
  validateFlinkSql: vi.fn(),
  createFlinkSqlTask: vi.fn(),
  listFlinkSqlTasks: vi.fn(),
  getFlinkSqlTask: vi.fn(),
  updateFlinkSqlTask: vi.fn(),
  deleteFlinkSqlTask: vi.fn(),
  listFlinkSqlTaskVersions: vi.fn(),
  getFlinkSqlTaskVersion: vi.fn(),
  validateStoredFlinkSqlTask: vi.fn(),
  startFlinkSqlRun: vi.fn(),
  listFlinkSqlRuns: vi.fn(),
  getFlinkSqlRun: vi.fn(),
  stopFlinkSqlRun: vi.fn(),
  isFlinkSqlDisabled: vi.fn(() => false),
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

const listTasksMock = vi.mocked(taskApi.listTasks)
const validateDraftMock = vi.mocked(taskApi.validateDraft)
const validateStoredMock = vi.mocked(taskApi.validateStored)
const listVersionsMock = vi.mocked(taskApi.listVersions)
const deleteTaskMock = vi.mocked(taskApi.deleteTask)
const listServerIdsMock = vi.mocked(taskApi.listServerIds)
const listActiveRunsMock = vi.mocked(taskApi.listActiveRuns)
const listCheckpointAlertsMock = vi.mocked(taskApi.listCheckpointAlerts)
const getCapacityMock = vi.mocked(taskApi.getCapacity)
const retryQueuedMock = vi.mocked(taskApi.retryQueuedRun)
const submitTaskMock = vi.mocked(taskApi.submitTask)
const listRunsMock = vi.mocked(taskApi.listRuns)
const listSavepointsMock = vi.mocked(taskApi.listSavepoints)
const deleteSavepointMock = vi.mocked(taskApi.deleteSavepoint)
const listOrchestrationsMock = vi.mocked(taskApi.listOrchestrations)
const createOrchestrationMock = vi.mocked(taskApi.createOrchestration)
const confirmOrchestrationMock = vi.mocked(taskApi.confirmOrchestration)
const retryOrchestrationResumeMock = vi.mocked(taskApi.retryOrchestrationResume)
const stopRunMock = vi.mocked(taskApi.stopRun)
const listReconcileMock = vi.mocked(reconcileApi.listReconciliations)
const createReconcileMock = vi.mocked(reconcileApi.createReconcile)
const startReconcileMock = vi.mocked(reconcileApi.startReconcile)
const retryReconcileMock = vi.mocked(reconcileApi.retryReconcile)
const schemaDiffsMock = vi.mocked(reconcileApi.listReconcileSchemaDiffs)
const listReconcileDiffsMock = vi.mocked(reconcileApi.listReconcileDiffs)
const listBackfillsMock = vi.mocked(backfillApi.listBackfills)
const fromReconcileMock = vi.mocked(backfillApi.createBackfillFromReconcile)
const createBackfillMock = vi.mocked(backfillApi.createBackfill)
const startBackfillMock = vi.mocked(backfillApi.startBackfill)
const listShardsMock = vi.mocked(backfillApi.listShards)
const retryBackfillMock = vi.mocked(backfillApi.retryFailedBackfill)
const listDsMock = vi.mocked(datasourceApi.listDataSources)
const listTablesMock = vi.mocked(listTables)
const readSchemaMock = vi.mocked(readTableSchema)
const confirmMock = vi.mocked(confirmDanger)
const notifyErrorMock = vi.mocked(notifyError)
const notifyInfoMock = vi.mocked(notifyInfo)
const notifySuccessMock = vi.mocked(notifySuccess)
const getFlinkSqlCapabilitiesMock = vi.mocked(flinkSqlApi.getFlinkSqlCapabilities)
const listFlinkSqlTasksMock = vi.mocked(flinkSqlApi.listFlinkSqlTasks)

function flinkCapabilities(): FlinkSqlCapabilities {
  return {
    phase: 'R3-T05',
    types: ['INT', 'BIGINT', 'DECIMAL(p,s)', 'VARCHAR(n)'],
    functions: [],
    operators: ['+', '-', '*', '/', '=', '<>', '!=', '<', '<=', '>', '>=', 'AND', 'OR', 'NOT',
      'IS NULL', 'IS NOT NULL', 'CASE WHEN', 'CAST'],
    projections: ['裸列', '列别名', '算术 + - * /', 'CASE WHEN ... THEN ... ELSE ... END', 'CAST(expr AS <type>)'],
    forbidden: ['LEFT / RIGHT / FULL / CROSS JOIN'],
    limits: { maxSqlLength: 8000, tableCount: 2, parallelism: 1, projectionItems: 100 },
    engine: { flink: '1.20.1', flinkCdc: '3.7.0-1.20', dorisConnector: '1.20-25.1.0' },
    expressionsSupported: true,
    whereSupported: true,
  }
}

function ds(overrides: Partial<DataSource> = {}): DataSource {
  return {
    id: 'ds_mysql',
    name: '业务库',
    type: 'MYSQL',
    host: '127.0.0.1',
    port: 3306,
    database: 'demo',
    username: 'reader',
    status: 'UP',
    configVersion: 1,
    createdAt: '2026-11-24T00:00:00Z',
    updatedAt: '2026-11-24T00:00:00Z',
    secretConfigured: true,
    ...overrides,
  }
}

function task(overrides: Partial<SyncTask> = {}): SyncTask {
  return {
    id: 'task_1',
    name: '订单同步',
    description: 'T005 任务',
    source: { id: 'ds_mysql', name: '业务库', type: 'MYSQL', database: 'demo' },
    sink: { id: 'ds_doris', name: '分析库', type: 'DORIS', database: 'ods' },
    status: 'DISABLED',
    currentVersion: 2,
    parallelism: 1,
    schemaChangeBehavior: 'lenient',
    serverId: '5400-5404',
    tables: [
      {
        sourceTable: 'demo.orders',
        sinkTable: 'ods.orders',
        columns: [
          { sourceColumn: 'id', sinkColumn: 'id' },
          { sourceColumn: 'order_no', sinkColumn: 'order_code' },
        ],
      },
    ],
    latestChecksum: 'abc123def456',
    createdAt: '2026-11-24T00:00:00Z',
    updatedAt: '2026-11-24T01:00:00Z',
    ...overrides,
  }
}

// B27 起 TaskListView 用 useRoute()/useRouter() 消费 `?draftFrom=`。
// 不装 router 会让 mounted hook 抛错（组件实际没挂载成功），而断言只看静态文案仍可能"通过"——
// 那是假绿。这里装真实内存路由，保留真实注入行为，而不是把 vue-router 整个 stub 掉。
const router = createRouter({
  history: createMemoryHistory(),
  routes: [
    { path: '/tasks', component: { template: '<div />' } },
    // V0.3.0：列表主操作「详情」跳到任务详情页
    { path: '/tasks/:id', name: 'task-detail', component: { template: '<div />' } },
    // 任务页现在会跳到数据浏览页；没有这条路由时 push 会失败，"跳转正确"就无从断言
    {
      path: '/datasources/:id/browse',
      name: 'datasource-browse',
      component: { template: '<div />' },
    },
  ],
})

beforeAll(async () => {
  await router.push('/tasks')
  await router.isReady()
})

function render() {
  return mount(TaskListView, { global: { plugins: [ElementPlus, router] } })
}

/**
 * 展开某一行的「更多」菜单。
 *
 * V0.3.0 起列表主操作只留「详情 / 启动或停止 / 更多」，运行记录、补数、核对、
 * 数据浏览、编辑、版本、校验、删除都在菜单里 —— 测试必须走真实用户路径：
 * 先展开菜单，再点菜单项。直接找菜单项会拿到空节点（这正是"动作收敛"的代价）。
 */
async function openMore(wrapper: ReturnType<typeof render>, taskId: string): Promise<void> {
  const trigger = wrapper.find(`[data-test="task-more-${taskId}"]`)
  expect(trigger.exists(), `行 ${taskId} 的「更多」按钮应存在`).toBe(true)
  await trigger.trigger('click')
}

beforeEach(() => {
  vi.clearAllMocks()
  // 默认功能关闭：既有 CDC 任务页测试不应看到 Flink SQL 页签
  getFlinkSqlCapabilitiesMock.mockRejectedValue(new Error('FLINK_SQL_DISABLED'))
  listFlinkSqlTasksMock.mockResolvedValue([])
  listDsMock.mockResolvedValue([ds(), ds({ id: 'ds_doris', name: '分析库', type: 'DORIS', port: 9030, httpPort: 8030, database: 'ods' })])
  listTasksMock.mockResolvedValue([task()])
  listTablesMock.mockResolvedValue([{ name: 'orders', type: 'BASE TABLE' }])
  readSchemaMock.mockResolvedValue({
    database: 'demo',
    table: 'orders',
    tableType: 'BASE TABLE',
    columns: [
      { name: 'id', dataType: 'bigint', nullable: false, columnKey: 'PRI', comment: '主键', position: 1 },
      { name: 'order_no', dataType: 'varchar(64)', nullable: false, columnKey: '', comment: '订单号', position: 2 },
    ],
    indexes: [],
    truncated: false,
  })
  confirmMock.mockResolvedValue(true)
  listActiveRunsMock.mockResolvedValue([])
  // 默认没有 checkpoint 告警；需要红点的用例自己覆盖
  listCheckpointAlertsMock.mockResolvedValue([])
  listRunsMock.mockResolvedValue([])
  listServerIdsMock.mockResolvedValue([])
  listReconcileMock.mockResolvedValue([])
  listReconcileDiffsMock.mockResolvedValue([])
  listBackfillsMock.mockResolvedValue([])
  listShardsMock.mockResolvedValue([])
  getCapacityMock.mockResolvedValue({
    configured: true, slotsTotal: 4, slotsAvailable: 4, slotBudget: 0,
    slotsInUse: 0, queuedRuns: 0, message: 'ok',
    cpuCores: 16, physicalMemoryMb: 32768, freeMemoryMb: 16384,
    minFreeMemoryMb: 512, memoryKnown: true,
  })
})

describe('TaskListView 同步任务页', () => {
  it('渲染任务列表：版本、表字段数、源→目标', async () => {
    const wrapper = render()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('订单同步')
    expect(text).toContain('业务库')
    expect(text).toContain('分析库')
    expect(text).toContain('v2')
    expect(text).toContain('1 表 / 2 字段')
  })

  it('缺少 Doris 数据源时禁用新建并给出提示', async () => {
    listDsMock.mockResolvedValue([ds()])
    const wrapper = render()
    await flushPromises()

    const createButton = wrapper.find('[data-test="task-create"]')
    expect(createButton.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('至少需要一个 MySQL 数据源和一个 Doris 数据源')
  })

  it('加载失败时展示错误但不崩溃', async () => {
    listTasksMock.mockRejectedValue(new Error('后端不可达'))
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="task-error"]').text()).toContain('后端不可达')
  })

  it('打开新建弹窗，选中表后按真实结构预填字段映射并可试校验', async () => {
    validateDraftMock.mockResolvedValue({
      valid: true,
      problems: [],
      yamlPreview: 'source:\n  type: mysql\n  password: "******"',
    })
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="task-create"]').trigger('click')
    await flushPromises()

    // 弹窗内选择表（el-select 多选通过组件事件驱动）
    const dialog = wrapper.findComponent({ name: 'TaskEditDialog' })
    expect(dialog.exists()).toBe(true)

    // 真实操作顺序：先选源数据源（触发按库拉表），再选表（触发按真实结构预填字段）
    const selects = dialog.findAllComponents({ name: 'ElSelect' })
    expect(selects.length).toBeGreaterThan(0)
    selects[0].vm.$emit('update:modelValue', 'ds_mysql')
    await flushPromises()
    expect(listTablesMock).toHaveBeenCalledWith('ds_mysql')

    await (dialog.vm as unknown as { onTablesChange: (v: string[]) => Promise<void> })
      .onTablesChange(['demo.orders'])
    await flushPromises()

    expect(readSchemaMock).toHaveBeenCalledWith('ds_mysql', 'orders')

    // 试校验按钮走 api
    await dialog.find('[data-test="task-validate"]').trigger('click')
    await flushPromises()
    expect(validateDraftMock).toHaveBeenCalled()
    expect(dialog.text()).toContain('试校验通过')
    expect(dialog.find('[data-test="task-yaml"]').text()).toContain('password: "******"')
  })


  it('编辑已有任务时回填表与字段映射（不得被初始化误清空）', async () => {
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-edit-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskEditDialog' })
    expect(dialog.exists()).toBe(true)
    // 回填名称、已选表与字段
    expect((dialog.find('[data-test="task-name"]').element as HTMLInputElement).value)
      .toBe('订单同步')
    expect(dialog.text()).toContain('已选 1 张表、2 个字段')

    // 展开映射后应看到真实字段行
    await dialog.findAll('.el-collapse-item__header')[0].trigger('click')
    await flushPromises()
    const mapping = dialog.find('[data-test="task-mapping"]')
    expect(mapping.exists()).toBe(true)
    expect(mapping.text()).toContain('order_no')
  })

  it('试校验不通过时列出全部问题（不静默成功）', async () => {
    validateDraftMock.mockResolvedValue({
      valid: false,
      problems: ['源表必须属于源数据源库 demo：other.orders', '目标列重复（demo.orders）：c1'],
      yamlPreview: undefined,
    })
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="task-create"]').trigger('click')
    await flushPromises()
    const dialog = wrapper.findComponent({ name: 'TaskEditDialog' })
    await dialog.find('[data-test="task-validate"]').trigger('click')
    await flushPromises()

    const problems = dialog.find('[data-test="task-problems"]').text()
    expect(problems).toContain('源表必须属于源数据源库')
    expect(problems).toContain('目标列重复')
    expect(dialog.text()).toContain('试校验未通过')
  })

  it('版本弹窗展示历史版本与脱敏 YAML', async () => {
    listVersionsMock.mockResolvedValue([
      {
        version: 2,
        checksum: 'ffeeddccbbaa9988',
        createdAt: '2026-11-24T01:00:00Z',
        createdBy: 'system',
        parallelism: 1,
        schemaChangeBehavior: 'lenient',
        tables: task().tables,
        yamlPreview: 'pipeline:\n  name: "订单同步"',
      },
    ])
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-versions-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskVersionsDialog' })
    expect(dialog.exists()).toBe(true)
    expect(dialog.text()).toContain('v2')
    expect(dialog.find('[data-test="task-version-yaml"]').text()).toContain('pipeline')
  })

  it('校验已保存任务：通过给成功提示，失败给问题摘要', async () => {
    validateStoredMock.mockResolvedValue({ valid: true, problems: [], yamlPreview: 'a: b' })
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-validate-task_1"]').trigger('click')
    await flushPromises()
    expect(notifySuccessMock).toHaveBeenCalledWith(expect.stringContaining('校验通过'))

    validateStoredMock.mockResolvedValue({ valid: false, problems: ['任务名称已存在'], yamlPreview: undefined })
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-validate-task_1"]').trigger('click')
    await flushPromises()
    expect(notifyErrorMock).toHaveBeenCalledWith(expect.stringContaining('校验未通过'))
  })


  it('启动任务：调用 submit 并在成功后刷新', async () => {
    submitTaskMock.mockResolvedValue({
      id: 'run_1',
      taskId: 'task_1',
      taskName: '订单同步',
      taskVersion: 2,
      jobId: '0123456789abcdef0123456789abcdef',
      status: 'RUNNING',
      trigger: 'SUBMIT',
      createdAt: '2026-11-24T00:00:00Z',
      updatedAt: '2026-11-24T00:00:00Z',
    })
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="task-start-task_1"]').trigger('click')
    await flushPromises()

    expect(submitTaskMock).toHaveBeenCalledWith('task_1')
    expect(notifySuccessMock).toHaveBeenCalledWith(expect.stringContaining('已提交'))
  })

  /**
   * 现场 2026-12-04：点「启动」超过前端超时时间，界面弹红色"请求超时"，但过一会任务其实起来了。
   * 超时 ≠ 失败：必须用中性提示 + 引导去看运行记录，否则用户会重复点启动、或以为没启动。
   */
  it('启动请求超时：用中性提示而不是红色错误（任务可能已在后台起来）', async () => {
    submitTaskMock.mockRejectedValue(new ApiError('请求超时：后端服务未在预期时间内响应', 'timeout'))
    notifyInfoMock.mockClear()
    notifyErrorMock.mockClear()
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="task-start-task_1"]').trigger('click')
    await flushPromises()

    expect(notifyInfoMock).toHaveBeenCalledWith(expect.stringContaining('超时'))
    expect(notifyErrorMock).not.toHaveBeenCalledWith(expect.stringContaining('超时'))
  })

  it('已有活跃运行时行内显示运行中，主操作换成「停止」而不是可重复点的「启动」', async () => {
    listActiveRunsMock.mockResolvedValue([
      {
        id: 'run_active',
        taskId: 'task_1',
        taskName: '订单同步',
        taskVersion: 2,
        jobId: '0123456789abcdef0123456789abcdef',
        status: 'RUNNING',
        trigger: 'SUBMIT',
        createdAt: '2026-11-24T00:00:00Z',
        updatedAt: '2026-11-24T00:00:00Z',
      },
    ])
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="task-run-status-task_1"]').text()).toContain('运行中')
    // 运行中时不该再给「启动」入口（避免重复提交），而是给「停止」
    expect(wrapper.find('[data-test="task-start-task_1"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="task-stop-task_1"]').exists()).toBe(true)
  })

  it('列表主操作只留详情/启动/更多，次要动作收在菜单里且执行后收起', async () => {
    const wrapper = render()
    await flushPromises()

    // 主操作可见
    expect(wrapper.find('[data-test="task-detail-task_1"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="task-start-task_1"]').exists()).toBe(true)
    // 次要动作在菜单展开前不在 DOM 里（这是"减负"的实际效果，不是隐藏样式）
    expect(wrapper.find('[data-test="task-delete-task_1"]').exists()).toBe(false)

    await openMore(wrapper, 'task_1')
    expect(wrapper.find('[data-test="task-menu-task_1"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="task-delete-task_1"]').exists()).toBe(true)
    // 菜单必须渲染在表格之外：el-table 给每个单元格都设了 z-index（层叠上下文），
    // 菜单放在单元格里会被后面行盖住（2026-12-04 现场截图）
    expect(wrapper.find('[data-test="task-table"] [data-test="task-menu-task_1"]').exists()).toBe(false)

    // 执行菜单项后菜单自动收起，不会挡住下一行
    await wrapper.find('[data-test="task-versions-task_1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="task-menu-task_1"]').exists()).toBe(false)
  })

  it('「更多」菜单按触发按钮定位并贴底上翻，不再被表格 overflow 裁掉', async () => {
    const wrapper = render()
    await flushPromises()

    // jsdom 不会真的布局，这里显式给出按钮矩形：贴近视口底部，必须向上翻
    const trigger = wrapper.find('[data-test="task-more-task_1"]')
    const rect = { top: 900, bottom: 924, left: 1800, right: 1840, width: 40, height: 24, x: 1800, y: 900 }
    Object.defineProperty(trigger.element, 'getBoundingClientRect', { value: () => rect, configurable: true })

    await trigger.trigger('click')
    await flushPromises()

    const menu = wrapper.find('[data-test="task-menu-task_1"]')
    expect(menu.exists()).toBe(true)
    // fixed 定位：内联 style 必须带 top/left，否则又会退回被裁切的 absolute
    // fixed 由 class 提供；内联 style 只负责坐标，必须带 top/left
    const style = menu.attributes('style') ?? ''
    expect(style).toContain('top:')
    expect(style).toContain('left:')

    const top = Number(/top:\s*(-?\d+(?:\.\d+)?)px/.exec(style)?.[1] ?? '0')
    const left = Number(/left:\s*(-?\d+(?:\.\d+)?)px/.exec(style)?.[1] ?? '0')
    // 900+292 > 视口高（jsdom 默认 768）→ 应当翻到按钮上方
    expect(top).toBeLessThan(rect.top)
    // 右侧空间不足 → 左移贴边，不能把左边界推到负值
    expect(left).toBeGreaterThan(0)
  })

  it('页面滚动时收起「更多」菜单，避免 fixed 菜单停在半空', async () => {
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    expect(wrapper.find('[data-test="task-menu-task_1"]').exists()).toBe(true)

    // 菜单坐标是打开时算好的，滚动后按钮移走而菜单不动 → 必须收起
    document.dispatchEvent(new Event('scroll'))
    await flushPromises()

    expect(wrapper.find('[data-test="task-menu-task_1"]').exists()).toBe(false)
  })

  it('「详情」进入任务详情页', async () => {
    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="task-detail-task_1"]').trigger('click')
    await flushPromises()

    expect(router.currentRoute.value.name).toBe('task-detail')
    expect(router.currentRoute.value.params.id).toBe('task_1')
  })

  it('运行记录弹窗：展示状态并可请求停止', async () => {
    listRunsMock.mockResolvedValue([
      {
        id: 'run_1',
        taskId: 'task_1',
        taskName: '订单同步',
        taskVersion: 2,
        jobId: '0123456789abcdef0123456789abcdef',
        status: 'RUNNING',
        trigger: 'SUBMIT',
        createdAt: '2026-11-24T00:00:00Z',
        startedAt: '2026-11-24T00:00:01Z',
        updatedAt: '2026-11-24T00:00:01Z',
      },
    ])
    stopRunMock.mockResolvedValue({
      id: 'run_1',
      taskId: 'task_1',
      taskName: '订单同步',
      taskVersion: 2,
      jobId: '0123456789abcdef0123456789abcdef',
      status: 'STOPPING',
      trigger: 'SUBMIT',
      createdAt: '2026-11-24T00:00:00Z',
      updatedAt: '2026-11-24T00:00:02Z',
    })
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    expect(dialog.exists()).toBe(true)
    expect(dialog.find('[data-test="run-table"]').text()).toContain('运行中')

    await dialog.find('[data-test="run-stop-run_1"]').trigger('click')
    await flushPromises()
    expect(stopRunMock).toHaveBeenCalledWith('run_1')
    expect(notifySuccessMock).toHaveBeenCalledWith(expect.stringContaining('停止'))
  })

  /**
   * B09（真实浏览器 E2E 抓到的缺陷）：弹窗里点「停止」只刷新一次，
   * 那一刻还是 STOPPING；之后平台巡检收敛成 STOPPED，界面却再也不刷新，
   * 用户看到永远"停止中"，必须手点「刷新列表」。
   *
   * 这条用例就是那次修复的回归保护：有活跃 run 时轮询，收敛后停止轮询。
   */
  it('B09：运行弹窗在存在活跃 run 时轮询刷新，状态收敛后停止轮询', async () => {
    // 轮询间隔带 ±15% 抖动（useAutoRefresh 的设计：多标签页不要同相位打后端），
    // 3s 的正常间隔实际落在 2550~3450ms。若只推进 3100ms，约 39% 的概率"还没到点"，
    // 用例就变成了概率测试（本机实测 10 次失败 4 次，CI 上同样偶发失败）。
    // 这里把抖动基准钉在 0.5（区间正中），使间隔精确为 3000ms，断言才是确定的。
    const randomSpy = vi.spyOn(Math, 'random').mockReturnValue(0.5)
    vi.useFakeTimers()
    try {
      // 显式标注类型：不标注时 status/trigger 会被推宽成 string，mock 不接受
      const running: RunView = {
        id: 'run_poll',
        taskId: 'task_1',
        taskName: '订单同步',
        taskVersion: 1,
        jobId: '0123456789abcdef0123456789abcdef',
        status: 'RUNNING',
        trigger: 'SUBMIT',
        createdAt: '2026-11-24T00:00:00Z',
        updatedAt: '2026-11-24T00:00:01Z',
      }
      listRunsMock.mockResolvedValue([running])

      const wrapper = render()
      await flushPromises()
      await openMore(wrapper, 'task_1')
      await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
      await flushPromises()

      const afterOpen = listRunsMock.mock.calls.length
      expect(afterOpen).toBeGreaterThan(0)

      // 一个轮询周期后应该自动再拉一次（用户什么都没点）
      await vi.advanceTimersByTimeAsync(3100)
      await flushPromises()
      expect(listRunsMock.mock.calls.length).toBeGreaterThan(afterOpen)

      // 状态收敛为已停止后，轮询应停止
      listRunsMock.mockResolvedValue([{ ...running, status: 'STOPPED' }])
      await vi.advanceTimersByTimeAsync(3100)
      await flushPromises()
      const afterStopped = listRunsMock.mock.calls.length

      await vi.advanceTimersByTimeAsync(9300)
      await flushPromises()
      expect(listRunsMock.mock.calls.length).toBe(afterStopped)
    } finally {
      vi.useRealTimers()
      randomSpy.mockRestore()
    }
  })


  /**
   * 2026-12-03 现场事故：源库账号缺 REPLICATION CLIENT，作业在 Flink 侧无限 RESTARTING，
   * 平台 status 把 RESTARTING 归入 RUNNING —— 页面显示"运行中"，运维完全看不出异常。
   *
   * 修复后必须同时满足两点：① 额外标出「重启中」；② 异常根因在弹窗里可见（不用登服务器翻日志）。
   */
  it('崩溃重启中：仍算运行中，但额外标出「重启中」且根因可见', async () => {
    const restarting: RunView = {
      id: 'run_restart',
      taskId: 'task_1',
      taskName: '订单同步',
      taskVersion: 1,
      jobId: '0123456789abcdef0123456789abcdef',
      status: 'RUNNING',
      flinkState: 'RESTARTING',
      trigger: 'SUBMIT',
      message: '集群侧重启中（Flink: RESTARTING）：Access denied; you need REPLICATION CLIENT',
      createdAt: '2026-12-03T09:43:06Z',
      updatedAt: '2026-12-03T09:45:00Z',
    }
    listRunsMock.mockResolvedValue([restarting])

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="run-restarting-run_restart"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('重启中')
    expect(wrapper.text()).toContain('REPLICATION CLIENT')
  })

  it('B03：保存点清单可见，占用中的禁用删除，可删除的调用删除接口', async () => {
    const free = {
      id: 1, taskId: 'task_1', runId: 'run_a', path: 'hdfs://nn:8020/flink/sp/savepoint-1',
      status: 'ACTIVE', createdAt: '2026-11-25T05:00:00Z', inUse: false,
    }
    const inUse = {
      id: 2, taskId: 'task_1', runId: 'run_b', path: 's3://bucket/flink/savepoint-2',
      status: 'ACTIVE', createdAt: '2026-11-25T06:00:00Z', inUse: true,
    }
    listRunsMock.mockResolvedValue([])
    listSavepointsMock.mockResolvedValue([free, inUse] as never)
    deleteSavepointMock.mockResolvedValue({ ...free, status: 'DELETED' } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    const block = dialog.find('[data-test="run-savepoints"]')
    expect(block.exists()).toBe(true)
    expect(block.text()).toContain('savepoint-1')
    expect(block.text()).toContain('savepoint-2')

    // 被活跃运行占用的不能删（删了下次升级可能无法回滚）
    const blocked = dialog.find('[data-test="savepoint-delete-2"]')
    expect(blocked.attributes('disabled')).toBeDefined()
    expect(dialog.find('[data-test="savepoint-delete-1"]').attributes('disabled'))
      .toBeUndefined()

    await dialog.find('[data-test="savepoint-delete-1"]').trigger('click')
    await flushPromises()
    expect(deleteSavepointMock).toHaveBeenCalledWith(1)
    expect(notifySuccessMock).toHaveBeenCalledWith(expect.stringContaining('保存点已删除'))
  })

  it('B16：容量显示内存余量，取不到时显示「未评估」而不是 0', async () => {
    listRunsMock.mockResolvedValue([])
    getCapacityMock.mockResolvedValue({
      configured: true, slotsTotal: 8, slotsAvailable: 5, slotBudget: 0,
      slotsInUse: 1, queuedRuns: 0, message: 'ok',
      cpuCores: 16, physicalMemoryMb: 32768, freeMemoryMb: 16384,
      minFreeMemoryMb: 512, memoryKnown: true,
    })

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    // 16GB 可用 / 32GB 总（只看 slot 会让人以为集群很空）
    const memory = dialog.find('[data-test="capacity-memory"]')
    expect(memory.exists()).toBe(true)
    expect(memory.text()).toContain('16')
    expect(memory.text()).toContain('32')

    // 取不到内存时：不能显示 "0 GB"，要明确说未评估
    getCapacityMock.mockResolvedValue({
      configured: true, slotsTotal: 8, slotsAvailable: 5, slotBudget: 0,
      slotsInUse: 1, queuedRuns: 0, message: 'ok（内存维度未评估：/taskmanagers 不可用）',
      cpuCores: 0, physicalMemoryMb: 0, freeMemoryMb: 0,
      minFreeMemoryMb: 512, memoryKnown: false,
    })
    const wrapper2 = render()
    await flushPromises()
    await openMore(wrapper2, 'task_1')
    await wrapper2.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog2 = wrapper2.findComponent({ name: 'TaskRunsDialog' })
    const unknown = dialog2.find('[data-test="capacity-memory-unknown"]')
    expect(unknown.exists()).toBe(true)
    expect(unknown.text()).toContain('未评估')
    expect(dialog2.find('[data-test="capacity-memory"]').exists()).toBe(false)
  })

  it('B16：排队记录显示自己的位置', async () => {
    getCapacityMock.mockResolvedValue({
      configured: true, slotsTotal: 1, slotsAvailable: 0, slotBudget: 0,
      slotsInUse: 1, queuedRuns: 1, message: 'ok',
      cpuCores: 8, physicalMemoryMb: 16384, freeMemoryMb: 8192,
      minFreeMemoryMb: 512, memoryKnown: true,
    })
    listRunsMock.mockResolvedValue([
      {
        id: 'run_q1', taskId: 'task_1', taskName: '订单同步', taskVersion: 2,
        status: 'QUEUED', trigger: 'SUBMIT', parallelism: 1, queueSeq: 7,
        message: '已排队：集群 slot 不足', createdAt: '2026-11-24T00:00:00Z',
        updatedAt: '2026-11-24T00:00:00Z',
      },
    ] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    // 用户要知道"我排第几"，而不是只看到"排队中"
    expect(dialog.find('[data-test="run-queue-seq-run_q1"]').text()).toContain('7')
  })

  it('B62：新建编排只创建 PENDING，确认后才会停止实时（两步分离）', async () => {
    listRunsMock.mockResolvedValue([
      {
        id: 'run_1', taskId: 'task_1', taskName: '订单同步', taskVersion: 2,
        jobId: '0123456789abcdef0123456789abcdef', status: 'RUNNING', trigger: 'SUBMIT',
        createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:02Z',
      },
    ])
    const pending = {
      id: 'orc_1', taskId: 'task_1', taskVersion: 2, status: 'PENDING' as const,
      message: '待确认', createdAt: '2026-11-25T00:00:00Z', updatedAt: '2026-11-25T00:00:00Z',
      active: true,
    }
    createOrchestrationMock.mockResolvedValue(pending as never)
    confirmOrchestrationMock.mockResolvedValue({ ...pending, status: 'PAUSING' } as never)
    listOrchestrationsMock.mockResolvedValue([] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    await dialog.find('[data-test="orc-new"]').trigger('click')
    await flushPromises()

    // 填表：表名/分片列/起止必须齐
    await dialog.find('[data-test="orc-table"]').setValue('orders')
    await dialog.find('[data-test="orc-end"]').setValue('1001')
    // 创建后不刷新成"已开始"——列表里会出现 PENDING
    listOrchestrationsMock.mockResolvedValue([pending] as never)
    await dialog.find('[data-test="orc-submit"]').trigger('click')
    await flushPromises()

    expect(createOrchestrationMock).toHaveBeenCalledWith('task_1', expect.objectContaining({
      tableName: 'orders', mode: 'KEY', rangeColumn: 'id', rangeStart: '1', rangeEnd: '1001',
    }))
    // 创建阶段绝不能已经去停实时
    expect(confirmOrchestrationMock).not.toHaveBeenCalled()
    expect(notifySuccessMock).toHaveBeenCalledWith(expect.stringContaining('待确认'))

    // 现在才确认（这个按钮的文案必须让人知道会停实时）
    const confirm = dialog.find('[data-test="orc-confirm"]')
    expect(confirm.text()).toContain('将停止实时同步')
    await confirm.trigger('click')
    await flushPromises()
    expect(confirmOrchestrationMock).toHaveBeenCalledWith('orc_1')
  })

  it('B62：恢复失败要显眼提示「同步未运行」并提供重试', async () => {
    listRunsMock.mockResolvedValue([])
    listOrchestrationsMock.mockResolvedValue([
      {
        id: 'orc_2', taskId: 'task_1', taskVersion: 2, status: 'FAILED_RESUME' as const,
        message: '恢复实时同步失败：Flink 集群不可达；实时同步当前**未运行**，请人工处理',
        savepointPath: 'hdfs://nn:8020/flink/sp/savepoint-1',
        createdAt: '2026-11-25T00:00:00Z', updatedAt: '2026-11-25T00:05:00Z',
        active: false,
      },
    ] as never)
    retryOrchestrationResumeMock.mockResolvedValue({ id: 'orc_2', status: 'RESUMING' } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    const failed = dialog.find('[data-test="orc-failed"]')
    expect(failed.exists()).toBe(true)
    // 不能只说"失败"，要说清同步现在什么状态
    expect(failed.text()).toContain('同步当前未运行')
    expect(failed.text()).toContain('Flink 集群不可达')

    const retry = dialog.find('[data-test="orc-retry-resume"]')
    expect(retry.exists()).toBe(true)
    await retry.trigger('click')
    await flushPromises()
    expect(retryOrchestrationResumeMock).toHaveBeenCalledWith('orc_2')
  })

  it('B62：补数失败（实时已恢复）与恢复失败要区分开，避免误判', async () => {
    listRunsMock.mockResolvedValue([])
    listOrchestrationsMock.mockResolvedValue([
      {
        id: 'orc_3', taskId: 'task_1', taskVersion: 2, status: 'FAILED_BACKFILL' as const,
        message: '补数未成功（FAILED）：分片 0 失败；已补偿恢复实时同步（run=run_x）',
        createdAt: '2026-11-25T00:00:00Z', updatedAt: '2026-11-25T00:05:00Z',
        active: false,
      },
    ] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    const failed = dialog.find('[data-test="orc-failed"]')
    expect(failed.text()).toContain('实时同步已恢复')
    // 补数失败不需要"重试恢复"（恢复已经成功过）
    expect(dialog.find('[data-test="orc-retry-resume"]').exists()).toBe(false)
  })

  it('B14：运行记录展示保存点路径，点「填入恢复」写进恢复框（不再手抄）', async () => {
    const savepoint = 'hdfs://nn:8020/flink/savepoints/savepoint-3022b9-a5a72ba11b5b'
    listRunsMock.mockResolvedValue([
      {
        id: 'run_sp',
        taskId: 'task_1',
        taskName: '订单同步',
        taskVersion: 2,
        jobId: '0123456789abcdef0123456789abcdef',
        status: 'STOPPING',
        trigger: 'SUBMIT',
        savepointPath: savepoint,
        message: `已停止，保存点：${savepoint}`,
        createdAt: '2026-11-24T00:00:00Z',
        updatedAt: '2026-11-24T00:00:02Z',
      },
    ])
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    // 路径必须可见：HDFS/S3 路径很长，靠人从 Flink 侧抄必错
    expect(dialog.find('[data-test="run-table"]').text()).toContain('savepoint-3022b9')

    await dialog.find('[data-test="run-savepoint-use-run_sp"]').trigger('click')
    await flushPromises()
    // data-test 落在 el-input 的原生 input 上，直接取 value 即可（不要再套一层 input）
    const input = dialog.find('[data-test="run-savepoint"]')
    expect((input.element as HTMLInputElement).value).toBe(savepoint)
  })

  it('补数：创建并执行，展示分片进度与写入行数', async () => {
    const job = (overrides: Record<string, unknown> = {}) => ({
      id: 'bf_1',
      taskId: 'task_1',
      taskName: '订单同步',
      taskVersion: 2,
      tableName: 'orders',
      sinkTable: 'ods.orders',
      mode: 'KEY',
      rangeColumn: 'id',
      rangeStart: '1',
      rangeEnd: '101',
      shardCount: 2,
      batchSize: 2000,
      maxAttempts: 3,
      status: 'PLANNED',
      cancelRequested: false,
      totalShards: 2,
      succeededShards: 0,
      failedShards: 0,
      rowsLoaded: 0,
      createdAt: '2026-11-24T00:00:00Z',
      updatedAt: '2026-11-24T00:00:00Z',
      ...overrides,
    })
    createBackfillMock.mockResolvedValue(job() as never)
    startBackfillMock.mockResolvedValue(job({ status: 'SUCCEEDED', succeededShards: 2, rowsLoaded: 4 }) as never)
    listShardsMock.mockResolvedValue([
      { shardIndex: 0, predicate: 'id >= 1 AND id < 51', status: 'SUCCEEDED', attempts: 1, rowsRead: 2, rowsLoaded: 2 },
      { shardIndex: 1, predicate: 'id >= 51 AND id < 101', status: 'SUCCEEDED', attempts: 1, rowsRead: 2, rowsLoaded: 2 },
    ])

    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-backfill-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'BackfillDialog' })
    expect(dialog.exists()).toBe(true)

    await dialog.find('[data-test="backfill-create"]').trigger('click')
    await flushPromises()

    expect(createBackfillMock).toHaveBeenCalledWith('task_1', expect.objectContaining({ tableName: 'orders' }))
    expect(startBackfillMock).toHaveBeenCalledWith('bf_1')
    expect(dialog.find('[data-test="backfill-status"]').text()).toContain('全部成功')
    expect(dialog.find('[data-test="backfill-shards-table"]').text()).toContain('id >= 1 AND id < 51')
  })

  it('补数：部分失败后显示重试按钮，点击只重试失败分片', async () => {
    const partial = {
      id: 'bf_2', taskId: 'task_1', taskName: '订单同步', taskVersion: 2, tableName: 'orders',
      sinkTable: 'ods.orders', mode: 'KEY', rangeColumn: 'id', rangeStart: '1', rangeEnd: '101',
      shardCount: 2, batchSize: 2000, maxAttempts: 3, status: 'PARTIAL', cancelRequested: false,
      totalShards: 2, succeededShards: 1, failedShards: 1, rowsLoaded: 2,
      message: '部分成功：成功 1 片，失败 1 片',
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listBackfillsMock.mockResolvedValue([partial] as never)
    listShardsMock.mockResolvedValue([
      { shardIndex: 0, predicate: 'id >= 1 AND id < 51', status: 'SUCCEEDED', attempts: 1, rowsRead: 2, rowsLoaded: 2 },
      { shardIndex: 1, predicate: 'id >= 51 AND id < 101', status: 'FAILED', attempts: 3, rowsRead: 0, rowsLoaded: 0, lastError: 'Stream Load 失败' },
    ])
    retryBackfillMock.mockResolvedValue({ ...partial, status: 'SUCCEEDED', succeededShards: 2, failedShards: 0, rowsLoaded: 4 } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-backfill-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'BackfillDialog' })
    expect(dialog.find('[data-test="backfill-status"]').text()).toContain('部分成功')
    expect(dialog.text()).toContain('Stream Load 失败')

    await dialog.find('[data-test="backfill-retry"]').trigger('click')
    await flushPromises()
    expect(retryBackfillMock).toHaveBeenCalledWith('bf_2')
  })


  it('排队中：显示排队状态与容量横幅，可手动重试提交', async () => {
    getCapacityMock.mockResolvedValue({
      configured: true, slotsTotal: 1, slotsAvailable: 0, slotBudget: 0,
      slotsInUse: 1, queuedRuns: 1, message: 'ok',
      // B16：容量现在也报内存/CPU；这里刻意给 memoryKnown=false（模拟取不到）
      cpuCores: 0, physicalMemoryMb: 0, freeMemoryMb: 0, minFreeMemoryMb: 512,
      memoryKnown: false,
    })
    const queued = {
      id: 'run_queued',
      taskId: 'task_1',
      taskName: '订单同步',
      taskVersion: 2,
      status: 'QUEUED' as const,
      trigger: 'SUBMIT' as const,
      parallelism: 1,
      message: '已排队：集群 slot 不足：需要 1 个，当前可用 0 个',
      createdAt: '2026-11-24T00:00:00Z',
      updatedAt: '2026-11-24T00:00:00Z',
    }
    listRunsMock.mockResolvedValue([queued] as never)
    retryQueuedMock.mockResolvedValue({ ...queued, status: 'RUNNING', jobId: 'abcdef0123456789' } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    expect(dialog.find('[data-test="run-status-run_queued"]').text()).toContain('排队中')
    // 容量横幅说明「为什么排队」
    expect(dialog.text()).toContain('集群 slot')
    expect(dialog.text()).toContain('排队中')
    expect(dialog.text()).toContain('可用 0 个')

    await dialog.find('[data-test="run-retry-run_queued"]').trigger('click')
    await flushPromises()
    expect(retryQueuedMock).toHaveBeenCalledWith('run_queued')
    expect(notifySuccessMock).toHaveBeenCalledWith(expect.stringContaining('已提交'))
  })

  it('排队重试仍无资源时给出明确提示（不谎报成功）', async () => {
    const queued = {
      id: 'run_q2', taskId: 'task_1', taskName: '订单同步', taskVersion: 2,
      status: 'QUEUED' as const, trigger: 'SUBMIT' as const, parallelism: 1,
      message: '已排队：集群 slot 不足',
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listRunsMock.mockResolvedValue([queued] as never)
    retryQueuedMock.mockResolvedValue({ ...queued, message: '仍在排队：集群 slot 不足：需要 1 个，当前可用 0 个' } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-runs-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskRunsDialog' })
    await dialog.find('[data-test="run-retry-run_q2"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).toHaveBeenCalledWith(expect.stringContaining('仍在排队'))
    expect(notifySuccessMock).not.toHaveBeenCalledWith(expect.stringContaining('已提交'))
  })


  it('server-id：编辑弹窗显示已占用数量与当前值，保存时随请求提交', async () => {
    listServerIdsMock.mockResolvedValue([
      { taskId: 'task_1', taskName: '订单同步', serverId: '5400-5404' },
      { taskId: 'task_2', taskName: '其他任务', serverId: '5410-5414' },
    ])
    const updateMock = vi.mocked(taskApi.updateTask)
    updateMock.mockResolvedValue(task({ currentVersion: 3, serverId: '5420-5424' }) as never)

    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-edit-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskEditDialog' })
    expect(dialog.text()).toContain('已占用 2 个区间')
    expect(dialog.text()).toContain('当前 5400-5404')

    // 改成新区间后保存
    const input = dialog.find('[data-test="task-server-id"]')
    await input.setValue('5420-5424')
    await dialog.find('[data-test="task-save"]').trigger('click')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledWith('task_1', expect.objectContaining({ serverId: '5420-5424' }))
  })


  it('数据核对：创建并执行后分开显示四类差异与可复现样本', async () => {
    const base = {
      id: 'rec_1', taskId: 'task_1', taskName: '订单同步', taskVersion: 2,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'SUCCEEDED', sourceRows: 3, sinkRows: 3, sourceKeys: 3, sinkKeys: 3,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: false,
      message: '未发现差异（缺失键 0，多余键 0，字段差异 0 个键）',
      maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    createReconcileMock.mockResolvedValue(base as never)
    startReconcileMock.mockResolvedValue({
      ...base, status: 'DIFF_FOUND',
      missingKeys: 1, extraKeys: 2, fieldDiffs: 3,
      message: '发现差异（缺失键 1，多余键 2，字段差异 3 个键）',
    } as never)
    listReconcileDiffsMock.mockResolvedValue([
      { id: 1, kind: 'MISSING', keyValue: '1=7', sourceValue: '7, a' },
      { id: 2, kind: 'FIELD', keyValue: '1=3', columnName: 'name', sourceValue: 'new', sinkValue: 'old' },
    ] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    expect(dialog.exists()).toBe(true)
    await dialog.find('[data-test="reconcile-create"]').trigger('click')
    await flushPromises()

    expect(createReconcileMock).toHaveBeenCalledWith('task_1', expect.objectContaining({
      tableName: 'orders',
      keyColumns: ['id'],
    }))
    expect(startReconcileMock).toHaveBeenCalledWith('rec_1')

    // 三类计数分开显示（数量一致 ≠ 内容一致）
    expect(dialog.find('[data-test="count-missing"]').text()).toBe('1')
    expect(dialog.find('[data-test="count-extra"]').text()).toBe('2')
    expect(dialog.find('[data-test="count-field"]').text()).toBe('3')
    // 差异样本能定位到键与列
    const diffsText = dialog.find('[data-test="reconcile-diffs"]').text()
    expect(diffsText).toContain('1=7')
    expect(diffsText).toContain('name')
    expect(diffsText).toContain('new')
    expect(diffsText).toContain('old')
  })


  /**
   * 2026-12-04 现场：核对弹窗把 rangeMode 写死成 TIME，用户按 id 填整数区间被
   * "开始时间格式必须是 ISO" 拦下——而后端本来就支持 KEY 模式，只是界面没暴露。
   *
   * 这条用例守住两件事：① 界面有「分片方式」可选；② 主键区间提交的是 rangeMode=KEY，
   * 整数起止原样传后端（不能再被 ISO 校验拦）。
   */
  it('数据核对：分片方式支持主键区间（整数范围），不再被时间格式拦住', async () => {
    createReconcileMock.mockResolvedValue({
      id: 'rec_key', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders', keyColumns: ['id'],
      status: 'RUNNING', sourceRows: 0, sinkRows: 0, sourceKeys: 0, sinkKeys: 0,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: false,
      message: '执行中', maxKeys: 260000, sampleLimit: 100,
      createdAt: '2026-12-04T00:00:00Z', updatedAt: '2026-12-04T00:00:00Z',
    } as never)
    startReconcileMock.mockResolvedValue({
      id: 'rec_key', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders', keyColumns: ['id'],
      status: 'SUCCEEDED', sourceRows: 3, sinkRows: 3, sourceKeys: 3, sinkKeys: 3,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: false,
      message: '未发现差异', maxKeys: 260000, sampleLimit: 100,
      createdAt: '2026-12-04T00:00:00Z', updatedAt: '2026-12-04T00:00:00Z',
    } as never)
    listReconcileDiffsMock.mockResolvedValue([] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    expect(dialog.find('[data-test="reconcile-range-mode"]').exists()).toBe(true)

    // 主键区间 + 4 分片 + 整数起止：这正是之前报 "必须是 ISO" 的输入
    // 注意：Element Plus 的 el-input 把透传属性挂在内部 <input> 上（data-test 即 input），
    // 而 el-input-number 挂在根 div 上（需要再找内层 input）。
    await dialog.find('[data-test="reconcile-range-column"]').setValue('id')
    await dialog.find('[data-test="reconcile-range-start"]').setValue('1')
    await dialog.find('[data-test="reconcile-range-end"]').setValue('100')
    await dialog.find('[data-test="reconcile-shards"] input').setValue('4')
    await flushPromises()
    await dialog.find('[data-test="reconcile-create"]').trigger('click')
    await flushPromises()

    expect(createReconcileMock).toHaveBeenCalledWith('task_1', expect.objectContaining({
      rangeMode: 'KEY',
      rangeColumn: 'id',
      rangeStart: '1',
      rangeEnd: '100',
      shards: 4,
    }))
  })

  /**
   * 现场反馈 2026-12-04：创建核对后提示"执行中"，但样式是红色错误——用户以为失败了。
   * 中间态（PENDING/RUNNING）必须走中性提示，红色只留给失败。
   */
  it('核对刚创建（执行中）用中性提示，不能弹成错误样式', async () => {
    const running = {
      id: 'rec_run', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders', keyColumns: ['id'],
      status: 'RUNNING', sourceRows: 0, sinkRows: 0, sourceKeys: 0, sinkKeys: 0,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: false,
      message: '执行中', maxKeys: 260000, sampleLimit: 100,
      createdAt: '2026-12-04T00:00:00Z', updatedAt: '2026-12-04T00:00:00Z',
    }
    createReconcileMock.mockResolvedValue(running as never)
    startReconcileMock.mockResolvedValue(running as never)
    listReconcileDiffsMock.mockResolvedValue([] as never)
    notifyInfoMock.mockClear()
    notifyErrorMock.mockClear()

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()
    await wrapper.findComponent({ name: 'ReconcileDialog' })
      .find('[data-test="reconcile-create"]').trigger('click')
    await flushPromises()

    expect(notifyInfoMock).toHaveBeenCalledWith(expect.stringContaining('执行中'))
    expect(notifyErrorMock).not.toHaveBeenCalledWith(expect.stringContaining('执行中'))
  })

  it('B20：核对发现缺失键时可一键按差异键补数，并展示覆盖说明', async () => {
    const base = {
      id: 'rec_9', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'DIFF_FOUND', sourceRows: 10, sinkRows: 9, sourceKeys: 10, sinkKeys: 9,
      missingKeys: 2, extraKeys: 0, fieldDiffs: 1, truncated: false, sequenceProtected: true,
      message: '发现差异（缺失键 2，多余键 0，字段差异 1 个键）',
      maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listReconcileMock.mockResolvedValue([base] as never)
    fromReconcileMock.mockResolvedValue({
      id: 'bf_9', status: 'SUCCEEDED', mode: 'KEYS',
      // 执行完成后 message 只剩状态，说明保留在 notes 里
      message: '全部成功：1 片',
      notes: '；已按核对差异发起补数：覆盖 3 个键',
    } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    const button = dialog.find('[data-test="reconcile-backfill"]')
    expect(button.exists()).toBe(true)
    expect(button.attributes('disabled')).toBeUndefined()

    await button.trigger('click')
    await flushPromises()

    expect(fromReconcileMock).toHaveBeenCalledWith('task_1', 'rec_9')
    const note = dialog.find('[data-test="reconcile-link-note"]')
    expect(note.exists()).toBe(true)
    expect(note.text()).toContain('覆盖 3 个键')
  })

  it('B20：只有多余键时补数按钮不可用（补数删不掉目标端多出的行）', async () => {
    listReconcileMock.mockResolvedValue([{
      id: 'rec_10', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'DIFF_FOUND', sourceRows: 9, sinkRows: 10, sourceKeys: 9, sinkKeys: 10,
      missingKeys: 0, extraKeys: 2, fieldDiffs: 0, truncated: false, sequenceProtected: true,
      message: '发现差异', maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    // 补数修不了多余键 → 禁用；而 B29 的修复入口此时才应该可用
    expect(dialog.find('[data-test="reconcile-backfill"]').attributes('disabled')).toBeDefined()
    const repairButton = dialog.find('[data-test="reconcile-repair"]')
    expect(repairButton.exists()).toBe(true)
    expect(repairButton.attributes('disabled')).toBeUndefined()
  })

  it('B29：多余键修复入口在「核对被截断 / 没有多余键」时不可用（避免只修一部分）', async () => {
    listReconcileMock.mockResolvedValue([{
      id: 'rec_11', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'DIFF_FOUND', sourceRows: 9, sinkRows: 10, sourceKeys: 9, sinkKeys: 10,
      // 截断 = 只知道一部分多余键，此时删除等于「修一部分、假装修完」
      missingKeys: 0, extraKeys: 2, fieldDiffs: 0, truncated: true, sequenceProtected: true,
      message: '发现差异（已达扫描上限）', maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const button = wrapper.findComponent({ name: 'ReconcileDialog' })
      .find('[data-test="reconcile-repair"]')
    expect(button.attributes('disabled')).toBeDefined()
  })

  it('数据核对：被截断时必须显式标注「未完整核对」，不能显示成一致', async () => {
    const truncated = {
      id: 'rec_2', taskId: 'task_1', taskName: '订单同步', taskVersion: 2,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'SUCCEEDED', sourceRows: 50000, sinkRows: 50000, sourceKeys: 50000, sinkKeys: 50000,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: true, sequenceProtected: false,
      message: '未发现差异；注意：已达到扫描上限，**未完整核对**，结论不能当作一致',
      maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    createReconcileMock.mockResolvedValue(truncated as never)
    startReconcileMock.mockResolvedValue(truncated as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    await dialog.find('[data-test="reconcile-create"]').trigger('click')
    await flushPromises()

    expect(dialog.find('[data-test="reconcile-truncated"]').exists()).toBe(true)
    expect(dialog.find('[data-test="reconcile-truncated"]').text()).toContain('未完整核对')
    expect(dialog.find('[data-test="reconcile-message"]').text()).toContain('未完整核对')
  })

  it('B21：创建核对时把分片数一起提交（默认 1 = 单片，与旧行为一致）', async () => {
    const single = {
      id: 'rec_11', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'SUCCEEDED', sourceRows: 10, sinkRows: 10, sourceKeys: 10, sinkKeys: 10,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: true,
      message: '未发现差异', maxKeys: 50000, sampleLimit: 100, shardCount: 1,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    createReconcileMock.mockResolvedValue(single as never)
    startReconcileMock.mockResolvedValue(single as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    await dialog.find('[data-test="reconcile-create"]').trigger('click')
    await flushPromises()

    // 直接读类型化参数：ReconcilePayload 没有索引签名，强转 Record 会过不了 vue-tsc
    expect(createReconcileMock.mock.calls[0][1].shards).toBe(1)
    // 单片核对不显示分片标签（避免让人误以为分了片）
    expect(dialog.find('[data-test="reconcile-shards-tag"]').exists()).toBe(false)
  })

  it('B21：分片核对失败后显示「续跑失败分片」，点击调用 retry 而不是重新开始', async () => {
    const failed = {
      id: 'rec_12', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'FAILED', sourceRows: 10, sinkRows: 10, sourceKeys: 10, sinkKeys: 10,
      missingKeys: 1, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: true,
      message: '部分分片未完成：失败 1 片…首个失败原因：源库连接中断',
      maxKeys: 500000, sampleLimit: 100, shardCount: 10,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listReconcileMock.mockResolvedValue([failed] as never)
    retryReconcileMock.mockResolvedValue({ ...failed, status: 'SUCCEEDED', shardCount: 10 } as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    // 分片数可见，且失败原因直接展示在消息里（不能只说"失败 1 片"）
    expect(dialog.find('[data-test="reconcile-shards-tag"]').text()).toContain('10')
    expect(dialog.find('[data-test="reconcile-message"]').text()).toContain('源库连接中断')

    const retryButton = dialog.find('[data-test="reconcile-retry"]')
    expect(retryButton.exists()).toBe(true)
    await retryButton.trigger('click')
    await flushPromises()

    // 续跑走 /retry（只补做失败片），不是 /start（全部重来）
    expect(retryReconcileMock).toHaveBeenCalledWith('rec_12')
    expect(startReconcileMock).not.toHaveBeenCalled()
  })

  it('B22：表结构差异单独展示，含级别/列/两侧类型', async () => {
    const job = {
      id: 'rec_13', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'DIFF_FOUND', sourceRows: 10, sinkRows: 10, sourceKeys: 10, sinkKeys: 10,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: true,
      schemaChecked: true, schemaErrors: 1, schemaWarnings: 1, shardCount: 1,
      message: '未发现差异；表结构存在差异：1 项不兼容（缺列/类型族不同）、1 项容量收窄',
      maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listReconcileMock.mockResolvedValue([job] as never)
    schemaDiffsMock.mockResolvedValue([
      {
        severity: 'ERROR', reason: 'MISSING_IN_SINK', columnName: 'name',
        sourceColumn: 'order_no', sinkColumn: 'name',
        sourceType: 'varchar(64)', message: '目标表缺少列 name（映射里引用了它），数据无法落地',
      },
      {
        severity: 'WARNING', reason: 'PRECISION_LOSS', columnName: 'amount',
        sourceColumn: 'amount', sinkColumn: 'amount',
        sourceType: 'decimal(20,4)', sinkType: 'decimal(10,2)',
        message: '目标列容量比源列窄（小数位 4 → 2）',
      },
    ] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    const block = dialog.find('[data-test="reconcile-schema-diffs"]')
    expect(block.exists()).toBe(true)
    const text = block.text()
    // 结构问题必须能定位到「哪一列、两边各是什么类型」
    expect(text).toContain('不兼容')
    expect(text).toContain('收窄')
    expect(text).toContain('varchar(64)')
    expect(text).toContain('decimal(20,4)')
    expect(text).toContain('decimal(10,2)')
    // 结构差异不能被画成数据差异
    expect(dialog.find('[data-test="count-missing"]').text()).toBe('0')
  })

  it('P4：报告要写明口径出处，任务改过之后标注「口径已变更」', async () => {
    const job = {
      id: 'rec_15', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'c_amount'],
      status: 'SUCCEEDED', sourceRows: 10, sinkRows: 10, sourceKeys: 10, sinkKeys: 10,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: true,
      schemaChecked: true, schemaErrors: 0, schemaWarnings: 0, shardCount: 1,
      // P4 新增：口径出处
      etlEnabled: true, etlRulesVersion: 3, specChecksum: 'abc123def456', rulesChanged: true,
      message: '未发现差异',
      maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listReconcileMock.mockResolvedValue([job] as never)
    schemaDiffsMock.mockResolvedValue([] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    // 规则版本要露出来：用户才知道这份结论按哪一版口径算的
    expect(dialog.find('[data-test="reconcile-etl-rules"]').text()).toContain('v3')
    // 改过配置后必须提示「旧口径」，不能让人以为"现在也一致"
    const changed = dialog.find('[data-test="reconcile-rules-changed"]')
    expect(changed.exists()).toBe(true)
    expect(changed.text()).toContain('口径已变更')
  })

  it('B22：读不到表结构时明确提示「未做检查」，不能显示成通过', async () => {
    const job = {
      id: 'rec_14', taskId: 'task_1', taskName: '订单同步', taskVersion: 1,
      tableName: 'orders', sinkTable: 'ods.orders',
      keyColumns: ['id'], comparedColumns: ['id', 'name'],
      status: 'SUCCEEDED', sourceRows: 10, sinkRows: 10, sourceKeys: 10, sinkKeys: 10,
      missingKeys: 0, extraKeys: 0, fieldDiffs: 0, truncated: false, sequenceProtected: true,
      schemaChecked: false, schemaErrors: 0, schemaWarnings: 0, shardCount: 1,
      message: '未发现差异；**未做表结构检查**（读不到源或目标的表结构）',
      maxKeys: 50000, sampleLimit: 100,
      createdAt: '2026-11-24T00:00:00Z', updatedAt: '2026-11-24T00:00:00Z',
    }
    listReconcileMock.mockResolvedValue([job] as never)
    schemaDiffsMock.mockResolvedValue([] as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-reconcile-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'ReconcileDialog' })
    expect(dialog.find('[data-test="reconcile-schema-unchecked"]').exists()).toBe(true)
    expect(dialog.find('[data-test="reconcile-schema-diffs"]').exists()).toBe(false)
    // 不能出现"检查通过"这种谎报
    expect(dialog.find('[data-test="reconcile-schema-unchecked"]').text()).toContain('未做表结构检查')
  })

  it('B07：未配置 sequence 列时，补数弹窗提示并发覆盖风险', async () => {
    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-backfill-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'BackfillDialog' })
    const warning = dialog.find('[data-test="backfill-concurrency-warning"]')
    expect(warning.exists()).toBe(true)
    expect(warning.text()).toContain('互相覆盖')
    expect(warning.text()).toContain('sequence 列')
  })

  it('B07：已配置 sequence 列时不再提示（允许并发）', async () => {
    listTasksMock.mockResolvedValue([task({ sequenceColumn: 'updated_at' })] as never)
    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-backfill-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'BackfillDialog' })
    expect(dialog.find('[data-test="backfill-concurrency-warning"]').exists()).toBe(false)
  })

  /**
   * V0.4：自动刷新失败不能把列表清空。
   *
   * <p>这是自动刷新最容易造成的"体验倒退"：原实现 `catch` 里 `tasks.value = []`，
   * 手动刷新时用户看得到错误条也算有交代；改成每 15 秒自动刷之后，
   * 网络抖一下就会让整张表瞬间变空，而且没有任何人点过按钮。
   *
   * <p>触发方式不需要假定时器：行内「更多」菜单打开会暂停自动刷新，
   * 关闭会立即补一次（`enabled` 从 false 变 true）——正好用来在测试里制造一次自动刷新。
   */
  it('V0.4：自动刷新失败时保留已有列表，不清空、不弹错误条', async () => {
    const wrapper = render()
    await flushPromises()
    const rowsBefore = wrapper.findAll('[data-test="task-table"] tbody tr').length
    expect(rowsBefore).toBeGreaterThan(0)
    expect(wrapper.text()).toContain('订单同步')

    const callsBefore = listTasksMock.mock.calls.length

    // 先暂停自动刷新（打开菜单），再让下一次自动刷新失败
    await openMore(wrapper, 'task_1')
    listTasksMock.mockRejectedValueOnce(new Error('network down'))
    // 关闭菜单 → enabled 变 true → 立即补一次，这次失败
    await openMore(wrapper, 'task_1')
    await flushPromises()

    expect(listTasksMock.mock.calls.length).toBe(callsBefore + 1)
    // 关键断言：列表还在（行数没变），也没有把失败当"加载失败"弹给用户
    expect(wrapper.findAll('[data-test="task-table"] tbody tr').length).toBe(rowsBefore)
    expect(wrapper.text()).toContain('订单同步')
    expect(wrapper.find('[data-test="task-error"]').exists()).toBe(false)
  })

  it('B05：编辑弹窗可填 sequence 列并说明乱序风险，保存时提交该字段', async () => {
    const updateMock = vi.mocked(taskApi.updateTask)
    updateMock.mockResolvedValue(task({ currentVersion: 3 }) as never)

    const wrapper = render()
    await flushPromises()
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-edit-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskEditDialog' })
    // 风险说明必须出现在界面上（不能让用户以为默认就是安全的）
    expect(dialog.text()).toContain('迟到的旧值会覆盖新值')

    await dialog.find('[data-test="task-sequence-column"]').setValue('updated_at')
    await dialog.find('[data-test="task-save"]').trigger('click')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledWith('task_1', expect.objectContaining({ sequenceColumn: 'updated_at' }))
  })

  it('checkpoint 异常的任务在名称前显示红点，正常的没有', async () => {
    listTasksMock.mockResolvedValue([
      task({ id: 'task_bad', name: '会失败的任务' }),
      task({ id: 'task_ok', name: '正常任务' }),
    ])
    // 只有 task_bad 在告警列表里
    listCheckpointAlertsMock.mockResolvedValue(['task_bad'])

    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="task-ck-alert-task_bad"]').exists(),
      '有 checkpoint 异常的任务要有红点').toBe(true)
    expect(wrapper.find('[data-test="task-ck-alert-task_ok"]').exists(),
      '正常的任务不能误标红点').toBe(false)
  })

  it('server-id：留空时不提交该字段（由后端自动分配/保持原值）', async () => {
    const createMock = vi.mocked(taskApi.createTask)
    createMock.mockResolvedValue(task({ id: 'task_new' }) as never)

    const wrapper = render()
    await flushPromises()

    await wrapper.find('[data-test="task-create"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskEditDialog' })
    await dialog.find('[data-test="task-name"]').setValue('新任务')
    // 选数据源与表（沿用前面用例的交互方式）
    const selects = dialog.findAllComponents({ name: 'ElSelect' })
    selects[0].vm.$emit('update:modelValue', 'ds_mysql')
    selects[1].vm.$emit('update:modelValue', 'ds_doris')
    await flushPromises()
    await (dialog.vm as unknown as { onTablesChange: (v: string[]) => Promise<void> })
      .onTablesChange(['demo.orders'])
    await flushPromises()

    await dialog.find('[data-test="task-save"]').trigger('click')
    await flushPromises()

    const payload = createMock.mock.calls[0][0] as unknown as Record<string, unknown>
    expect(payload.serverId).toBeUndefined()
  })

  it('删除任务需二次确认；取消则不调用删除接口', async () => {
    confirmMock.mockResolvedValue(false)
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-delete-task_1"]').trigger('click')
    await flushPromises()
    expect(deleteTaskMock).not.toHaveBeenCalled()

    confirmMock.mockResolvedValue(true)
    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-delete-task_1"]').trigger('click')
    await flushPromises()
    expect(deleteTaskMock).toHaveBeenCalledWith('task_1')
  })
})

describe('任务 → 数据浏览入口', () => {
  it('「数据」打开弹窗，列出任务的源/目标表', async () => {
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-browse-task_1"]').trigger('click')
    await flushPromises()

    const dialog = wrapper.findComponent({ name: 'TaskBrowseDialog' })
    expect(dialog.exists()).toBe(true)
    const body = dialog.text()
    expect(body).toContain('orders')
    // 源/目标两侧都要能看到是哪个数据源
    expect(body).toContain('业务库')
    expect(body).toContain('分析库')
  })

  it('点源表跳转到浏览页，并带上表名与「数据」页签', async () => {
    const wrapper = render()
    await flushPromises()

    await openMore(wrapper, 'task_1')
    await wrapper.find('[data-test="task-browse-task_1"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="task-browse-source-orders"]').trigger('click')
    await flushPromises()

    const current = router.currentRoute.value
    expect(current.name).toBe('datasource-browse')
    expect(current.params.id).toBe('ds_mysql')
    // 关键：要落到具体那张表，而不是浏览页默认的第一张
    expect(current.query).toEqual({ table: 'orders', tab: 'data' })
  })

  it('Flink SQL 功能关闭时任务类型页签不显示', async () => {
    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="task-kind-tab-flink-sql"]').exists()).toBe(false)
  })

  it('Flink SQL 功能开启时可切换页签进入任务页（不新增顶部导航）', async () => {
    getFlinkSqlCapabilitiesMock.mockResolvedValue(flinkCapabilities())
    const wrapper = render()
    await flushPromises()

    const tab = wrapper.find('[data-test="task-kind-tab-flink-sql"]')
    expect(tab.exists()).toBe(true)
    await tab.trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="flink-sql-tasks-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="flink-sql-workbench"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="task-table"]').exists()).toBe(false)
  })
})
