import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as datasourceApi from '@/api/datasources'
import * as metadataApi from '@/api/metadata'
import * as queryApi from '@/api/query'
import QueryResultGrid from '@/components/QueryResultGrid.vue'
import SqlConsolePanel from '@/components/SqlConsolePanel.vue'
import TableDataPanel from '@/components/TableDataPanel.vue'
import type { QueryResult } from '@/types/query'

/**
 * 数据浏览与只读查询的组件测试（ADR-0042）。
 *
 * 重点不在"能渲染表格"，而在三件容易做错的事：
 * 1. `NULL` 必须与空串区分（都渲染成空，用户就分不清"没填"和"填了空"）；
 * 2. 截断必须显式提示（少给了数据却不说，用户会拿残缺结果做决定）；
 * 3. 分页/排序参数必须真的传给后端（否则"翻页"只是前端假动作）。
 */
vi.mock('@/api/query', () => ({
  browseTableRows: vi.fn(),
  runReadOnlyQuery: vi.fn(),
}))

vi.mock('@/api/datasources', () => ({
  getDataSource: vi.fn(),
}))

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn(),
  readTableSchema: vi.fn(),
}))

// 用 vi.hoisted 让 mock 工厂能引用同一个可变对象：不同用例可以改 query 模拟"从任务页带着参数跳进来"
const routeMock = vi.hoisted(() => ({
  params: { id: 'ds_1' } as Record<string, string>,
  query: {} as Record<string, string>,
}))

vi.mock('vue-router', () => ({
  useRoute: () => routeMock,
  useRouter: () => ({ push: vi.fn() }),
}))

const browseMock = vi.mocked(queryApi.browseTableRows)
const runMock = vi.mocked(queryApi.runReadOnlyQuery)

function result(overrides: Partial<QueryResult> = {}): QueryResult {
  return {
    columns: [
      { name: 'id', type: 'BIGINT' },
      { name: 'name', type: 'VARCHAR' },
      { name: 'amount', type: 'DECIMAL' },
    ],
    rows: [
      ['9007199254740992', 'alice', '100.50'],
      [2, null, '0.00'],
    ],
    rowCount: 2,
    truncated: false,
    elapsedMs: 12,
    warnings: [],
    ...overrides,
  }
}

// 每个组件一个具体类型的 mount 辅助：props 由组件自己约束，比 Record<string, unknown> 更严，
// 也避免"随手多传一个不存在的 prop 也能过"的假通过
async function renderGrid(props: { result: QueryResult | null; loading?: boolean; emptyText?: string }) {
  const wrapper = mount(QueryResultGrid, { props, global: { plugins: [ElementPlus] } })
  await flushPromises()
  return wrapper
}

async function renderDataPanel(props: { datasourceId: string; table: string }) {
  const wrapper = mount(TableDataPanel, { props, global: { plugins: [ElementPlus] } })
  await flushPromises()
  return wrapper
}

async function mountBrowse(options: { tables?: string[] } = {}) {
  vi.mocked(datasourceApi.getDataSource).mockResolvedValue({
    id: 'ds_1',
    name: 'loop-mysql-源',
    type: 'MYSQL',
    host: 'mysql',
    port: 3306,
    database: 'ark_demo',
  } as never)
  vi.mocked(metadataApi.listTables).mockResolvedValue(
    (options.tables ?? ['orders']).map((name) => ({ name })),
  )
  vi.mocked(metadataApi.readTableSchema).mockResolvedValue({
    database: 'ark_demo',
    table: 'orders',
    columns: [],
    indexes: [],
  } as never)
  browseMock.mockResolvedValue(result())

  const { default: DataSourceBrowseView } = await import('@/views/DataSourceBrowseView.vue')
  const wrapper = mount(DataSourceBrowseView, { global: { plugins: [ElementPlus] } })
  await flushPromises()
  return wrapper
}

