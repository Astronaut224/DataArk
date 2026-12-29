import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as flinkSqlApi from '@/api/flinkSql'
import * as metadataApi from '@/api/metadata'
import SqlEditor from '@/components/SqlEditor.vue'
import FlinkSqlWorkbench from '@/components/FlinkSqlWorkbench.vue'
import type { DataSource } from '@/types/datasource'
import type {
  FlinkSqlCapabilities,
  FlinkSqlTask,
  FlinkSqlValidateResult,
} from '@/types/flinkSql'

vi.mock('@/api/flinkSql', () => ({
  getFlinkSqlCapabilities: vi.fn(),
  validateFlinkSql: vi.fn(),
  createFlinkSqlTask: vi.fn(),
  updateFlinkSqlTask: vi.fn(),
  isFlinkSqlDisabled: vi.fn(() => false),
}))

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn(),
  readTableSchema: vi.fn(),
}))

vi.mock('@/utils/feedback', () => ({
  notifyError: vi.fn(),
  notifySuccess: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

const SQL = 'SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, o.amount, o.status\n'
  + 'FROM orders o INNER JOIN customers c ON o.customer_id = c.id'

const capabilities: FlinkSqlCapabilities = {
  phase: 'R3-T05',
  types: ['INT', 'BIGINT', 'DECIMAL(p,s)', 'VARCHAR(n)'],
  functions: [],
  operators: ['+', '-', '*', '/', '=', '<>', '!=', '<', '<=', '>', '>=', 'AND', 'OR', 'NOT',
    'IS NULL', 'IS NOT NULL', 'CASE WHEN', 'CAST'],
  projections: ['裸列', '列别名', '算术 + - * /', 'CASE WHEN ... THEN ... ELSE ... END', 'CAST(expr AS <type>)'],
  forbidden: ['LEFT / RIGHT / FULL / CROSS JOIN', '子查询、派生表、CTE（WITH）'],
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

const getCapabilitiesMock = vi.mocked(flinkSqlApi.getFlinkSqlCapabilities)
const validateMock = vi.mocked(flinkSqlApi.validateFlinkSql)
const createMock = vi.mocked(flinkSqlApi.createFlinkSqlTask)
const updateMock = vi.mocked(flinkSqlApi.updateFlinkSqlTask)
const listTablesMock = vi.mocked(metadataApi.listTables)
const readSchemaMock = vi.mocked(metadataApi.readTableSchema)

function result(overrides: Partial<FlinkSqlValidateResult> = {}): FlinkSqlValidateResult {
  return {
    status: 'PASSED',
    stages: [
      { name: 'static', executed: true, passed: true, detail: '静态校验通过' },
      { name: 'l4', executed: true, passed: true, detail: 'L4 离线编译通过' },
    ],
    problems: [],
    capabilities,
    previewSql:
      "CREATE TABLE `dataark_src_left` (`id` INT NOT NULL) WITH ('connector' = 'mysql-cdc', 'password' = '******');\n"
      + "CREATE TABLE `dataark_sink` (`order_id` INT NOT NULL) WITH ('connector' = 'doris', 'password' = '******', 'sink.enable-delete' = 'true');\n"
      + 'INSERT INTO `dataark_sink` SELECT `o`.`id` AS `order_id` FROM `dataark_src_left` AS `o`;',
    l4: { available: true, compiled: true, detail: '' },
    ...overrides,
  }
}

function task(overrides: Partial<FlinkSqlTask> = {}): FlinkSqlTask {
  const base: FlinkSqlTask = {
    id: 'fsql_1',
    name: '订单宽表',
    description: '已保存任务',
    sourceDatasourceId: 'src',
    sinkDatasourceId: 'sink',
    currentVersion: 1,
    leftServerId: '15400-15404',
    rightServerId: '15405-15409',
    createdBy: 'tester',
    createdAt: '2026-12-29T00:00:00Z',
    updatedAt: '2026-12-29T00:00:00Z',
    latestChecksum: 'a'.repeat(64),
    currentVersionCreatedAt: '2026-12-29T00:00:00Z',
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
      labelPrefix: 'dataark-fsql-1-v1',
      sqlText: SQL,
      queryModel: {
        left: { database: 'demo', table: 'orders', alias: 'o' },
        right: { database: 'demo', table: 'customers', alias: 'c' },
        joinConditions: [{ leftColumn: 'customer_id', rightColumn: 'id' }],
        projections: [
          { sourceAlias: 'o', sourceColumn: 'id', targetColumn: 'order_id' },
        ],
      },
      previewSql: result().previewSql ?? '',
      leftFingerprint: 'b'.repeat(64),
      rightFingerprint: 'c'.repeat(64),
      targetFingerprint: 'd'.repeat(64),
    },
  }
  return { ...base, ...overrides }
}

function mountWorkbench(
  savedTask: FlinkSqlTask | null = null,
  sourceVersion: number | null = null,
): VueWrapper {
  return mount(FlinkSqlWorkbench, {
    props: { datasources: sources, task: savedTask, sourceVersion },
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

async function fillForm(wrapper: VueWrapper) {
  await choose(wrapper, 'flink-sql-source', 'src')
  await choose(wrapper, 'flink-sql-left-table', 'orders')
  await choose(wrapper, 'flink-sql-right-table', 'customers')
  await choose(wrapper, 'flink-sql-sink', 'sink')
  await choose(wrapper, 'flink-sql-sink-table', 'order_wide')
  wrapper.findComponent(SqlEditor).vm.$emit('update:modelValue', SQL)
  await flushPromises()
}

describe('FlinkSqlWorkbench', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    getCapabilitiesMock.mockResolvedValue(capabilities)
    validateMock.mockResolvedValue(result())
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
  })

  it('展示服务端能力清单/禁止项；校验只发草稿载荷并展示脱敏预览', async () => {
    const wrapper = mountWorkbench()
    await flushPromises()

    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain('INT')
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain('BIGINT')
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain('CAST')
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain('CASE WHEN')
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain(
      'LEFT / RIGHT / FULL / CROSS JOIN',
    )
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain('1.20.1')
    expect(wrapper.find('[data-test="flink-sql-expression-scope"]').text()).toContain(
      '表达式与 WHERE 已开放',
    )
    expect(wrapper.find('[data-test="flink-sql-hint"]').text()).toContain(
      '受控 SELECT 支持直通列/列别名、受限投影表达式与可选 WHERE',
    )

    await fillForm(wrapper)
    expect(wrapper.findComponent(SqlEditor).exists()).toBe(true)
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()

    expect(validateMock).toHaveBeenCalledTimes(1)
    expect(validateMock.mock.calls[0][0]).toEqual({
      sourceDatasourceId: 'src',
      leftTable: 'orders',
      rightTable: 'customers',
      sinkDatasourceId: 'sink',
      sinkTable: 'order_wide',
      sqlText: SQL,
    })
    expect(wrapper.find('[data-test="flink-sql-status"]').text()).toBe('通过')
    expect(wrapper.find('[data-test="flink-sql-result"]').text()).toContain('静态校验')
    expect(wrapper.find('[data-test="flink-sql-result"]').text()).toContain('L4 离线编译')
    expect(wrapper.find('[data-test="flink-sql-preview"]').text()).toContain("'password' = '******'")
    expect(wrapper.find('[data-test="flink-sql-preview"]').text()).toContain(
      "'sink.enable-delete' = 'true'",
    )
    wrapper.unmount()
  })

  it('FAILED 时展示问题码/字段/建议，且不展示预览', async () => {
    validateMock.mockResolvedValue(
      result({
        status: 'FAILED',
        stages: [
          { name: 'static', executed: true, passed: false, detail: '静态校验未通过' },
          { name: 'l4', executed: false, passed: false, detail: '已跳过 L4' },
        ],
        problems: [
          {
            code: 'F119',
            field: 'WHERE',
            message: 'WHERE 必须是布尔表达式，当前类型为 DECIMAL(10,2)',
            suggestion: '使用比较/IS NULL/逻辑组合；不能直接放数值或字符串列',
            position: 120,
          },
        ],
        previewSql: null,
        l4: { available: false, compiled: false, detail: '未执行' },
      }),
    )
    const wrapper = mountWorkbench()
    await flushPromises()
    await fillForm(wrapper)
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="flink-sql-status"]').text()).toBe('未通过')
    const problems = wrapper.find('[data-test="flink-sql-problems"]')
    expect(problems.text()).toContain('F119')
    expect(problems.text()).toContain('WHERE')
    expect(problems.text()).toContain('建议：使用比较/IS NULL/逻辑组合')
    expect(wrapper.find('[data-test="flink-sql-preview"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it.each([
    ['L4_UNAVAILABLE', 'L4 不可用 · 未验证', 'L4 离线编译不可用'],
    ['UNVERIFIED', '未验证', '必需元数据或校验输入不可用'],
  ] as const)('%s 不会被显示为通过', async (status, label, warning) => {
    validateMock.mockResolvedValue(
      result({
        status,
        stages: [
          {
            name: 'static',
            executed: status === 'L4_UNAVAILABLE',
            passed: status === 'L4_UNAVAILABLE',
            detail: status === 'L4_UNAVAILABLE' ? '静态校验通过' : '元数据不完整',
          },
          {
            name: 'l4',
            executed: status === 'L4_UNAVAILABLE',
            passed: false,
            detail: status === 'L4_UNAVAILABLE' ? 'L4 依赖不可用，未验证' : '已跳过 L4',
          },
        ],
        problems: [
          {
            code: status === 'L4_UNAVAILABLE' ? 'F170' : 'F160',
            field: status === 'L4_UNAVAILABLE' ? 'l4' : 'leftTable',
            message: '未验证原因',
            suggestion: '先解决依赖/元数据',
          },
        ],
        previewSql: status === 'L4_UNAVAILABLE' ? result().previewSql : null,
        l4: {
          available: status === 'L4_UNAVAILABLE',
          compiled: false,
          detail: status === 'L4_UNAVAILABLE' ? '测试环境缺少 Flink' : '未执行',
        },
      }),
    )
    const wrapper = mountWorkbench()
    await flushPromises()
    await fillForm(wrapper)
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="flink-sql-status"]').text()).toBe(label)
    expect(wrapper.find('[data-test="flink-sql-unverified"]').text()).toContain(warning)
    wrapper.unmount()
  })

  it('保存按钮仅在 PASSED 后可点击；只提交用户输入，不提交派生字段/校验结论', async () => {
    createMock.mockResolvedValue(task({ currentVersion: 1 }))
    const wrapper = mountWorkbench()
    await flushPromises()

    const save = wrapper.find('[data-test="flink-sql-save"]')
    expect(save.attributes('disabled')).toBeDefined()
    await fillForm(wrapper)
    await setText(wrapper, 'flink-sql-name', '新建订单宽表')
    await setText(wrapper, 'flink-sql-description', 'R3-T02 测试')
    expect(save.attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    expect(save.attributes('disabled')).toBeUndefined()

    await save.trigger('click')
    await flushPromises()
    expect(createMock).toHaveBeenCalledTimes(1)
    const payload = createMock.mock.calls[0][0]
    expect(payload).toEqual({
      name: '新建订单宽表',
      description: 'R3-T02 测试',
      sourceDatasourceId: 'src',
      leftTable: 'orders',
      rightTable: 'customers',
      sinkDatasourceId: 'sink',
      sinkTable: 'order_wide',
      sqlText: SQL,
    })
    expect(payload).not.toHaveProperty('spec')
    expect(payload).not.toHaveProperty('status')
    expect(payload).not.toHaveProperty('leftServerId')
    expect(wrapper.emitted('saved')?.[0][0]).toEqual(task({ currentVersion: 1 }))
    wrapper.unmount()
  })

  it('编辑已有任务：预填不被 watcher 清空，保存走 PUT 生成新版本', async () => {
    const existing = task({ name: '已有订单宽表' })
    const updated = task({ name: '已有订单宽表', currentVersion: 2 })
    updateMock.mockResolvedValue(updated)
    const wrapper = mountWorkbench(existing)
    await flushPromises()

    expect(wrapper.findComponent(SqlEditor).props('modelValue')).toBe(SQL)
    expect(propValue(wrapper, 'flink-sql-left-table')).toBe('orders')
    expect(propValue(wrapper, 'flink-sql-right-table')).toBe('customers')
    expect(propValue(wrapper, 'flink-sql-sink-table')).toBe('order_wide')

    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-save"]').trigger('click')
    await flushPromises()

    expect(createMock).not.toHaveBeenCalled()
    expect(updateMock).toHaveBeenCalledTimes(1)
    expect(updateMock.mock.calls[0][0]).toBe('fsql_1')
    expect(updateMock.mock.calls[0][1]).toMatchObject({
      name: '已有订单宽表',
      leftTable: 'orders',
      rightTable: 'customers',
      sinkTable: 'order_wide',
      sqlText: SQL,
    })
    expect(wrapper.emitted('saved')?.[0][0]).toEqual(updated)
    wrapper.unmount()
  })

  it('从历史版本重开：显示来源提示，保存仍走当前任务的 PUT', async () => {
    const historicalSql = `${SQL}\n-- v1`
    const reopens = task({ currentVersion: 3 })
    reopens.spec.sqlText = historicalSql
    const updated = task({ name: '订单宽表', currentVersion: 4 })
    updateMock.mockResolvedValue(updated)
    const wrapper = mountWorkbench(reopens, 1)
    await flushPromises()

    expect(wrapper.find('[data-test="flink-sql-reopen-notice"]').text()).toContain('v1')
    expect(wrapper.findComponent(SqlEditor).props('modelValue')).toBe(historicalSql)
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-save"]').trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenCalledWith(
      'fsql_1',
      expect.objectContaining({ sqlText: historicalSql }),
    )
    expect(createMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('保存冲突时展示后端原因（含冲突任务）且不发出 saved 事件', async () => {
    updateMock.mockRejectedValue(
      new Error('目标表 demo.order_wide 已被其它任务占用：存量 CDC 任务(task_cdc)；首期目标表独占'),
    )
    const wrapper = mountWorkbench(task())
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-validate"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-test="flink-sql-save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="flink-sql-save-error"]').text()).toContain('存量 CDC 任务')
    expect(wrapper.emitted('saved')).toBeUndefined()
    wrapper.unmount()
  })
})
