import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as metadataApi from '@/api/metadata'
import * as taskApi from '@/api/task'
import TaskEditDialog from '@/components/TaskEditDialog.vue'
import type { DataSource } from '@/types/datasource'

/**
 * 「只同步部分列」的界面契约（ADR-0045）。
 *
 * 三个必须守住的点：
 * 1. **勾选框真的决定 payload**：没勾的列不能出现在提交体里（否则"界面上看着不勾"却照样同步）；
 * 2. **子集才需要部分列更新开关**：全列时不出现，避免用户误开后多出非必要属性；
 * 3. **非 UNIQUE KEY 目标表禁用开关**：Doris 只支持唯一键 merge-on-write 表做部分列更新，
 *    界面不能给一个"看起来能开、提交必失败"的开关。
 */
const warnSpy = vi.fn()

vi.mock('@/utils/feedback', () => ({
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  notifyWarning: (message: string) => warnSpy(message),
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
const runValidateMock = vi.mocked(taskApi.validateDraft)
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
    createdAt: '2026-11-30T00:00:00Z',
    updatedAt: '2026-11-30T00:00:00Z',
    secretConfigured: true,
    ...overrides,
  } as DataSource
}

const source = datasource({ id: 'ds_mysql', name: '源库', type: 'MYSQL', database: 'demo' })
const sink = datasource({ id: 'ds_doris', name: '目标库', type: 'DORIS', database: 'ods', port: 9030 } as never)

/** 源表 4 列；目标表 keyModel 可指定（UNIQUE / DUPLICATE）。 */
function stubSchemas(sinkModel: string | null): void {
  listTablesMock.mockResolvedValue([{ name: 'orders' }])
  readSchemaMock.mockImplementation(async (datasourceId: string) => {
    if (datasourceId === 'ds_mysql') {
      return {
        database: 'demo',
        table: 'orders',
        columns: [
          { name: 'id', dataType: 'int' },
          { name: 'user_name', dataType: 'varchar(64)' },
          { name: 'amount', dataType: 'decimal(12,2)' },
          { name: 'updated_at', dataType: 'datetime' },
        ],
        indexes: [],
      } as never
    }
    return {
      database: 'ods',
      table: 'orders',
      columns: [],
      indexes: [],
      keyModel: sinkModel ? { type: sinkModel, keyColumns: ['id'] } : null,
    } as never
  })
}

async function renderDialog() {
  const wrapper = mount(TaskEditDialog, {
    props: {
      modelValue: false,
      datasources: [source, sink],
      task: null,
      prefill: null,
    },
    global: { plugins: [ElementPlus] },
  })
  await wrapper.setProps({ modelValue: true })
  await flushPromises()
  return wrapper
}

async function pickTable(wrapper: Awaited<ReturnType<typeof renderDialog>>) {
  // 源数据源 + 目标数据源 + 选表（走组件的真实选择逻辑）
  const vm = wrapper.vm as unknown as {
    form: { sourceDatasourceId: string; sinkDatasourceId: string }
    onTablesChange: (tables: string[]) => Promise<void>
  }
  vm.form.sourceDatasourceId = 'ds_mysql'
  vm.form.sinkDatasourceId = 'ds_doris'
  await flushPromises()
  await vm.onTablesChange(['demo.orders'])
  await flushPromises()
}

describe('TaskEditDialog：列子集', () => {
  beforeEach(() => {
    runValidateMock.mockReset()
    runValidateMock.mockResolvedValue({ valid: true, problems: [] } as never)
    createMock.mockReset()
    createMock.mockResolvedValue({ id: 'task_1' } as never)
    listTablesMock.mockReset()
    readSchemaMock.mockReset()
  })

  it('默认全选；取消勾选后 payload 只包含选中的列', async () => {
    stubSchemas('UNIQUE')
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    expect(wrapper.get('[data-test="mapping-selected"]').text()).toContain('已选 4 / 4 列')

    // 取消 user_name 与 updated_at
    const vm = wrapper.vm as unknown as {
      form: { tables: { columns: { sourceColumn: string; enabled: boolean }[] }[] }
      buildPayload: () => { tables: { columns: { sourceColumn: string }[] }[] }
    }
    vm.form.tables[0].columns.find((c) => c.sourceColumn === 'user_name')!.enabled = false
    vm.form.tables[0].columns.find((c) => c.sourceColumn === 'updated_at')!.enabled = false
    await flushPromises()

    const payload = vm.buildPayload()
    expect(payload.tables[0].columns.map((c) => c.sourceColumn)).toEqual(['id', 'amount'])
  })

  it('全列时不显示部分列更新开关', async () => {
    stubSchemas('UNIQUE')
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    expect(wrapper.find('[data-test="partial-update-block"]').exists()).toBe(false)
  })

  it('选了子集且目标是 UNIQUE KEY：出现开关并可开启', async () => {
    stubSchemas('UNIQUE')
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as {
      form: { tables: { columns: { sourceColumn: string; enabled: boolean }[] }[]; partialColumnUpdate: boolean }
      buildPayload: () => { partialColumnUpdate?: boolean }
    }
    vm.form.tables[0].columns[3].enabled = false
    await flushPromises()

    expect(wrapper.find('[data-test="partial-update-block"]').exists()).toBe(true)
    const toggle = wrapper.get('[data-test="partial-update-switch"]')
    expect(toggle.classes().join(' ')).not.toContain('is-disabled')

    vm.form.partialColumnUpdate = true
    await flushPromises()
    expect(vm.buildPayload().partialColumnUpdate).toBe(true)
  })

  it('选了子集但目标是 DUPLICATE：开关被禁用并给出原因', async () => {
    stubSchemas('DUPLICATE')
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as {
      form: { tables: { columns: { enabled: boolean }[] }[] }
    }
    vm.form.tables[0].columns[3].enabled = false
    await flushPromises()

    const blocked = wrapper.get('[data-test="partial-update-blocked"]')
    expect(blocked.text()).toContain('DUPLICATE')
    // 开关必须禁用：否则用户以为能开，提交时后端才拒绝
    const switchEl = wrapper.get('[data-test="partial-update-switch"]')
    expect(switchEl.classes().join(' ')).toContain('is-disabled')
  })

  it('全不选 = 禁止保存（不能变成"静默同步全表"）', async () => {
    stubSchemas('UNIQUE')
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as {
      form: { tables: { columns: { enabled: boolean }[] }[] }
      selectAllColumns: (table: unknown, enabled: boolean) => void
      guardEmptySelection: () => boolean
      onValidate: () => Promise<void>
    }
    vm.selectAllColumns(vm.form.tables[0], false)
    await flushPromises()

    // 明示文案 + 界面校验拦截
    expect(wrapper.get('[data-test="mapping-empty-hint"]').text()).toContain('不能一列都不勾')
    expect(vm.guardEmptySelection()).toBe(false)

    // 试校验不应发出请求
    runValidateMock.mockClear()
    await vm.onValidate()
    await flushPromises()
    expect(runValidateMock).not.toHaveBeenCalled()
  })

  it('全不选后重新勾上一列，可以正常保存', async () => {
    stubSchemas('UNIQUE')
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as {
      form: { tables: { columns: { enabled: boolean }[] }[] }
      selectAllColumns: (table: unknown, enabled: boolean) => void
      guardEmptySelection: () => boolean
      buildPayload: () => { tables: { columns: unknown[] }[] }
    }
    vm.selectAllColumns(vm.form.tables[0], false)
    await flushPromises()
    expect(vm.guardEmptySelection()).toBe(false)

    vm.form.tables[0].columns[0].enabled = true
    await flushPromises()
    expect(vm.guardEmptySelection()).toBe(true)
    expect(vm.buildPayload().tables[0].columns).toHaveLength(1)
  })

  it('试校验返回的冲突提示会显示在面板里', async () => {
    stubSchemas('UNIQUE')
    runValidateMock.mockResolvedValue({
      valid: true,
      problems: [],
      warnings: ['任务「conflict-A」也在写 ods.orders，重叠列：user_name；两个任务都会覆盖这些列'],
    } as never)
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as { onValidate: () => Promise<void> }
    await vm.onValidate()
    await flushPromises()

    const warning = wrapper.get('[data-test="task-warning"]')
    expect(warning.text()).toContain('重叠列：user_name')
    expect(warning.text()).toContain('conflict-A')
  })

  it('保存成功但有冲突时给出 warning 提示（不能用"成功"盖掉风险）', async () => {
    stubSchemas('UNIQUE')
    createMock.mockResolvedValue({
      id: 'task_1',
      warnings: ['任务「conflict-A」也在写 ods.orders，重叠列：user_name'],
    } as never)
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as {
      form: { name: string }
      onSave: () => Promise<void>
    }
    vm.form.name = 'collide'
    await vm.onSave()
    await flushPromises()

    expect(warnSpy).toHaveBeenCalled()
    expect(String(warnSpy.mock.calls[0][0])).toContain('写入冲突提示')
  })

  it('保存被"同表写入重叠"挡住时：显示确认勾选框，勾选后 payload 带确认标记', async () => {
    stubSchemas('UNIQUE')
    createMock.mockRejectedValue(
      new Error('存在同表写入重叠，请确认后再保存（勾选「我确认接受重叠写入」）：'
        + '任务「A」也在写 ods.orders，重叠列：user_name'),
    )
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as {
      form: { name: string; sharedTableWriteAcknowledged: boolean }
      onSave: () => Promise<void>
      buildPayload: () => { sharedTableWriteAcknowledged?: boolean }
    }
    vm.form.name = 'collide'
    await vm.onSave()
    await flushPromises()

    // 冲突留在面板上，并出现确认勾选框
    const ack = wrapper.get('[data-test="conflict-ack-block"]')
    expect(ack.text()).toContain('我确认接受同表重叠写入')

    // 勾选后 payload 带标记（后端据此放行并留审计）
    vm.form.sharedTableWriteAcknowledged = true
    await flushPromises()
    expect(vm.buildPayload().sharedTableWriteAcknowledged).toBe(true)
  })

  it('试校验返回冲突问题时同样显示确认勾选框', async () => {
    stubSchemas('UNIQUE')
    runValidateMock.mockResolvedValue({
      valid: false,
      problems: ['存在同表写入重叠，请确认后再保存：任务「A」也在写 ods.orders，重叠列：user_name'],
      warnings: [],
    } as never)
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as { onValidate: () => Promise<void> }
    await vm.onValidate()
    await flushPromises()

    expect(wrapper.find('[data-test="conflict-ack-block"]').exists()).toBe(true)
  })

  it('没有冲突时不显示确认勾选框（不要无谓地打扰）', async () => {
    stubSchemas('UNIQUE')
    runValidateMock.mockResolvedValue({ valid: true, problems: [], warnings: [] } as never)
    const wrapper = await renderDialog()
    await pickTable(wrapper)

    const vm = wrapper.vm as unknown as { onValidate: () => Promise<void> }
    await vm.onValidate()
    await flushPromises()

    expect(wrapper.find('[data-test="conflict-ack-block"]').exists()).toBe(false)
  })
})