async function renderConsole(props: { datasourceId: string; table?: string }) {
  const wrapper = mount(SqlConsolePanel, { props, global: { plugins: [ElementPlus] } })
  await flushPromises()
  // 编辑器是 defineAsyncComponent（二级懒加载），等它真正加载出来再断言
  await vi.waitFor(() => expect(wrapper.find('.cm-editor').exists()).toBe(true))
  return wrapper
}

describe('QueryResultGrid', () => {
  it('NULL 渲染为斜体标记，与空串区分', async () => {
    const wrapper = await renderGrid({
      result: result({
        rows: [
          ['1', null, '1.00'],
          ['2', '', '2.00'],
        ],
        rowCount: 2,
      }),
    })

    const nulls = wrapper.findAll('[data-test="cell-null"]')
    expect(nulls).toHaveLength(1)
    expect(nulls[0].text()).toBe('NULL')
    // 空串仍是空文本，不会出现 NULL 标记
    expect(wrapper.findAll('[data-test="cell-null"]')).toHaveLength(1)
  })

  it('截断告警显示在表格上方', async () => {
    const wrapper = await renderGrid({
      result: result({ truncated: true, warnings: ['仅返回前 2 行（单次上限 2 行）'] }),
    })

    const warnings = wrapper.findAll('[data-test="query-warning"]')
    expect(warnings).toHaveLength(1)
    expect(warnings[0].text()).toContain('仅返回前 2 行')
  })

  it('没有结果时显示空态而不是空表格', async () => {
    const wrapper = await renderGrid({ result: null, emptyText: '该表当前没有数据' })
    expect(wrapper.find('[data-test="query-empty"]').text()).toContain('该表当前没有数据')
  })
})

describe('TableDataPanel', () => {
  beforeEach(() => {
    browseMock.mockReset()
    browseMock.mockResolvedValue(result())
  })

  it('首屏按默认分页取数，并展示页信息', async () => {
    const wrapper = await renderDataPanel({ datasourceId: 'ds_1', table: 'orders' })

    expect(browseMock).toHaveBeenCalledTimes(1)
    expect(browseMock.mock.calls[0][2]).toMatchObject({ limit: 100, offset: 0 })
    expect(wrapper.get('[data-test="rows-page-info"]').text()).toContain('第 1 页')
  })

  it('下一页把 offset 传给后端（不是前端假翻页）', async () => {
    // 本页行数等于页大小，"下一页"才是可点的（后端用多取一行判断是否还有数据）
    browseMock.mockResolvedValue(result({ rowCount: 100 }))
    const wrapper = await renderDataPanel({ datasourceId: 'ds_1', table: 'orders' })

    await wrapper.get('[data-test="rows-next"]').trigger('click')
    await flushPromises()

    expect(browseMock).toHaveBeenCalledTimes(2)
    expect(browseMock.mock.calls[1][2]).toMatchObject({ offset: 100 })
    expect(wrapper.get('[data-test="rows-page-info"]').text()).toContain('第 2 页')
  })

  it('排序：点一次 ASC、再点 DESC、第三次取消', async () => {
    const wrapper = await renderDataPanel({ datasourceId: 'ds_1', table: 'orders' })
    const panel = wrapper.vm as unknown as { sortBy: (column: string) => void }

    panel.sortBy('id')
    await flushPromises()
    expect(browseMock.mock.calls.at(-1)?.[2]).toMatchObject({ orderBy: 'id', order: 'ASC' })

    panel.sortBy('id')
    await flushPromises()
    expect(browseMock.mock.calls.at(-1)?.[2]).toMatchObject({ orderBy: 'id', order: 'DESC' })

    panel.sortBy('id')
    await flushPromises()
    expect(browseMock.mock.calls.at(-1)?.[2]).not.toHaveProperty('orderBy')
  })

  it('查询失败时展示错误而不是空表', async () => {
    browseMock.mockRejectedValue(new Error('连接失败'))
    const wrapper = await renderDataPanel({ datasourceId: 'ds_1', table: 'orders' })

    expect(wrapper.find('[data-test="rows-error"]').exists()).toBe(true)
  })
})

