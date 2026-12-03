import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import MigrationView from '@/views/MigrationView.vue'
import type { MigrationView as MigrationRecord } from '@/types/task'

const pushMock = vi.fn()
vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock, replace: vi.fn() }),
  useRoute: () => ({ query: {} }),
}))

vi.mock('@/api/migration', () => ({
  listMigrations: vi.fn().mockResolvedValue([]),
  uploadMigration: vi.fn(),
  getMigration: vi.fn(),
  updateMigrationDraft: vi.fn(),
}))

import * as migrationApi from '@/api/migration'

const listMock = vi.mocked(migrationApi.listMigrations)
const updateDraftMock = vi.mocked(migrationApi.updateMigrationDraft)
const uploadMock = vi.mocked(migrationApi.uploadMigration)

function record(overrides: Partial<MigrationRecord> = {}): MigrationRecord {
  return {
    id: 'mig_1',
    fileName: 'orders.ktr',
    fileSize: 2048,
    kind: 'TRANSFORMATION',
    kettleName: 'orders_to_doris',
    stepCount: 2,
    migratable: true,
    unsupported: 0,
    createdAt: '2026-11-24T00:00:00Z',
    report: {
      fileName: 'orders.ktr',
      kettleName: 'orders_to_doris',
      kind: 'TRANSFORMATION',
      stepCount: 2,
      steps: [
        { name: '读订单', type: 'TableInput', supported: true },
        { name: '写 Doris', type: 'TableOutput', supported: true },
      ],
      tables: [
        {
          sourceTable: 'orders',
          sinkTable: 'ods.orders',
          columns: [
            { sourceColumn: 'id', sinkColumn: 'id' },
            { sourceColumn: 'order_no', sinkColumn: 'order_no' },
          ],
          needsManualFix: false,
        },
      ],
      warnings: [],
      draft: {
        sourceHostHint: '10.0.0.5',
        sourceDatabaseHint: 'demo',
        suggestedName: 'orders_to_doris',
        parallelism: 1,
        tables: [],
        notes: ['目标端按 Doris 处理'],
      },
    },
    ...overrides,
  } as MigrationRecord
}

function render() {
  return mount(MigrationView, { global: { plugins: [ElementPlus] } })
}

