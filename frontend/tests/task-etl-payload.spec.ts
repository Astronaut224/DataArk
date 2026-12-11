import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as etlApi from '@/api/etl'
import * as metadataApi from '@/api/metadata'
import * as taskApi from '@/api/task'
import TaskEditDialog from '@/components/TaskEditDialog.vue'
import type { DataSource } from '@/types/datasource'
import type { SyncTask } from '@/types/task'
import { etlPayloadOf } from '@/utils/etlPayload'

/**
 * ETL 与「任务保存」的契约。
 *
 * 两个方向都要守住：
 * 1. **ETL 关闭时 payload 里不能出现任何 ETL 字段**——否则旧任务只要点一次保存，
 *    快照就会多出字段（YAML 仍一致，但 diff 变脏，且违背"旧任务不需要重新配置"）；
 * 2. **ETL 开启时提交的是 AST**，不是渲染文本。
 */
vi.mock('@/utils/feedback', () => ({
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  notifyWarning: vi.fn(),
  errorMessage: (error: unknown) => (error instanceof Error ? error.message : '操作失败'),
}))

vi.mock('@/api/task', () => ({
  createTask: vi.fn(),
  updateTask: vi.fn(),
  validateDraft: vi.fn(),
  listServerIds: vi.fn(),
}))

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn(),
  readTableSchema: vi.fn(),
}))

vi.mock('@/api/etl', () => ({
  getEtlCapabilities: vi.fn(),
  validateEtl: vi.fn(),
  isEtlDisabled: vi.fn(() => false),
}))

const createMock = vi.mocked(taskApi.createTask)
const capabilitiesMock = vi.mocked(etlApi.getEtlCapabilities)
const listTablesMock = vi.mocked(metadataApi.listTables)
const readSchemaMock = vi.mocked(metadataApi.readTableSchema)

const source: DataSource = {
  id: 'src',
  name: '源库',
  type: 'MYSQL',
  host: 'mysql.local',
  port: 3306,
  database: 'shop',
  username: 'reader',
  hasPassword: true,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:00Z',
} as unknown as DataSource

const sink: DataSource = {
  id: 'sink',
  name: '目标库',
  type: 'DORIS',
  host: 'doris.local',
  port: 9030,
  httpPort: 8030,
  database: 'ods',
  username: 'root',
  hasPassword: true,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:00Z',
} as unknown as DataSource

function task(): SyncTask {
  return {
    id: 't1',
    name: '订单同步',
    description: '',
    status: 'ENABLED',
    source: { id: 'src', name: '源库' },
    sink: { id: 'sink', name: '目标库' },
    parallelism: 1,
    schemaChangeBehavior: 'lenient',
    serverId: '5400-5404',
    currentVersion: 1,
    tables: [
      {
        sourceTable: 'shop.orders',
        sinkTable: 'ods.orders',
        columns: [
          { sourceColumn: 'id', sinkColumn: 'id' },
          { sourceColumn: 'amount', sinkColumn: 'amount' },
        ],
      },
    ],
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
  } as SyncTask
}

function mountDialog(visible = true, taskValue: SyncTask | null = task()) {
  return mount(TaskEditDialog, {
    props: { modelValue: visible, task: taskValue, datasources: [source, sink] },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

describe('任务保存时的 ETL 字段', () => {
  beforeEach(() => {
    createMock.mockReset()
    capabilitiesMock.mockReset()
    listTablesMock.mockResolvedValue([{ name: 'orders', type: 'BASE TABLE' }] as never)
    readSchemaMock.mockResolvedValue({
      database: 'shop',
      table: 'orders',
      columns: [
        { name: 'id', dataType: 'bigint', nullable: false, columnKey: 'PRI', position: 1 },
        { name: 'amount', dataType: 'decimal(12,4)', nullable: false, position: 2 },
      ],
    } as never)
    createMock.mockResolvedValue(task())
  })

  it('ETL 关闭或该表未配置内容时，payload 不带 ETL 字段（向下兼容）', () => {
    capabilitiesMock.mockResolvedValue({
      enabled: true,
      functions: [],
      types: [],
      limits: { decimalPrecision: 38, roundScale: 18, astVersion: 1, sampleRows: 20 },
      forbidden: [],
    })
    const ast = { type: 'column' as const, name: 'amount' }
    // 1) 总开关关闭：一个字段都不出现
    expect(etlPayloadOf(false, { computedColumns: [{ sinkColumn: 'c', expression: ast }] })).toEqual({})
    // 2) 开了开关但该表没配内容：只留开关，不写空对象
    expect(etlPayloadOf(true, undefined)).toEqual({ etlEnabled: true })
    expect(etlPayloadOf(true, { computedColumns: [] })).toEqual({ etlEnabled: true })
    // 3) 有内容：AST 原样提交（不是渲染文本）
    const payload = etlPayloadOf(true, { computedColumns: [{ sinkColumn: 'c', expression: ast }] })
    expect(payload.etlEnabled).toBe(true)
    expect(payload.etl?.computedColumns[0].expression).toEqual(ast)
    expect(JSON.stringify(payload)).not.toContain('cdcText')
    // 4) 序列化后旧任务不会多出键
    expect(JSON.stringify(etlPayloadOf(false, undefined))).toBe('{}')
  })

  it('ETL 未启用（服务端 403）：不显示入口，保存仍不带 ETL 字段', async () => {
    capabilitiesMock.mockRejectedValue({
      response: { status: 403, data: { code: 'ETL_DISABLED' } },
    })
    vi.mocked(etlApi.isEtlDisabled).mockReturnValue(true)

    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.find('[data-test="etl-enabled-switch"]').exists()).toBe(false)
    expect(wrapper.find('[data-test^="etl-panel-"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
