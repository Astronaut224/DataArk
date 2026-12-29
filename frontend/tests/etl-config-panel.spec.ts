import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as etlApi from '@/api/etl'
import EtlConfigPanel from '@/components/EtlConfigPanel.vue'
import type { EtlCapabilities, EtlConvertResult, EtlTableConfig, EtlValidateResult } from '@/types/etl'

/**
 * ETL 面板的界面契约。
 *
 * 守四件事：
 * 1. **未验证不许说成通过**：L4 不可用必须是"未验证"文案（P0 的教训：不可用 ≠ 通过）；
 * 2. 校验请求只发 **AST**，不发任何 SQL 文本；
 * 3. 问题必须同时显示 **问题码 + 建议**，不能只有"不合法"；
 * 4. 试算结果要标出"这一行会被过滤"。
 */
vi.mock('@/api/etl', () => ({
  validateEtl: vi.fn(),
  convertEtl: vi.fn(),
  previewEtlImpact: vi.fn(),
  getEtlCapabilities: vi.fn(),
  isEtlDisabled: vi.fn(() => false),
}))

const validateMock = vi.mocked(etlApi.validateEtl)
const impactMock = vi.mocked(etlApi.previewEtlImpact)

const capabilities: EtlCapabilities = {
  enabled: true,
  functions: [
    { name: 'ROUND', arity: 2, arguments: ['NUMERIC', 'NON_NEGATIVE_INTEGER_LITERAL'] },
    { name: 'UPPER', arity: 1, arguments: ['STRING'] },
  ],
  types: ['INT', 'BIGINT', 'DECIMAL(p,s)', 'VARCHAR(n)'],
  limits: { decimalPrecision: 38, roundScale: 18, astVersion: 1, sampleRows: 20 },
  forbidden: [{ code: 'F1', text: '子查询' }],
  sql: {
    enabled: true,
    syntax: '单条 SELECT <列/表达式> FROM <当前源表> [WHERE <条件>]',
    forbidden: [
      { code: 'F1', text: '子查询、JOIN、窗口函数、聚合' },
      { code: 'F2', text: 'IN / NOT IN 列表' },
    ],
  },
}

const config: EtlTableConfig = {
  computedColumns: [
    {
      sinkColumn: 'c_amount',
      expression: {
        type: 'call',
        function: 'ROUND',
        arguments: [
          {
            type: 'binary',
            operator: 'DIVIDE',
            left: { type: 'column', name: 'amount' },
            right: { type: 'literal', kind: 'number', value: '2' },
          },
          { type: 'literal', kind: 'number', value: '2' },
        ],
      },
    },
  ],
}

function mountPanel(
  overrides: Partial<EtlTableConfig> = {},
  extraProps: Record<string, unknown> = {},
) {
  return mount(EtlConfigPanel, {
    props: {
      modelValue: { ...config, ...overrides },
      sourceDatasourceId: 'src',
      sinkDatasourceId: 'sink',
      sourceTable: 'db.orders',
      sinkTable: 'db.orders',
      columns: ['amount', 'qty', 's1'],
      capabilities,
      taskId: 'task_1',
      ...extraProps,
    },
    global: { plugins: [ElementPlus], stubs: { SqlEditor: true } },
  })
}

function result(overrides: Partial<EtlValidateResult>): EtlValidateResult {
  return {
    status: 'PASSED',
    stages: [
      { name: 'static', executed: true, passed: true, detail: '通过' },
      { name: 'compile', executed: true, passed: true, detail: '通过' },
    ],
    problems: [],
    columns: [
      { sinkColumn: 'c_amount', cdcText: 'ROUND((amount / 2), 2)', mysqlText: '...', type: 'DECIMAL(12,2)', nullable: false },
    ],
    filter: null,
    l4: { available: true, compiled: true, detail: '' },
    trial: null,
    ...overrides,
  }
}

