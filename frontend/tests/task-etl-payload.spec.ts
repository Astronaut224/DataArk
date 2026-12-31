import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as etlApi from '@/api/etl'
import * as metadataApi from '@/api/metadata'
import * as taskApi from '@/api/task'
import EtlConfigPanel from '@/components/EtlConfigPanel.vue'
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
  convertEtl: vi.fn(),
  isEtlDisabled: vi.fn(() => false),
}))

const createMock = vi.mocked(taskApi.createTask)
const updateMock = vi.mocked(taskApi.updateTask)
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
    global: { plugins: [ElementPlus], stubs: { SqlEditor: true } },
    attachTo: document.body,
  })
}

describe('任务保存时的 ETL 字段', () => {
  beforeEach(() => {
    createMock.mockReset()
    updateMock.mockReset()
    capabilitiesMock.mockReset()
    vi.mocked(etlApi.isEtlDisabled).mockReturnValue(false)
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

  it('SQL 模式只提交原文与模式，不把结构化派生字段当作第二个输入来源', () => {
    const payload = etlPayloadOf(true, {
      computedColumns: [{ sinkColumn: 'c', expression: { type: 'column', name: 'amount' } }],
      inputMode: 'SQL',
      sqlText: 'SELECT id, amount FROM shop.orders',
    })
    expect(payload.etlEnabled).toBe(true)
    expect(payload.etl?.inputMode).toBe('SQL')
    expect(payload.etl?.sqlText).toBe('SELECT id, amount FROM shop.orders')
    expect(payload.etl?.computedColumns).toEqual([])
    expect(payload.etl?.filter).toBeUndefined()
  })

  it('ETL 未启用（服务端 403）：不显示入口，保存仍不带 ETL 字段', async () => {
    capabilitiesMock.mockRejectedValue({
      response: { status: 403, data: { code: 'ETL_DISABLED' } },
    })
    vi.mocked(etlApi.isEtlDisabled).mockReturnValue(true)
    updateMock.mockResolvedValue(task())

    const wrapper = mountDialog(false)
    await wrapper.setProps({ modelValue: true })
    await flushPromises()

    expect(wrapper.find('[data-test="etl-enabled-switch"]').exists()).toBe(false)
    expect(wrapper.find('[data-test^="etl-panel-"]').exists()).toBe(false)
    const save = wrapper.get('[data-test="task-save"]')
    expect((save.element as HTMLButtonElement).disabled).toBe(false)
    await save.trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenCalledTimes(1)
    const payload = updateMock.mock.calls[0][1] as unknown as Record<string, unknown>
    expect(payload).not.toHaveProperty('etlEnabled')
    wrapper.unmount()
  })

  it('ETL 关闭但当前任务已启用 ETL：显示明确说明并禁用保存，不提交去 ETL 载荷', async () => {
    capabilitiesMock.mockRejectedValue({
      response: { status: 403, data: { code: 'ETL_DISABLED' } },
    })
    vi.mocked(etlApi.isEtlDisabled).mockReturnValue(true)
    const etlTask = {
      ...task(),
      etlEnabled: true,
      tables: [{
        ...task().tables[0],
        etl: {
          computedColumns: [{ sinkColumn: 'c', expression: { type: 'column', name: 'amount' } }],
        },
      }],
    } as unknown as SyncTask

    const wrapper = mountDialog(false, etlTask)
    await wrapper.setProps({ modelValue: true })
    await flushPromises()

    const alert = wrapper.find('[data-test="etl-locked-alert"]')
    expect(alert.exists()).toBe(true)
    expect(alert.text()).toContain('ETL 当前关闭')
    expect(alert.text()).toContain('功能开关')
    expect(wrapper.find('[data-test="etl-enabled-switch"]').exists()).toBe(false)
    const save = wrapper.get('[data-test="task-save"]')
    expect((save.element as HTMLButtonElement).disabled).toBe(true)
    await save.trigger('click')
    await flushPromises()
    expect(updateMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('T07 切换编辑方式：用户确认后 TaskEditDialog 应用服务端候选，不静默改模式', async () => {
    capabilitiesMock.mockResolvedValue({
      enabled: true,
      functions: [],
      types: [],
      limits: { decimalPrecision: 38, roundScale: 18, astVersion: 1, sampleRows: 20 },
      forbidden: [],
      sql: { enabled: true, syntax: '单条 SELECT', forbidden: [] },
    })
    const builderEtl = {
      computedColumns: [{ sinkColumn: 'c', expression: { type: 'column' as const, name: 'amount' } }],
      inputMode: 'BUILDER' as const,
    }
    const taskWithEtl = {
      ...task(),
      etlEnabled: true,
      tables: [{ ...task().tables[0], etl: builderEtl }],
    } as unknown as SyncTask
    vi.mocked(etlApi.convertEtl).mockResolvedValue({
      route: {
        sourceTable: 'shop.orders',
        sinkTable: 'ods.orders',
        columns: [{ sourceColumn: 'id', sinkColumn: 'id' }, { sourceColumn: 'amount', sinkColumn: 'amount' }],
        etl: {
          computedColumns: [{ sinkColumn: 'c', expression: { type: 'column', name: 'amount' } }],
          inputMode: 'SQL',
          sqlText: 'SELECT id, amount, amount AS c FROM shop.orders',
        },
      },
      normalizedSql: 'SELECT id, amount, amount AS c FROM shop.orders',
      problems: [],
    })

    const wrapper = mountDialog(false, taskWithEtl)
    await wrapper.setProps({ modelValue: true })
    await flushPromises()
    const collapseHeader = wrapper.find('.el-collapse-item__header')
    expect(collapseHeader.exists()).toBe(true)
    await collapseHeader.trigger('click')
    await flushPromises()
    const panel = wrapper.findComponent(EtlConfigPanel)
    expect(panel.exists()).toBe(true)

    const group = panel.findComponent({ name: 'ElRadioGroup' })
    group.vm.$emit('update:modelValue', 'SQL')
    await flushPromises()

    expect(etlApi.convertEtl).toHaveBeenCalledWith(expect.objectContaining({
      targetMode: 'SQL',
      sourceTable: 'shop.orders',
      sinkTable: 'ods.orders',
    }))
    // 转换只生成候选，确认前仍是构建器模式
    expect(panel.props('modelValue')).toMatchObject({ inputMode: 'BUILDER' })
    expect(panel.find('[data-test="etl-convert-confirm"]').exists()).toBe(true)

    await panel.find('[data-test="etl-convert-confirm-yes"]').trigger('click')
    await flushPromises()
    expect(panel.props('modelValue')).toMatchObject({
      inputMode: 'SQL',
      sqlText: 'SELECT id, amount, amount AS c FROM shop.orders',
    })
    wrapper.unmount()
  })
})