describe('Kettle 迁移页（T009）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    listMock.mockResolvedValue([])
  })

  it('页面明确说明「不执行文件内容」，避免误解为自动迁移', async () => {
    const wrapper = render()
    await flushPromises()

    expect(wrapper.text()).toContain('Kettle 迁移')
    expect(wrapper.text()).toContain('不执行文件里的 SQL、脚本或命令')
  })

  it('上传 KTR 后展示步骤支持情况与表映射草稿', async () => {
    uploadMock.mockResolvedValue([record()])

    const wrapper = render()
    await flushPromises()
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    // 直接触发 change 时没有文件，这里改为直接调用组件逻辑路径：通过 mock 的文件输入
    const input = wrapper.find('[data-test="migration-file"]').element as HTMLInputElement
    const file = new File(['<transformation/>'], 'orders.ktr', { type: 'text/xml' })
    Object.defineProperty(input, 'files', { value: [file], configurable: true })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    expect(uploadMock).toHaveBeenCalledWith(file)
    await wrapper.vm.$nextTick()
    const report = wrapper.find('[data-test="migration-report"]')
    expect(report.exists()).toBe(true)
    expect(report.text()).toContain('orders_to_doris')
    expect(report.text()).toContain('TableInput')
    // 目标表已改为可编辑字段：值在输入框里，断言 value 而不是文本
    expect((wrapper.find('[data-test="migration-sink-0"]').element as HTMLInputElement).value).toBe('ods.orders')
    expect((wrapper.find('[data-test="migration-column-0-0"]').element as HTMLInputElement).value).toBe('id')
    expect(wrapper.find('[data-test="migration-tables"]').text()).toContain('orders')
  })

  it('报告顶部给出摘要与「需人工确认」清单，问题可逐条定位', async () => {
    const uploaded = record({
      migratable: false,
      unsupported: 1,
      report: {
        ...record().report!,
        steps: [
          { name: '读订单', type: 'TableInput', supported: true },
          { name: '执行 SQL', type: 'ExecSQL', supported: false, reason: '平台不执行原文件里的 SQL 脚本' },
        ],
        tables: [
          {
            sourceTable: 'orders', sinkTable: '', needsManualFix: true,
            columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
          },
        ],
        warnings: ['未能识别 KJB 内引用的 KTR'],
      },
    })
    // 上传接口返回的是**列表**（一个 ZIP 可能拆出多份记录）
    uploadMock.mockResolvedValue([uploaded])
    // 上传后页面会重新拉列表，列表里必须包含这份记录，否则选中态会丢
    listMock.mockResolvedValue([uploaded])

    const wrapper = render()
    await flushPromises()
    const input = wrapper.find('input[type="file"]').element as HTMLInputElement
    const file = new File(['<transformation/>'], 'orders.ktr', { type: 'text/xml' })
    Object.defineProperty(input, 'files', { value: [file], configurable: true })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    // 摘要条：先给规模
    const summary = wrapper.find('[data-test="migration-summary"]')
    expect(summary.exists()).toBe(true)
    expect(summary.text()).toContain('步骤')
    expect(summary.text()).toContain('字段映射')

    // 问题清单：三类来源（告警 / 不支持步骤 / 映射待确认）都在，且给出处理建议
    const issues = wrapper.find('[data-test="migration-issues"]')
    expect(issues.exists()).toBe(true)
    expect(issues.text()).toContain('需人工确认（3 项）')
    expect(issues.text()).toContain('不支持步骤')
    expect(issues.text()).toContain('处理：')
  })

  it('映射行可编辑：改动后出现未保存提示、禁止用旧草稿建任务，保存后草稿重算', async () => {
    const uploaded = record()
    uploadMock.mockResolvedValue([uploaded])
    listMock.mockResolvedValue([uploaded])
    updateDraftMock.mockResolvedValue({
      ...uploaded,
      migratable: true,
      draft: {
        ...uploaded.draft!,
        tables: [
          {
            sourceTable: 'orders',
            sinkTable: 'ods.orders_fixed',
            columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
            needsManualFix: false,
          },
        ],
      },
    })

    const wrapper = render()
    await flushPromises()
    const input = wrapper.find('input[type="file"]').element as HTMLInputElement
    Object.defineProperty(input, 'files', {
      value: [new File(['<transformation/>'], 'orders.ktr', { type: 'text/xml' })],
      configurable: true,
    })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    // 初始无脏标记
    expect(wrapper.find('[data-test="migration-dirty"]').exists()).toBe(false)

    const sink = wrapper.find('[data-test="migration-sink-0"]')
    await sink.setValue('ods.orders_fixed')
    await flushPromises()

    // 改完必须显式提示，并锁住"按草稿建任务"（否则会用旧草稿建出与眼前不一致的任务）
    expect(wrapper.find('[data-test="migration-dirty"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="migration-create-task"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="migration-save-draft"]').trigger('click')
    await flushPromises()

    expect(updateDraftMock).toHaveBeenCalledTimes(1)
    const [calledId, calledTables] = updateDraftMock.mock.calls[0]
    expect(calledId).toBe('mig_1')
    expect(calledTables[0].sinkTable).toBe('ods.orders_fixed')

    // 保存后脏标记消失，且可以重新建任务
    expect(wrapper.find('[data-test="migration-dirty"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="migration-create-task"]').attributes('disabled')).toBeUndefined()
  })

  it('「撤销修改」把映射恢复成服务端草稿的值', async () => {
    const uploaded = record()
    uploadMock.mockResolvedValue([uploaded])
    listMock.mockResolvedValue([uploaded])

    const wrapper = render()
    await flushPromises()
    const input = wrapper.find('input[type="file"]').element as HTMLInputElement
    Object.defineProperty(input, 'files', {
      value: [new File(['<transformation/>'], 'orders.ktr', { type: 'text/xml' })],
      configurable: true,
    })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    await wrapper.find('[data-test="migration-sink-0"]').setValue('ods.wrong')
    await flushPromises()
    await wrapper.find('[data-test="migration-reset"]').trigger('click')
    await flushPromises()

    expect((wrapper.find('[data-test="migration-sink-0"]').element as HTMLInputElement).value).toBe('ods.orders')
    expect(wrapper.find('[data-test="migration-dirty"]').exists()).toBe(false)
  })

  it('问题清单可定位到对应映射行，并可标记忽略后恢复', async () => {
    const uploaded = record({
      migratable: false,
      report: {
        ...record().report!,
        steps: [{ name: '读订单', type: 'TableInput', supported: true }],
        tables: [
          { sourceTable: 'orders', sinkTable: '', needsManualFix: true, columns: [{ sourceColumn: 'id', sinkColumn: 'id' }] },
        ],
        warnings: [],
      },
    })
    uploadMock.mockResolvedValue([uploaded])
    listMock.mockResolvedValue([uploaded])

    const wrapper = render()
    await flushPromises()
    const input = wrapper.find('input[type="file"]').element as HTMLInputElement
    Object.defineProperty(input, 'files', {
      value: [new File(['<transformation/>'], 'orders.ktr', { type: 'text/xml' })],
      configurable: true,
    })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    // 定位：点了不报错，且目标行被加上高亮类（jsdom 无 scrollIntoView，代码已做存在性判断）
    await wrapper.find('[data-test="migration-issue-locate-table-0"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="migration-tables"] .row-highlight').exists()).toBe(true)

    // 忽略：条目从清单消失，但给出「已忽略 N 项」与恢复入口（不是静默丢弃）
    await wrapper.find('[data-test="migration-issue-ignore-table-0"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="migration-issue-table-0"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="migration-issue-all-ignored"]').exists()).toBe(true)

    await wrapper.find('[data-test="migration-issue-restore"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="migration-issue-table-0"]').exists()).toBe(true)
  })

  it('B25：多表拆分后逐条展示表映射，并说明要分别建任务', async () => {
    const multi = record({
      report: {
        ...record().report!,
        tables: [
          {
            sourceTable: 'a', sinkTable: 'ods.a', needsManualFix: false,
            columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
          },
          {
            sourceTable: 'b', sinkTable: 'ods.b', needsManualFix: false,
            columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
          },
        ],
        warnings: ['该文件含 2 条独立的表链路，已拆成 2 条表映射'],
        draft: {
          ...record().report!.draft!,
          tables: [
            {
              sourceTable: 'a', sinkTable: 'ods.a', needsManualFix: false,
              columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
            },
            {
              sourceTable: 'b', sinkTable: 'ods.b', needsManualFix: false,
              columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
            },
          ],
          notes: ['草稿包含 2 条表映射；平台一个任务一张表，请分别建任务'],
        },
      },
    })
    uploadMock.mockResolvedValue([multi])

    const wrapper = render()
    await flushPromises()
    const input = wrapper.find('[data-test="migration-file"]').element as HTMLInputElement
    const file = new File(['<transformation/>'], 'two.ktr', { type: 'text/xml' })
    Object.defineProperty(input, 'files', { value: [file], configurable: true })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    const tableBlock = wrapper.find('[data-test="migration-tables"]')
    // 两条映射都要在页面上，不能只显示第一条（旧行为的可见后果）
    const sinkValues = tableBlock.findAll('[data-test^="migration-sink-"]')
      .map((node) => (node.element as HTMLInputElement).value)
    expect(sinkValues).toEqual(['ods.a', 'ods.b'])
    // 用户必须知道"一个任务一张表"，否则会以为建一个任务就能迁两张表
    expect(wrapper.text()).toContain('分别建任务')
    expect(wrapper.find('[data-test="migration-warnings"]').text()).toContain('2 条独立的表链路')
  })

  it('不支持的步骤标记为「不支持」并给出原因，整体降级为需人工确认', async () => {
    const unsupported = record({
      migratable: false,
      unsupported: 1,
      report: {
        ...record().report!,
        steps: [
          { name: '读', type: 'TableInput', supported: true },
          { name: '脚本', type: 'JavaScript', supported: false, reason: '脚本步骤不迁移（平台禁止执行上传文件中的脚本代码）' },
        ],
        warnings: ['存在脚本步骤'],
      },
    })
    listMock.mockResolvedValue([unsupported])

    const wrapper = render()
    await flushPromises()

    const report = wrapper.find('[data-test="migration-report"]')
    expect(report.exists()).toBe(true)
    expect(wrapper.text()).toContain('需人工确认')
    expect(report.text()).toContain('JavaScript')
    expect(report.text()).toContain('禁止执行')
    expect(wrapper.find('[data-test="migration-warnings"]').text()).toContain('存在脚本步骤')
  })


  it('B27：按草稿建任务跳转到任务页并带 draftFrom（不在 URL 里塞草稿内容）', async () => {
    listMock.mockResolvedValue([record()])

    const wrapper = render()
    await flushPromises()

    const button = wrapper.find('[data-test="migration-create-task"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')

    expect(pushMock).toHaveBeenCalledWith({ path: '/tasks', query: { draftFrom: 'mig_1' } })
  })

  it('B27：草稿缺目标表时「按草稿建任务」不可用（避免建出空任务）', async () => {
    const noSink = record({
      report: {
        ...record().report!,
        tables: [{
          sourceTable: 'orders',
          sinkTable: undefined,
          columns: [],
          needsManualFix: true,
        }],
      },
    })
    listMock.mockResolvedValue([noSink])

    const wrapper = render()
    await flushPromises()

    const button = wrapper.find('[data-test="migration-create-task"]')
    expect(button.attributes('disabled')).toBeDefined()
  })

  it('安全拦截时把后端原因展示在页面上（不能只弹一个通用错误）', async () => {
    uploadMock.mockRejectedValue(new Error('文件未通过安全检查：文件包含 DOCTYPE 声明，为防 XXE 已拒绝解析'))

    const wrapper = render()
    await flushPromises()
    const input = wrapper.find('[data-test="migration-file"]').element as HTMLInputElement
    Object.defineProperty(input, 'files', {
      value: [new File(['<!DOCTYPE x>'], 'evil.ktr')],
      configurable: true,
    })
    await wrapper.find('[data-test="migration-file"]').trigger('change')
    await flushPromises()

    const error = wrapper.find('[data-test="migration-error"]')
    expect(error.exists()).toBe(true)
    expect(error.text()).toContain('XXE')
  })
})