describe('SqlConsolePanel', () => {
  beforeEach(() => {
    runMock.mockReset()
    runMock.mockResolvedValue(result())
    browseMock.mockReset()
    browseMock.mockResolvedValue(result())
    vi.mocked(metadataApi.listTables).mockResolvedValue(
    [{ name: 'orders' }],
  )
    vi.mocked(metadataApi.readTableSchema).mockResolvedValue({
      database: 'ark_demo',
      table: 'orders',
      columns: [{ name: 'id' }, { name: 'user_name' }],
      indexes: [],
    } as never)
    sessionStorage.clear()
  })

  /** 往真实 CodeMirror 里"输入"：直接驱动 v-model，等价于用户敲字后组件 emit 的值。 */
  async function typeSql(wrapper: Awaited<ReturnType<typeof renderConsole>>, text: string) {
    wrapper.findComponent({ name: 'SqlEditor' }).vm.$emit('update:modelValue', text)
    await flushPromises()
  }

  it('切到某张表时预填一句 SELECT（仅当用户还没写过）', async () => {
    const wrapper = await renderConsole({ datasourceId: 'ds_1', table: 'orders' })

    expect(wrapper.get('.cm-content').text()).toContain('SELECT * FROM `orders`')
  })

  it('已有内容时切表不覆盖用户的 SQL', async () => {
    const wrapper = await renderConsole({ datasourceId: 'ds_1', table: 'orders' })
    await typeSql(wrapper, 'SELECT 1')

    await wrapper.setProps({ table: 'users' })
    await flushPromises()

    expect(wrapper.get('.cm-content').text()).toBe('SELECT 1')
  })

  it('执行只读语句并渲染结果，同时写入本地历史', async () => {
    const wrapper = await renderConsole({ datasourceId: 'ds_1', table: 'orders' })
    await wrapper.get('[data-test="sql-run"]').trigger('click')
    await flushPromises()

    expect(runMock).toHaveBeenCalledWith('ds_1', { sql: 'SELECT * FROM `orders` LIMIT 100' })
    expect(wrapper.find('[data-test="sql-history-open"]').exists()).toBe(true)
  })

  it('编辑器触发 run（Ctrl+Enter）也会执行', async () => {
    const wrapper = await renderConsole({ datasourceId: 'ds_1', table: 'orders' })
    wrapper.findComponent({ name: 'SqlEditor' }).vm.$emit('run')
    await flushPromises()

    expect(runMock).toHaveBeenCalledTimes(1)
  })

  it('错误信息原样展示（含后端说明），结果被清空', async () => {
    runMock.mockRejectedValue(new Error('只允许只读查询（SELECT / WITH / SHOW / DESC / EXPLAIN）'))
    const wrapper = await renderConsole({ datasourceId: 'ds_1' })
    await typeSql(wrapper, 'DELETE FROM orders')

    await wrapper.get('[data-test="sql-run"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="sql-error"]').text()).toContain('只允许只读查询')
    expect(wrapper.find('[data-test="query-grid"]').exists()).toBe(false)
  })

  it('空语句不执行（按钮禁用）', async () => {
    const wrapper = await renderConsole({ datasourceId: 'ds_1' })
    await typeSql(wrapper, '   ')
    await wrapper.get('[data-test="sql-run"]').trigger('click')
    await flushPromises()

    expect(runMock).not.toHaveBeenCalled()
  })

  it('SQL 里出现的表会自动加载列信息（补全需要）', async () => {
    vi.useFakeTimers()
    try {
      const wrapper = await renderConsole({ datasourceId: 'ds_1' })
      await typeSql(wrapper, 'SELECT * FROM users')
      vi.advanceTimersByTime(600)
      await flushPromises()

      expect(metadataApi.readTableSchema).toHaveBeenCalledWith('ds_1', 'users')
    } finally {
      vi.useRealTimers()
    }
  })
})

