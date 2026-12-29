import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as flinkSqlApi from '@/api/flinkSql'
import * as metadataApi from '@/api/metadata'
import SqlEditor from '@/components/SqlEditor.vue'
import FlinkSqlTasksPanel from '@/components/FlinkSqlTasksPanel.vue'
import { confirmDanger, notifyError, notifySuccess } from '@/utils/feedback'
import type { DataSource } from '@/types/datasource'
import type {
  FlinkSqlCapabilities,
  FlinkSqlTask,
  FlinkSqlTaskVersion,
  FlinkSqlValidateResult,
} from '@/types/flinkSql'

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

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn(),
  readTableSchema: vi.fn(),
}))

vi.mock('@/utils/feedback', () => ({
  confirmDanger: vi.fn(),
  notifyError: vi.fn(),
  notifySuccess: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

const SQL = 'SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, o.amount, o.status\n'
  + 'FROM orders o INNER JOIN customers c ON o.customer_id = c.id'
const HISTORICAL_SQL = `${SQL}\n-- v1`

const capabilities: FlinkSqlCapabilities = {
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

const sources: DataSource[] = [
  {
    id: 'src',
    name: '业务库',
    type: 'MYSQL',
    host: 'mysql.local',
    port: 3306,
    database: 'demo',
    username: 'ark',
    status: 'UP',
    configVersion: 1,
    createdAt: '2026-12-29T00:00:00Z',
    updatedAt: '2026-12-29T00:00:00Z',
    secretConfigured: true,
  },
  {
    id: 'sink',
    name: '分析库',
    type: 'DORIS',
    host: 'doris.local',
    port: 9030,
    httpPort: 8030,
    database: 'demo',
    username: 'ark',
    status: 'UP',
    configVersion: 1,
    createdAt: '2026-12-29T00:00:00Z',
    updatedAt: '2026-12-29T00:00:00Z',
    secretConfigured: true,
  },
]

const previewSql =
  "CREATE TABLE `dataark_src_left` (`id` INT NOT NULL) WITH ('connector' = 'mysql-cdc', 'password' = '******');\n"
  + 'INSERT INTO `dataark_sink` SELECT `o`.`id` AS `order_id`;'

const validateResult: FlinkSqlValidateResult = {
  status: 'PASSED',
  stages: [
    { name: 'static', executed: true, passed: true, detail: '静态校验通过' },
    { name: 'l4', executed: true, passed: true, detail: 'L4 离线编译通过' },
  ],
  problems: [],
  capabilities,
  previewSql,
  l4: { available: true, compiled: true, detail: '' },
}

function task(overrides: Partial<FlinkSqlTask> = {}): FlinkSqlTask {
  const base: FlinkSqlTask = {
    id: 'fsql_1',
    name: '订单宽表',
    description: '已保存任务',
    sourceDatasourceId: 'src',
    sinkDatasourceId: 'sink',
    currentVersion: 2,
    leftServerId: '15400-15404',
    rightServerId: '15405-15409',
    createdBy: 'tester',
    createdAt: '2026-12-29T00:00:00Z',
    updatedAt: '2026-12-29T01:00:00Z',
    latestChecksum: 'a'.repeat(64),
    currentVersionCreatedAt: '2026-12-29T01:00:00Z',
    currentVersionCreatedBy: 'tester',
    spec: {
      rulesVersion: 1,
      sourceDatasourceId: 'src',
      sinkDatasourceId: 'sink',
      sourceDatabase: 'demo',
      sinkDatabase: 'demo',
      leftTable: 'orders',
      rightTable: 'customers',
      sinkTable: 'order_wide',
      leftServerId: '15400-15404',
      rightServerId: '15405-15409',
      labelPrefix: 'dataark-fsql-1-v2',
      sqlText: SQL,
      queryModel: {
        left: { database: 'demo', table: 'orders', alias: 'o' },
        right: { database: 'demo', table: 'customers', alias: 'c' },
        joinConditions: [{ leftColumn: 'customer_id', rightColumn: 'id' }],
        projections: [{ sourceAlias: 'o', sourceColumn: 'id', targetColumn: 'order_id' }],
      },
      previewSql,
      leftFingerprint: 'b'.repeat(64),
      rightFingerprint: 'c'.repeat(64),
      targetFingerprint: 'd'.repeat(64),
    },
  }
  return { ...base, ...overrides }
}

function version(versionNumber: number): FlinkSqlTaskVersion {
  const base = task()
  return {
    version: versionNumber,
    checksum: (versionNumber === 1 ? 'e' : 'f').repeat(64),
    createdAt: `2026-12-29T0${versionNumber}:00:00Z`,
    createdBy: 'tester',
    sqlPreviewMasked: previewSql,
    spec: {
      ...base.spec,
      sqlText: versionNumber === 1 ? HISTORICAL_SQL : SQL,
      labelPrefix: `dataark-fsql-1-v${versionNumber}`,
    },
  }
}

const getCapabilitiesMock = vi.mocked(flinkSqlApi.getFlinkSqlCapabilities)
const validateMock = vi.mocked(flinkSqlApi.validateFlinkSql)
const createMock = vi.mocked(flinkSqlApi.createFlinkSqlTask)
const listTasksMock = vi.mocked(flinkSqlApi.listFlinkSqlTasks)
const getTaskMock = vi.mocked(flinkSqlApi.getFlinkSqlTask)
const updateMock = vi.mocked(flinkSqlApi.updateFlinkSqlTask)
const deleteMock = vi.mocked(flinkSqlApi.deleteFlinkSqlTask)
const listVersionsMock = vi.mocked(flinkSqlApi.listFlinkSqlTaskVersions)
const getVersionMock = vi.mocked(flinkSqlApi.getFlinkSqlTaskVersion)
const listRunsMock = vi.mocked(flinkSqlApi.listFlinkSqlRuns)
const listTablesMock = vi.mocked(metadataApi.listTables)
const readSchemaMock = vi.mocked(metadataApi.readTableSchema)
const confirmMock = vi.mocked(confirmDanger)
const notifySuccessMock = vi.mocked(notifySuccess)
const notifyErrorMock = vi.mocked(notifyError)

function mountPanel(): VueWrapper {
  return mount(FlinkSqlTasksPanel, {
    props: { datasources: sources },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

async function choose(wrapper: VueWrapper, dataTest: string, value: string) {
  const select = wrapper.findComponent(`[data-test="${dataTest}"]`)
  expect(select.exists(), `select ${dataTest} should exist`).toBe(true)
  ;(select as VueWrapper).vm.$emit('update:modelValue', value)
  await flushPromises()
}

async function setText(wrapper: VueWrapper, dataTest: string, value: string) {
  // Element Plus 的 ElInput 把 $attrs 透传到内部 input/textarea，data-test 不在组件根节点上。
  const field = wrapper.find(`input[data-test="${dataTest}"], textarea[data-test="${dataTest}"]`)
  expect(field.exists(), `field ${dataTest} should exist`).toBe(true)
  await field.setValue(value)
  await flushPromises()
}

function propValue(wrapper: VueWrapper, dataTest: string): unknown {
  const component = wrapper.findComponent(`[data-test="${dataTest}"]`) as unknown as {
    props: (key: string) => unknown
  }
  return component.props('modelValue')
}

async function fillWorkbench(wrapper: VueWrapper, name: string, sql = SQL) {
  await choose(wrapper, 'flink-sql-source', 'src')
  await choose(wrapper, 'flink-sql-left-table', 'orders')
  await choose(wrapper, 'flink-sql-right-table', 'customers')
  await choose(wrapper, 'flink-sql-sink', 'sink')
  await choose(wrapper, 'flink-sql-sink-table', 'order_wide')
  await setText(wrapper, 'flink-sql-name', name)
  wrapper.findComponent(SqlEditor).vm.$emit('update:modelValue', sql)
  await flushPromises()
}

beforeEach(() => {
  vi.clearAllMocks()
  getCapabilitiesMock.mockResolvedValue(capabilities)
  validateMock.mockResolvedValue(validateResult)
  createMock.mockResolvedValue(task({ id: 'fsql_new', name: '新建任务', currentVersion: 1 }))
  listTasksMock.mockResolvedValue([task()])
  getTaskMock.mockResolvedValue(task())
  updateMock.mockResolvedValue(task({ currentVersion: 3 }))
  deleteMock.mockResolvedValue(undefined)
  listVersionsMock.mockResolvedValue([version(2), version(1)])
  getVersionMock.mockResolvedValue(version(1))
  listRunsMock.mockResolvedValue([])
  listTablesMock.mockImplementation(async (datasourceId: string) =>
    datasourceId === 'src'
      ? [{ name: 'orders' }, { name: 'customers' }]
      : [{ name: 'order_wide' }],
  )
  readSchemaMock.mockImplementation(async (_datasourceId: string, table: string) => ({
    database: 'demo',
    table,
    tableType: 'BASE TABLE',
    columns: [
      { name: 'id', dataType: 'int', nullable: false, columnKey: 'PRI', comment: '', position: 1 },
      { name: 'customer_id', dataType: 'int', nullable: false, columnKey: '', comment: '', position: 2 },
    ],
    indexes: [],
    truncated: false,
  }))
  confirmMock.mockResolvedValue(true)
})

describe('FlinkSqlTasksPanel', () => {
  it('渲染任务列表：名称、目标表、当前版本', async () => {
    const wrapper = mountPanel()
    await flushPromises()

    expect(listTasksMock).toHaveBeenCalledTimes(1)
    const table = wrapper.find('[data-test="flink-sql-task-table"]')
    expect(table.exists()).toBe(true)
    expect(table.text()).toContain('订单宽表')
    expect(table.text()).toContain('demo.order_wide')
    expect(table.text()).toContain('v2')
    expect(wrapper.find('[data-test="flink-sql-task-count"]').text()).toContain('1')
    wrapper.unmount()
  })

  it('新建任务：只有 PASSED 后可保存，成功后刷新列表并关闭编辑器', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-task-new"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="flink-sql-workbench"]').exists()).toBe(true)

    await fillWorkbench(wrapper, '新建任务')
    expect(wrapper.find('[data-test="flink-sql-save"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-save"]').trigger('click')
    await flushPromises()

    expect(createMock).toHaveBeenCalledTimes(1)
    expect(createMock.mock.calls[0][0]).toMatchObject({
      name: '新建任务',
      sourceDatasourceId: 'src',
      leftTable: 'orders',
      rightTable: 'customers',
      sinkDatasourceId: 'sink',
      sinkTable: 'order_wide',
      sqlText: SQL,
    })
    expect(updateMock).not.toHaveBeenCalled()
    expect(notifySuccessMock).toHaveBeenCalled()
    expect(listTasksMock).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="flink-sql-workbench"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('编辑已有任务：回填当前版本；保存走 PUT 生成新版本', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-edit-fsql_1"]').trigger('click')
    await flushPromises()

    expect(wrapper.findComponent(SqlEditor).props('modelValue')).toBe(SQL)
    expect(propValue(wrapper, 'flink-sql-left-table')).toBe('orders')
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-save"]').trigger('click')
    await flushPromises()

    expect(createMock).not.toHaveBeenCalled()
    expect(updateMock).toHaveBeenCalledWith(
      'fsql_1',
      expect.objectContaining({
        name: '订单宽表',
        leftTable: 'orders',
        rightTable: 'customers',
        sqlText: SQL,
      }),
    )
    expect(listTasksMock).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('详情使用接口读取当前版本，并展示 SQL 原文/脱敏预览/规范化模型/结构指纹', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-detail-fsql_1"]').trigger('click')
    await flushPromises()

    expect(getTaskMock).toHaveBeenCalledWith('fsql_1')
    expect(wrapper.find('[data-test="flink-sql-snapshot-sql"]').text()).toContain('INNER JOIN')
    expect(wrapper.find('[data-test="flink-sql-snapshot-preview"]').text()).toContain("'password' = '******'")
    expect(wrapper.find('[data-test="flink-sql-snapshot-model"]').text()).toContain('o.customer_id = c.id')
    expect(wrapper.find('[data-test="flink-sql-snapshot-fingerprints"]').text()).toContain('b'.repeat(64))
    wrapper.unmount()
  })

  it('详情展示表达式投影与 WHERE，不把表达式投影渲染成 null.null', async () => {
    getTaskMock.mockResolvedValue(task({
      spec: {
        ...task().spec,
        queryModel: {
          left: { database: 'demo', table: 'orders', alias: 'o' },
          right: { database: 'demo', table: 'customers', alias: 'c' },
          joinConditions: [{ leftColumn: 'customer_id', rightColumn: 'id' }],
          projections: [
            {
              sourceAlias: null,
              sourceColumn: null,
              targetColumn: 'amount',
              expression: {
                kind: 'CAST',
                left: {
                  kind: 'BINARY',
                  binaryOp: 'MULTIPLY',
                  left: { kind: 'COLUMN', alias: 'o', column: 'amount' },
                  right: { kind: 'LITERAL', literalKind: 'NUMBER', literalValue: '2' },
                },
                castType: { kind: 'DECIMAL', precision: 12, scale: 2, length: 0 },
              },
            },
            { sourceAlias: 'o', sourceColumn: 'id', targetColumn: 'order_id' },
          ],
          where: {
            kind: 'BINARY',
            binaryOp: 'NE',
            left: { kind: 'COLUMN', alias: 'o', column: 'status' },
            right: { kind: 'LITERAL', literalKind: 'STRING', literalValue: 'VOID' },
          },
        },
      },
    }))
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-detail-fsql_1"]').trigger('click')
    await flushPromises()

    const model = wrapper.find('[data-test="flink-sql-snapshot-model"]')
    expect(model.text()).toContain('CAST((`o`.`amount` * 2) AS DECIMAL(12,2))')
    expect(model.text()).toContain('o.id → order_id')
    expect(model.text()).not.toContain('null.null')
    expect(wrapper.find('[data-test="flink-sql-snapshot-where"]').text()).toContain(
      "(`o`.`status` <> 'VOID')",
    )
    wrapper.unmount()
  })

  it('运行入口：打开独立运行记录弹窗并读取该任务运行列表', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-runs-fsql_1"]').trigger('click')
    await flushPromises()

    expect(listRunsMock).toHaveBeenCalledWith('fsql_1')
    expect(wrapper.find('[data-test="flink-sql-runs-dialog"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="flink-sql-runs-table"]').text()).toContain('暂无运行记录')
    wrapper.unmount()
  })

  it('版本历史：查看历史版本快照；重开历史版本后保存生成新版本', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-versions-fsql_1"]').trigger('click')
    await flushPromises()

    expect(listVersionsMock).toHaveBeenCalledWith('fsql_1')
    const versionsTable = wrapper.find('[data-test="flink-sql-versions-table"]')
    expect(versionsTable.text()).toContain('v1')
    expect(versionsTable.text()).toContain('v2')

    await wrapper.find('[data-test="flink-sql-version-view-1"]').trigger('click')
    await flushPromises()
    expect(getVersionMock).toHaveBeenCalledWith('fsql_1', 1)
    expect(wrapper.find('[data-test="flink-sql-version-detail"]').text()).toContain('-- v1')

    await wrapper.find('[data-test="flink-sql-version-reopen-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="flink-sql-reopen-notice"]').text()).toContain('v1')
    expect(wrapper.findComponent(SqlEditor).props('modelValue')).toBe(HISTORICAL_SQL)
    expect(wrapper.find('[data-test="flink-sql-name"]').exists()).toBe(true)

    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-save"]').trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenCalledWith(
      'fsql_1',
      expect.objectContaining({ name: '订单宽表', sqlText: HISTORICAL_SQL }),
    )
    wrapper.unmount()
  })

  it('删除：确认后调用删除接口、提示成功并刷新列表', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-delete-fsql_1"]').trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalled()
    expect(deleteMock).toHaveBeenCalledWith('fsql_1')
    expect(notifySuccessMock).toHaveBeenCalled()
    expect(listTasksMock).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('删除失败（如活跃运行）展示后端原因，不误报成功', async () => {
    deleteMock.mockRejectedValue(new Error('Flink SQL 任务「订单宽表」存在活跃运行，不能删除；请先停止运行'))
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-delete-fsql_1"]').trigger('click')
    await flushPromises()

    expect(notifyErrorMock).toHaveBeenCalledWith(
      expect.stringContaining('存在活跃运行'),
    )
    expect(notifySuccessMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
