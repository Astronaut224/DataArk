import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as metadataApi from '@/api/metadata'
import * as taskApi from '@/api/task'
import TaskEditDialog from '@/components/TaskEditDialog.vue'
import type { DataSource } from '@/types/datasource'

/**
 * 「表级映射」界面契约：源表 t_busiform 可以写到目标库的 t_order_master。
 *
 * 后端契约本来就支持（`tables[].sinkTable` 是自由 `db.table`，引擎已生成
 * `route.sink-table: ods.dwd_orders`），缺的是界面入口。这里守住五条：
 *
 * 1. **默认仍是同名**：不改名的任务行为一个字节都不变（`ods.orders`）；
 * 2. **目标表从 Doris 真实清单里选**（不是手输）：清单里的视图要过滤掉；
 * 3. **改了就真的进 payload**，且改名后重读目标表 Key 模型；
 * 4. **非法/重复目标表在保存前拦住**，清单读不到时退回手输并说明原因；
 * 5. **编辑已有任务回显**：改名过的任务再打开，目标表名不能被重置成源表名。
 */
const errorSpy = vi.fn()

vi.mock('@/utils/feedback', () => ({
  notifySuccess: vi.fn(),
  notifyError: (message: string) => errorSpy(message),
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

const createMock = vi.mocked(taskApi.createTask)
const listTablesMock = vi.mocked(metadataApi.listTables)
const readSchemaMock = vi.mocked(metadataApi.readTableSchema)

function datasource(overrides: Partial<DataSource>): DataSource {
  return {
    id: 'ds_x',
    name: 'x',
    type: 'MYSQL',
    host: '127.0.0.1',
    port: 3306,
    database: 'demo',
    username: 'u',
    status: 'UP',
    configVersion: 1,
    createdAt: '2026-12-10T00:00:00Z',
    updatedAt: '2026-12-10T00:00:00Z',
    secretConfigured: true,
    ...overrides,
  } as DataSource
}

const source = datasource({ id: 'ds_mysql', name: '源库', type: 'MYSQL', database: 'demo' })
const sink = datasource({ id: 'ds_doris', name: '目标库', type: 'DORIS', database: 'ods', port: 9030 } as never)

const SOURCE_COLUMNS = [
  { name: 'id', dataType: 'bigint' },
  { name: 'busi_name', dataType: 'varchar(64)' },
  { name: 'amount', dataType: 'decimal(12,2)' },
]

/**
 * 源库清单 vs 目标库清单**分开**给：目标表下拉只能来自 Doris 侧，
 * 混成一份就测不出"选项是从目标库读的"。
 * 目标清单里刻意放一个视图，验证它被过滤掉（Doris 不允许写视图）。
 */
function stubSchemas(sourceTables: string[] = ['orders'], sinkTables: string[] = ['orders', 't_order_master']): void {
  listTablesMock.mockImplementation(async (datasourceId: string) => {
    if (datasourceId === 'ds_mysql') {
      return sourceTables.map((name) => ({ name, type: 'BASE TABLE' })) as never
    }
    return sinkTables.map((name) => ({
      name,
      type: name.endsWith('_view') ? 'VIEW' : 'BASE TABLE',
    })) as never
  })
  readSchemaMock.mockImplementation(async (datasourceId: string, table: string) => {
    if (datasourceId === 'ds_mysql') {
      return { database: 'demo', table, columns: SOURCE_COLUMNS, indexes: [] } as never
    }
    if (['orders', 't_order_master'].includes(table)) {
      return {
        database: 'ods',
        table,
        columns: [],
        indexes: [],
        keyModel: { type: 'UNIQUE', keyColumns: ['id'] },
      } as never
    }
    throw new Error('Table not found')
  })
}

async function renderDialog(task: unknown = null) {
  const wrapper = mount(TaskEditDialog, {
    props: {
      modelValue: false,
      datasources: [source, sink],
      task: task as never,
      prefill: null,
    },
    global: { plugins: [ElementPlus] },
  })
  await wrapper.setProps({ modelValue: true })
  await flushPromises()
  return wrapper
}

type Dialog = Awaited<ReturnType<typeof renderDialog>>

async function pickTables(wrapper: Dialog, tables: string[] = ['demo.orders']) {
  const vm = wrapper.vm as unknown as {
    form: { sourceDatasourceId: string; sinkDatasourceId: string }
    onTablesChange: (tables: string[]) => Promise<void>
  }
  vm.form.sourceDatasourceId = 'ds_mysql'
  vm.form.sinkDatasourceId = 'ds_doris'
  await flushPromises()
  await vm.onTablesChange(tables)
  await flushPromises()
}

interface Vm {
  form: {
    name: string
    sourceDatasourceId: string
    sinkDatasourceId: string
    tables: { sourceTable: string; sinkTableName: string; columns: { sourceColumn: string; enabled: boolean }[] }[]
  }
  sinkTableOptions: string[]
  sinkTableOptionsFailed: boolean
  sinkKeyModels: Record<string, string | null>
  sinkOptionsFor: (table: unknown) => string[]
  sinkTableMissing: (table: unknown) => boolean
  buildPayload: () => {
    tables: { sourceTable: string; sinkTable: string; columns: { sinkColumn: string }[] }[]
    partialColumnUpdate?: boolean
  }
  onSinkTableNameChange: (table: unknown) => void
  onSave: () => Promise<void>
}

describe('TaskEditDialog：表级映射（目标表从 Doris 清单里选）', () => {
  beforeEach(() => {
    errorSpy.mockReset()
    createMock.mockReset()
    createMock.mockResolvedValue({ id: 'task_1' } as never)
    listTablesMock.mockReset()
    readSchemaMock.mockReset()
  })

  it('默认目标表与源表同名：payload 仍是 ods.orders', async () => {
    stubSchemas()
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    expect(vm.buildPayload().tables[0]).toMatchObject({
      sourceTable: 'demo.orders',
      sinkTable: 'ods.orders',
    })
    expect(vm.form.tables[0].sinkTableName).toBe('orders')
    expect(wrapper.text()).toContain('同名')
  })

  it('目标表选项来自 Doris 清单，且视图被过滤', async () => {
    stubSchemas(['orders'], ['orders', 't_order_master', 't_order_view'])
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    // 视图不能作为写入目标，不应出现在下拉里
    expect(vm.sinkTableOptions).toEqual(['orders', 't_order_master'])
    expect(vm.sinkOptionsFor(vm.form.tables[0])).toEqual(['orders', 't_order_master'])
  })

  it('从清单里改成 t_order_master：payload 提交 ods.t_order_master，列映射不丢', async () => {
    stubSchemas(['orders'], ['orders', 't_order_master'])
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    vm.form.tables[0].sinkTableName = 't_order_master'
    vm.onSinkTableNameChange(vm.form.tables[0])
    await flushPromises()

    const payload = vm.buildPayload()
    expect(payload.tables[0].sinkTable).toBe('ods.t_order_master')
    expect(payload.tables[0].columns).toHaveLength(SOURCE_COLUMNS.length)
    expect(wrapper.get('[data-test="sink-table-renamed"]').text()).toContain('改名')
  })

  it('改名后重读目标表 Key 模型（改到 UNIQUE 表仍可开部分列更新）', async () => {
    stubSchemas()
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    vm.form.tables[0].columns[2].enabled = false
    vm.form.tables[0].sinkTableName = 't_order_master'
    vm.onSinkTableNameChange(vm.form.tables[0])
    await flushPromises()

    expect(vm.sinkKeyModels['ods.t_order_master']).toBe('UNIQUE')
  })

  it('改到不存在的表：提示"未读取到结构，平台不会自动建表"', async () => {
    stubSchemas()
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    vm.form.tables[0].sinkTableName = 't_not_exists'
    vm.onSinkTableNameChange(vm.form.tables[0])
    await flushPromises()

    const hint = wrapper.get('[data-test="sink-table-unreadable"]')
    expect(hint.text()).toContain('ods.t_not_exists')
    expect(hint.text()).toContain('平台不会自动建表')
    // 同时标出"不在目标库清单里"
    expect(vm.sinkTableMissing(vm.form.tables[0])).toBe(true)
  })

  it('清单里没有当前值（历史任务指向已删表）：补进选项并标「不在目标库」', async () => {
    stubSchemas(['orders'], ['orders'])
    const task = {
      id: 'task_1',
      name: '历史任务',
      description: '',
      source: { id: 'ds_mysql', name: '源库', type: 'MYSQL', database: 'demo' },
      sink: { id: 'ds_doris', name: '目标库', type: 'DORIS', database: 'ods' },
      status: 'ENABLED',
      currentVersion: 1,
      parallelism: 1,
      schemaChangeBehavior: 'lenient',
      tables: [{
        sourceTable: 'demo.orders',
        sinkTable: 'ods.gone_table',
        columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
      }],
      createdAt: '2026-12-10T00:00:00Z',
      updatedAt: '2026-12-10T00:00:00Z',
    }
    const wrapper = await renderDialog(task)

    const vm = wrapper.vm as unknown as Vm
    // 当前值不能因为"不在清单里"就消失，否则随手保存会把配置改成别的表
    expect(vm.sinkOptionsFor(vm.form.tables[0])).toEqual(['gone_table', 'orders'])
    expect(vm.sinkTableMissing(vm.form.tables[0])).toBe(true)
    expect(wrapper.get('[data-test="sink-table-missing"]').text()).toContain('不在目标库')
  })

  it('读不到目标库清单：给出原因并退回允许手输（不阻断配置）', async () => {
    stubSchemas()
    listTablesMock.mockImplementation(async (datasourceId: string) => {
      if (datasourceId === 'ds_doris') {
        throw new Error('Doris 不可达')
      }
      return [{ name: 'orders', type: 'BASE TABLE' }] as never
    })
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    expect(vm.sinkTableOptionsFailed).toBe(true)
    expect(wrapper.get('[data-test="sink-tables-error"]').text()).toContain('Doris 不可达')
    // 退化路径：仍可保存，不会因为元数据抖动卡死配置
    vm.form.name = 'degraded'
    await vm.onSave()
    await flushPromises()
    expect(createMock).toHaveBeenCalled()
    expect(vm.buildPayload().tables[0].sinkTable).toBe('ods.orders')
  })

  it('非法表名（手输退化路径）保存前被拦，不发请求', async () => {
    stubSchemas()
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    vm.form.name = 'rename'
    vm.form.tables[0].sinkTableName = 't-order'
    await vm.onSave()
    await flushPromises()

    expect(createMock).not.toHaveBeenCalled()
    expect(String(errorSpy.mock.calls[0][0])).toContain('目标表名不合法')
  })

  it('空目标表名同样被拦（不能拼出 ods.）', async () => {
    stubSchemas()
    const wrapper = await renderDialog()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    vm.form.name = 'rename'
    vm.form.tables[0].sinkTableName = '   '
    await vm.onSave()
    await flushPromises()

    expect(createMock).not.toHaveBeenCalled()
    expect(String(errorSpy.mock.calls[0][0])).toContain('(空)')
  })

  it('两张源表指向同一目标表：保存前被拦（后端会判 sink-table 重复）', async () => {
    stubSchemas(['orders', 'users'], ['orders', 'users'])
    const wrapper = await renderDialog()
    await pickTables(wrapper, ['demo.orders', 'demo.users'])

    const vm = wrapper.vm as unknown as Vm
    vm.form.name = 'many-to-one'
    vm.form.tables[1].sinkTableName = 'orders'
    await vm.onSave()
    await flushPromises()

    expect(createMock).not.toHaveBeenCalled()
    expect(String(errorSpy.mock.calls[0][0])).toContain('目标表重复')
    expect(String(errorSpy.mock.calls[0][0])).toContain('ods.orders')
  })

  it('编辑已有任务：改过的目标表名回显，保存时保留（不被重置成源表名）', async () => {
    stubSchemas(['orders'], ['orders', 't_order_master'])
    const task = {
      id: 'task_1',
      name: '历史改名任务',
      description: '',
      source: { id: 'ds_mysql', name: '源库', type: 'MYSQL', database: 'demo' },
      sink: { id: 'ds_doris', name: '目标库', type: 'DORIS', database: 'ods' },
      status: 'ENABLED',
      currentVersion: 1,
      parallelism: 1,
      schemaChangeBehavior: 'lenient',
      tables: [{
        sourceTable: 'demo.orders',
        sinkTable: 'ods.t_order_master',
        columns: [{ sourceColumn: 'id', sinkColumn: 'order_id' }],
      }],
      createdAt: '2026-12-10T00:00:00Z',
      updatedAt: '2026-12-10T00:00:00Z',
    }
    const wrapper = await renderDialog(task)

    const vm = wrapper.vm as unknown as Vm
    expect(vm.buildPayload().tables[0].sinkTable).toBe('ods.t_order_master')
    expect(vm.buildPayload().tables[0].columns[0].sinkColumn).toBe('order_id')
    expect(vm.form.tables[0].sinkTableName).toBe('t_order_master')
    expect(vm.sinkTableMissing(vm.form.tables[0])).toBe(false)
  })

  it('切换目标数据源后库前缀跟着变，并重新拉一份清单', async () => {
    stubSchemas()
    const otherSink = datasource({
      id: 'ds_doris2',
      name: '目标库2',
      type: 'DORIS',
      database: 'dwd',
      port: 9030,
    } as never)
    listTablesMock.mockImplementation(async (datasourceId: string) => {
      if (datasourceId === 'ds_mysql') {
        return [{ name: 'orders', type: 'BASE TABLE' }] as never
      }
      if (datasourceId === 'ds_doris2') {
        return [{ name: 'dw_orders', type: 'BASE TABLE' }] as never
      }
      return [{ name: 'orders', type: 'BASE TABLE' }, { name: 't_order_master', type: 'BASE TABLE' }] as never
    })
    const wrapper = mount(TaskEditDialog, {
      props: { modelValue: false, datasources: [source, sink, otherSink], task: null, prefill: null },
      global: { plugins: [ElementPlus] },
    })
    await wrapper.setProps({ modelValue: true })
    await flushPromises()
    await pickTables(wrapper)

    const vm = wrapper.vm as unknown as Vm
    vm.form.tables[0].sinkTableName = 't_order_master'
    vm.form.sinkDatasourceId = 'ds_doris2'
    await flushPromises()

    expect(vm.buildPayload().tables[0].sinkTable).toBe('dwd.t_order_master')
    expect(vm.sinkTableOptions).toEqual(['dw_orders'])
  })
})