describe('DataSourceBrowseView（页签切换与内容保留）', () => {
  it('点 SQL 页签会切到控制台（不是只高亮标题）', async () => {
    // 回归背景：el-tabs 用 :model-value 而不接 @update:model-value 时，
    // 页签标题会高亮但内容不切换，用户以为"SQL 页打不开"
    const wrapper = await mountBrowse()
    const sqlTab = wrapper.findAll('.el-tabs__item').find((item) => item.text() === 'SQL')
    expect(sqlTab).toBeTruthy()
    await sqlTab!.trigger('click')
    await vi.waitFor(() => expect(wrapper.find('[data-test="sql-editor"]').exists()).toBe(true))
    // v-show 的语义就是内联 display；VTU 的 isVisible() 不看内联样式，直接断言 DOM 更准
    expect((wrapper.get('[data-test="pane-sql"]').element as HTMLElement).style.display).not.toBe('none')
  })

  it('URL 带 ?table= 时直接落在那张表（从任务页跳过来不用再找）', async () => {
    routeMock.query = { table: 'users', tab: 'data' }
    try {
      const wrapper = await mountBrowse({ tables: ['orders', 'users'] })
      await flushPromises()

      expect(wrapper.get('[data-test="browse-table-users"]').classes()).toContain('active')
      expect(metadataApi.readTableSchema).toHaveBeenCalledWith('ds_1', 'users')
    } finally {
      routeMock.query = {}
    }
  })

  it('URL 指的表不存在时退回第一张（不信任外部参数）', async () => {
    routeMock.query = { table: 'not_exist' }
    try {
      const wrapper = await mountBrowse()
      await flushPromises()

      expect(wrapper.get('[data-test="browse-table-orders"]').classes()).toContain('active')
    } finally {
      routeMock.query = {}
    }
  })

  it('没点过 SQL 页签时不加载编辑器（二级懒加载）', async () => {
    const wrapper = await mountBrowse()
    await flushPromises()

    // 页面已就绪（表列表已加载），但控制台/编辑器还没挂载
    expect(wrapper.find('[data-test="pane-sql"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="sql-editor"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="sql-run"]').exists()).toBe(false)

    const sqlTab = wrapper.findAll('.el-tabs__item').find((item) => item.text() === 'SQL')!
    await sqlTab.trigger('click')
    await vi.waitFor(() => expect(wrapper.find('[data-test="sql-editor"]').exists()).toBe(true))
  })

  it('切走再切回来，SQL 文本与查询结果都还在（核心诉求）', async () => {
    const wrapper = await mountBrowse()

    // 切到 SQL，写一句并执行
    const tab = (label: string) => wrapper.findAll('.el-tabs__item').find((item) => item.text() === label)!
    await tab('SQL').trigger('click')
    await vi.waitFor(() => expect(wrapper.findComponent({ name: 'SqlEditor' }).exists()).toBe(true))
    wrapper.findComponent({ name: 'SqlEditor' }).vm.$emit('update:modelValue', 'SELECT id FROM orders')
    await flushPromises()
    await wrapper.get('[data-test="sql-run"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="query-grid"]').exists()).toBe(true)

    // 切到结构，再切回 SQL
    await tab('结构').trigger('click')
    await flushPromises()
    const paneSql = wrapper.get('[data-test="pane-sql"]').element as HTMLElement
    expect(paneSql.style.display).toBe('none')

    await tab('SQL').trigger('click')
    await flushPromises()

    // 文本与结果都应当保留：这正是 v-show 常驻挂载要保证的行为
    expect(paneSql.style.display).not.toBe('none')
    expect(wrapper.get('.cm-content').text()).toContain('SELECT id FROM orders')
    expect(wrapper.find('[data-test="query-grid"]').exists()).toBe(true)
  })
})
