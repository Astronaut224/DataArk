import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as etlApi from '@/api/etl'
import * as metadataApi from '@/api/metadata'
import * as taskApi from '@/api/task'
import TaskEditDialog from '@/components/TaskEditDialog.vue'
import type { DataSource } from '@/types/datasource'
import type { SyncTask } from '@/types/task'

/**
 * 执行模式（S1 方案 A）与任务保存的契约。
 *
 * 要守住两点：
 * 1. **默认 SHARED**：新建任务/旧任务回显不到字段时，payload 里是 SHARED，
 *    行为与历史完全一致（不能因为界面上多了个选择器就改变存量任务的执行位置）；
 * 2. **DEDICATED 能回显也能提交**：编辑一个专属任务再保存，模式不能丢
 *    （丢了会把一个跑在独立 JM 上的任务悄悄搬回共享集群，正是 S1 要避免的事）。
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
const updateMock = vi.mocked(taskApi.updateTask)
const listTablesMock = vi.mocked(metadataApi.listTables)

const source = {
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

const sink = {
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

function task(executionMode?: 'SHARED' | 'DEDICATED'): SyncTask {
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
    executionMode,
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

async function mountDialog(taskValue: SyncTask | null) {
  // 必须按真实用法「先关后开」：组件用 watch(visible) 在**打开时**回填表单，
  // 直接以 modelValue=true 挂载不会触发该 watcher（回填永远不会发生）。
  const wrapper = mount(TaskEditDialog, {
    props: { modelValue: false, task: taskValue, datasources: [source, sink] },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await wrapper.setProps({ modelValue: true })
  await flushPromises()
  return wrapper
}

describe('任务执行模式（S1 方案 A）', () => {
  beforeEach(() => {
    createMock.mockReset()
    updateMock.mockReset()
    listTablesMock.mockReset()
    listTablesMock.mockResolvedValue([{ name: 'orders', type: 'BASE TABLE' }] as never)
    vi.mocked(metadataApi.readTableSchema).mockResolvedValue({
      database: 'shop',
      table: 'orders',
      columns: [
        { name: 'id', dataType: 'bigint', nullable: false, columnKey: 'PRI', position: 1 },
        { name: 'amount', dataType: 'decimal(12,4)', nullable: false, position: 2 },
      ],
    } as never)
    vi.mocked(etlApi.getEtlCapabilities).mockResolvedValue({
      enabled: false,
      functions: [],
      types: [],
      limits: { decimalPrecision: 38, roundScale: 18, astVersion: 1, sampleRows: 20 },
      forbidden: [],
    })
    createMock.mockResolvedValue(task())
    updateMock.mockResolvedValue(task())
  })

  it('编辑专属集群任务：模式回显为 DEDICATED，保存时原样提交（不会被悄悄搬回共享）', async () => {
    const wrapper = await mountDialog(task('DEDICATED'))

    // el-select 的可见文案在 jsdom 里由选项列表决定（下拉未展开时可能只渲染首项），
    // 因此这里断言**组件的 modelValue**（真正的状态）而不是文本。
    const select = wrapper.get('[data-test="task-execution-mode"]')
    expect(select.findComponent({ name: 'ElSelect' }).props('modelValue')).toBe('DEDICATED')

    await wrapper.get('[data-test="task-save"]').trigger('click')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledTimes(1)
    // updateTask(id, payload)：payload 是第二个参数
    expect(updateMock.mock.calls[0][1].executionMode).toBe('DEDICATED')
    wrapper.unmount()
  })

  it('新建任务：默认 SHARED（存量/新任务都不会改变执行位置）', async () => {
    const wrapper = await mountDialog(null)

    await wrapper.get('[data-test="task-save"]').trigger('click')
    await flushPromises()

    // 新建时字段为空会被前端拦下（这里只关心模式默认值）；
    // 若已被拦下则没有调用，直接断言默认值来自表单即可
    if (createMock.mock.calls.length > 0) {
      expect(createMock.mock.calls[0][0].executionMode).toBe('SHARED')
    } else {
      const select = wrapper.get('[data-test="task-execution-mode"]')
      expect(select.findComponent({ name: 'ElSelect' }).props('modelValue')).toBe('SHARED')
    }
    wrapper.unmount()
  })
  it('并行度 > 1 时提示代价（多一个 checkpoint 周期），改回 1 后消失', async () => {
    // 背景：2026-12-12 实测并行度 > 1 时增量断供（静默丢数据），当时界面警示"只能为 1"。
    // 2026-12-13 根因修复（缺作业级 checkpoint）并按 1/2/3/4 真机验证后解除到 4，
    // 因此文案从"会被拒绝"改为"多一个 checkpoint 周期的代价"，避免用户以为功能没放开。
    const wrapper = await mountDialog(null)

    expect(wrapper.find('[data-test="parallelism-warning"]').exists()).toBe(false)

    const numbers = wrapper.findAll('input[type="number"]')
    expect(numbers.length).toBeGreaterThan(0)
    await numbers[0].setValue('2')
    await flushPromises()

    const warning = wrapper.get('[data-test="parallelism-warning"]')
    expect(warning.text()).toContain('1~4')
    expect(warning.text()).toContain('checkpoint')

    await numbers[0].setValue('1')
    await flushPromises()
    expect(wrapper.find('[data-test="parallelism-warning"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