describe('ETL 数据转换面板', () => {
  beforeEach(() => {
    validateMock.mockReset()
  })

  it('校验请求只发 AST，不发任何渲染文本', async () => {
    validateMock.mockResolvedValue(result({}))
    const wrapper = mountPanel()

    await wrapper.findAll('button').find((button) => button.text().includes('校验表达式'))!.trigger('click')
    await flushPromises()

    const payload = validateMock.mock.calls[0][0]
    expect(payload.computedColumns![0].expression.type).toBe('call')
    // 预览文本是后端渲染的，请求里不能带文本字段
    expect(JSON.stringify(payload.computedColumns![0])).not.toContain('cdcText')
    expect(JSON.stringify(payload)).not.toContain('SELECT')
  })

  it('L4 不可用时显示"未验证"，不能显示成通过', async () => {
    validateMock.mockResolvedValue(
      result({
        status: 'L4_UNAVAILABLE',
        l4: { available: false, compiled: false, detail: '未配置 CDC 依赖' },
        stages: [
          { name: 'static', executed: true, passed: true, detail: '通过' },
          { name: 'compile', executed: false, passed: false, detail: 'L4 不可用' },
        ],
      }),
    )
    const wrapper = mountPanel()

    await wrapper.findAll('button').find((button) => button.text().includes('校验表达式'))!.trigger('click')
    await flushPromises()

    // 只看状态标签：阶段详情里的"静态校验 + 通过"会拼出"校验通过"字样，不是状态结论
    const statusTag = wrapper.find('.etl-panel__status').text()
    expect(statusTag).toBe('未验证（缺少引擎编译校验）')
    expect(statusTag).not.toContain('校验通过')
    expect(wrapper.text()).toContain('没有通过真实引擎编译校验')
  })

  it('问题同时展示问题码与可执行建议', async () => {
    validateMock.mockResolvedValue(
      result({
        status: 'FAILED',
        columns: [],
        problems: [
          {
            code: 'E130',
            field: 'c_amount',
            message: '可空列参与算术',
            suggestion: '改用非空列；本期不支持用确认开关绕过',
          },
        ],
        l4: { available: true, compiled: false, detail: '' },
      }),
    )
    const wrapper = mountPanel()

    await wrapper.findAll('button').find((button) => button.text().includes('校验表达式'))!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('E130')
    expect(text).toContain('c_amount')
    expect(text).toContain('建议：')
    expect(text).toContain('本期不支持用确认开关绕过')
  })

  it('样本试算标出每行是否通过过滤', async () => {
    validateMock.mockResolvedValue(
      result({
        filter: { cdcText: '(qty > 0)', mysqlText: '(`qty` > 0)' },
        trial: {
          sourceColumns: ['amount', 'qty'],
          computedColumns: ['c_amount'],
          rows: [
            { source: { amount: '10.5', qty: 10 }, computed: { c_amount: '5.25' }, filterPassed: true },
            { source: { amount: '2.5', qty: -7 }, computed: { c_amount: '1.25' }, filterPassed: false },
          ],
          truncated: false,
          warnings: [],
        },
      }),
    )
    const wrapper = mountPanel()

    await wrapper.findAll('button').find((button) => button.text().includes('样本试算'))!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('5.25')
    expect(text).toContain('保留')
    expect(text).toContain('被过滤')
    expect(validateMock.mock.calls[0][0].sampleTrial).toBe(true)
  })

  it('上一版已有过滤条件时，改过滤要给残留风险提示', () => {
    const wrapper = mount(EtlConfigPanel, {
      props: {
        modelValue: {
          ...config,
          filter: {
            expression: {
              type: 'binary',
              operator: 'GT',
              left: { type: 'column', name: 'qty' },
              right: { type: 'literal', kind: 'number', value: '0' },
            },
          },
        },
        sourceDatasourceId: 'src',
        sinkDatasourceId: 'sink',
        sourceTable: 'db.orders',
        sinkTable: 'db.orders',
        columns: ['amount', 'qty'],
        capabilities,
        hasPreviousFilter: true,
      },
      global: { plugins: [ElementPlus] },
    })

    expect(wrapper.text()).toContain('不会自动清理')
    expect(wrapper.text()).toContain('不会自动 TRUNCATE')
  })

  it('P5 影响预览：收紧过滤会删目标行时必须显示 DANGER 与具体条数', async () => {
    impactMock.mockResolvedValue({
      sourceRows: 1000,
      matchedRows: 200,
      filteredOutRows: 800,
      sinkRows: 900,
      estimatedDeleted: 700,
      risk: 'DANGER',
      message: '按新规则，目标端预计会被删除 700 行（目标现有 900 行，满足过滤条件的只有 200 行）。',
      estimated: true,
      filterText: '(`qty` > 100)',
    })

    const wrapper = mountPanel()
    await wrapper.find('[data-test="etl-impact-preview"]').trigger('click')
    await flushPromises()

    const block = wrapper.find('[data-test="etl-impact-result"]')
    expect(block.exists()).toBe(true)
    // 风险必须说人话，不能只给 DANGER 这种枚举
    expect(wrapper.find('[data-test="etl-impact-risk"]').text()).toContain('会删除数据')
    // 关键数字必须露出来：用户才知道"保存"意味着删多少行
    const text = block.text()
    expect(text).toContain('1000')
    expect(text).toContain('200')
    expect(text).toContain('900')
    expect(text).toContain('700')
    expect(text).toContain('预计会被删除 700 行')
  })

  it('P5 影响预览：估不出来时必须说「未估算」，不能显示成没有影响', async () => {
    impactMock.mockResolvedValue({
      sourceRows: -1,
      matchedRows: -1,
      filteredOutRows: -1,
      sinkRows: -1,
      estimatedDeleted: -1,
      risk: 'UNKNOWN',
      message: '未能完成计数（超时或无权限），影响未估算；这不代表没有影响',
      estimated: false,
      filterText: null,
    })

    const wrapper = mountPanel()
    await wrapper.find('[data-test="etl-impact-preview"]').trigger('click')
    await flushPromises()

    const block = wrapper.find('[data-test="etl-impact-result"]')
    expect(wrapper.find('[data-test="etl-impact-risk"]').text()).toContain('未估算')
    expect(block.text()).toContain('未估算')
    expect(block.text()).toContain('不代表没有影响')
  })

  it('SQL 模式：隐藏结构化编辑区，校验 payload 只发模式与 SQL 原文', async () => {
    validateMock.mockResolvedValue(
      result({
        status: 'PASSED',
        columns: [
          { sinkColumn: 'id', cdcText: 'id', mysqlText: '`id`', type: 'BIGINT', nullable: false },
          { sinkColumn: 'c_amount', cdcText: 'ROUND((amount / 2), 2)', mysqlText: 'ROUND((`amount` / 2), 2)', type: 'DECIMAL(12,2)', nullable: false },
        ],
        sql: {
          normalizedSql: 'SELECT id, ROUND((amount / 2), 2) AS c_amount FROM db.orders',
          outputs: [
            { sinkColumn: 'id', sourceColumn: 'id', cdcText: 'id', mysqlText: '`id`', type: 'BIGINT', nullable: false, computed: false },
            { sinkColumn: 'c_amount', sourceColumn: null, cdcText: 'ROUND((amount / 2), 2)', mysqlText: 'ROUND((`amount` / 2), 2)', type: 'DECIMAL(12,2)', nullable: false, computed: true },
          ],
          filter: null,
        },
      }),
    )
    const wrapper = mountPanel({
      inputMode: 'SQL',
      sqlText: 'SELECT id, ROUND(amount / 2, 2) AS c_amount FROM db.orders',
      computedColumns: [],
    })

    expect(wrapper.find('[data-test="etl-sql-panel"]').exists()).toBe(true)
    expect(wrapper.find('.etl-panel__filter').exists()).toBe(false)
    expect(wrapper.find('[data-test="etl-sql-forbidden"]').text()).toContain('F1')
    expect(wrapper.find('[data-test="etl-sql-forbidden"]').text()).toContain('JOIN')

    await wrapper.findAll('button').find((button) => button.text().includes('校验 SQL'))!.trigger('click')
    await flushPromises()

    const payload = validateMock.mock.calls[0][0]
    expect(payload.inputMode).toBe('SQL')
    expect(payload.sqlText).toContain('SELECT id')
    expect(payload.computedColumns).toBeUndefined()
    expect(payload.filter).toBeUndefined()
    expect(wrapper.find('[data-test="etl-sql-normalized"]').text()).toContain('规范化 SQL')
    expect(wrapper.text()).toContain('`amount`')
  })

  it('模式切换不静默丢语义：非空构建器配置不能直接切成 SQL', async () => {
    const wrapper = mountPanel()
    const sqlMode = wrapper.find('[data-test="etl-mode-sql"]')
    expect(sqlMode.exists()).toBe(true)
    const group = wrapper.findComponent({ name: 'ElRadioGroup' })
    group.vm.$emit('update:modelValue', 'SQL')
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.text()).toContain('不会静默丢失')
  })

  it('T07 构建器 → SQL：转换成功后必须确认，确认才更新模型并带出规范化 SQL', async () => {
    const converted: EtlConvertResult = {
      route: {
        sourceTable: 'db.orders',
        sinkTable: 'db.orders',
        columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
        etl: {
          computedColumns: [],
          inputMode: 'SQL',
          sqlText: 'SELECT id, ROUND((amount / 2), 2) AS c_amount FROM db.orders',
        },
      },
      normalizedSql: 'SELECT id, ROUND((amount / 2), 2) AS c_amount FROM db.orders',
      problems: [],
    }
    const convert = vi.fn().mockResolvedValue(converted)
    const wrapper = mountPanel({}, { convert })

    const group = wrapper.findComponent({ name: 'ElRadioGroup' })
    group.vm.$emit('update:modelValue', 'SQL')
    await flushPromises()

    expect(convert).toHaveBeenCalledWith('SQL', expect.objectContaining({
      computedColumns: expect.any(Array),
    }))
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.find('[data-test="etl-convert-confirm"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="etl-convert-sql"]').text()).toContain('SELECT id')

    await wrapper.find('[data-test="etl-convert-confirm-yes"]').trigger('click')
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')?.[0]?.[0]).toEqual(converted.route?.etl)
    expect(wrapper.emitted('converted')?.[0]?.[0]).toEqual(converted)
  })

  it('T07 转换被阻止：直接展示服务端问题，不出现确认，也不修改原配置', async () => {
    const convert = vi.fn().mockResolvedValue({
      route: null,
      normalizedSql: null,
      problems: [{
        code: 'E405',
        field: 'SELECT',
        message: 'SQL 投影未覆盖目标写入列：qty、c_out',
        suggestion: '在 SELECT 中覆盖所有目标写入列，或用 * 展开源表全部列后再确认',
      }],
    } satisfies EtlConvertResult)
    const wrapper = mountPanel({}, { convert })

    const group = wrapper.findComponent({ name: 'ElRadioGroup' })
    group.vm.$emit('update:modelValue', 'SQL')
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.emitted('converted')).toBeUndefined()
    expect(wrapper.find('[data-test="etl-convert-confirm"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="etl-mode-problems"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('E405')
    expect(wrapper.text()).toContain('qty、c_out')
  })

  it('T07 SQL → 构建器：同样先转换后确认，取消时不更新任何配置', async () => {
    const converted: EtlConvertResult = {
      route: {
        sourceTable: 'db.orders',
        sinkTable: 'db.orders',
        columns: [{ sourceColumn: 'id', sinkColumn: 'id' }],
        etl: { computedColumns: [] },
      },
      normalizedSql: 'SELECT id FROM db.orders',
      problems: [],
    }
    const convert = vi.fn().mockResolvedValue(converted)
    const wrapper = mountPanel(
      { computedColumns: [], inputMode: 'SQL', sqlText: 'SELECT id FROM db.orders' },
      { convert },
    )

    const group = wrapper.findComponent({ name: 'ElRadioGroup' })
    group.vm.$emit('update:modelValue', 'BUILDER')
    await flushPromises()
    expect(convert).toHaveBeenCalledWith('BUILDER', expect.anything())
    expect(wrapper.find('[data-test="etl-convert-confirm"]').exists()).toBe(true)

    await wrapper.find('[data-test="etl-convert-confirm-no"]').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.emitted('converted')).toBeUndefined()
  })

  it('GL6：启用行过滤时必须明确写「不可观测」，不能留空让人以为正常', async () => {
    const wrapper = mountPanel({
      filter: {
        expression: {
          type: 'binary',
          operator: 'GT',
          left: { type: 'column', name: 'qty' },
          right: { type: 'literal', kind: 'number', value: '0' },
        },
      },
    })
    const notice = wrapper.find('[data-test="etl-filter-observability"]')
    expect(notice.exists()).toBe(true)
    expect(notice.text()).toContain('不可观测')
    // 必须给替代口径，而不是只抛一句"不支持"
    expect(notice.text()).toContain('核对结论')
  })

  it('GL6：没有过滤条件时不显示该声明（避免噪音）', async () => {
    const wrapper = mountPanel({ filter: undefined as never })
    expect(wrapper.find('[data-test="etl-filter-observability"]').exists()).toBe(false)
  })
})
