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
  FlinkSqlValidateResult,
} from '@/types/flinkSql'

vi.mock('@/api/flinkSql', () => ({
  getFlinkSqlCapabilities: vi.fn(),
  validateFlinkSql: vi.fn(),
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
  phase: 'R3-T01',
  types: ['INT', 'DECIMAL(p,s)', 'VARCHAR(n)'],
  functions: [],
  operators: ['=', 'AND'],
  projections: ['裸列', '列别名'],
  forbidden: ['LEFT / RIGHT / FULL / CROSS JOIN', '表达式与 WHERE（R3-T05 前暂未开放）'],
  limits: { maxSqlLength: 8000, tableCount: 2, parallelism: 1, projectionItems: 100 },
  engine: { flink: '1.20.1', flinkCdc: '3.7.0-1.20', dorisConnector: '1.20-25.1.0' },
  expressionsSupported: false,
  whereSupported: false,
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

function mountWorkbench(): VueWrapper {
  return mount(FlinkSqlWorkbench, {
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
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain(
      'LEFT / RIGHT / FULL / CROSS JOIN',
    )
    expect(wrapper.find('[data-test="flink-sql-capabilities"]').text()).toContain('1.20.1')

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
            code: 'F114',
            field: 'WHERE',
            message: '首期当前切片暂不支持 WHERE',
            suggestion: '删除 WHERE；行过滤在 R3-T05 开放',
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
    expect(problems.text()).toContain('F114')
    expect(problems.text()).toContain('WHERE')
    expect(problems.text()).toContain('建议：删除 WHERE')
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
})
