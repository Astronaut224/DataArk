import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as api from '@/api/datasources'
import { listTables } from '@/api/metadata'
import { confirmDanger, notifyError } from '@/utils/feedback'
import DataSourceListView from '@/views/DataSourceListView.vue'
import type { DataSource } from '@/types/datasource'

vi.mock('@/api/datasources', () => ({
  listDataSources: vi.fn(),
  createDataSource: vi.fn(),
  updateDataSource: vi.fn(),
  deleteDataSource: vi.fn(),
  testConnection: vi.fn(),
  testStoredDataSource: vi.fn(),
}))

vi.mock('@/api/metadata', () => ({
  listTables: vi.fn().mockResolvedValue([]),
  readTableSchema: vi.fn(),
}))

vi.mock('@/utils/feedback', () => ({
  confirmDanger: vi.fn(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  errorMessage: (error: unknown, fallback = '操作失败') =>
    error instanceof Error && error.message ? error.message : fallback,
}))

const listMock = vi.mocked(api.listDataSources)
const createMock = vi.mocked(api.createDataSource)
const updateMock = vi.mocked(api.updateDataSource)
const deleteMock = vi.mocked(api.deleteDataSource)
const testInlineMock = vi.mocked(api.testConnection)
const testStoredMock = vi.mocked(api.testStoredDataSource)
const confirmMock = vi.mocked(confirmDanger)

function row(overrides: Partial<DataSource> = {}): DataSource {
  return {
    id: 'ds_1',
    name: '业务库',
    type: 'MYSQL',
    host: '127.0.0.1',
    port: 3306,
    database: 'demo',
    username: 'reader',
    status: 'UNKNOWN',
    configVersion: 1,
    createdAt: '2026-11-24T00:00:00Z',
    updatedAt: '2026-11-24T00:00:00Z',
    secretConfigured: true,
    ...overrides,
  }
}

function successfulTest(success = true) {
  return {
    success,
    summary: success ? '连接测试通过（MySQL 8.0.36）' : '连接测试失败（TCP 连通性）',
    steps: [
      { name: 'TCP 连通性', status: success ? ('PASS' as const) : ('FAIL' as const), detail: '端口不可达', durationMs: 3 },
      { name: 'JDBC 认证与查询', status: 'SKIPPED' as const, detail: '前置步骤失败', durationMs: 0 },
    ],
    checkedAt: '2026-11-24T00:00:00Z',
  }
}

function render() {
  return mount(DataSourceListView, { global: { plugins: [ElementPlus] } })
}

async function openCreate(wrapper: ReturnType<typeof render>) {
  await wrapper.get('[data-test="ds-create"]').trigger('click')
  await flushPromises()
  // 等表单项真正挂载后再交互，避免“字段未注册导致校验直接通过”的假象
  await wrapper.get('[data-test="ds-name"]')
  await flushPromises()
}

async function fill(wrapper: ReturnType<typeof render>, values: Record<string, string>) {
  for (const [selector, value] of Object.entries(values)) {
    await wrapper.get(selector).setValue(value)
  }
}

describe('DataSourceListView', () => {
  beforeEach(() => {
    listMock.mockReset().mockResolvedValue([])
    createMock.mockReset().mockResolvedValue(row())
    updateMock.mockReset().mockResolvedValue(row())
    deleteMock.mockReset().mockResolvedValue(undefined)
    testInlineMock.mockReset().mockResolvedValue(successfulTest())
    testStoredMock.mockReset().mockResolvedValue(successfulTest())
    confirmMock.mockReset().mockResolvedValue(true)
    vi.mocked(notifyError).mockReset()
  })

  it('加载后渲染列表真实字段，状态映射为中文标签', async () => {
    listMock.mockResolvedValue([row({ status: 'UP', lastCheckedAt: '2026-11-24T02:00:00Z' })])

    const wrapper = render()
    await flushPromises()

    expect(wrapper.text()).toContain('业务库')
    expect(wrapper.text()).toContain('127.0.0.1:3306')
    expect(wrapper.text()).toContain('可用')
    expect(wrapper.text()).toContain('reader')
  })

  it('必填项为空时点击保存不会调用后端', async () => {
    const wrapper = render()
    await flushPromises()
    await openCreate(wrapper)

    await wrapper.get('[data-test="ds-submit"]').trigger('click')
    await flushPromises()

    expect(createMock).not.toHaveBeenCalled()
  })

  it('新建提交时按表单构造负载（MYSQL 不带 httpPort）', async () => {
    const wrapper = render()
    await flushPromises()
    await openCreate(wrapper)

    await fill(wrapper, {
      '[data-test="ds-name"]': '新库',
      '[data-test="ds-host"]': '10.0.0.5',
      '[data-test="ds-username"]': 'reader',
      '[data-test="ds-password"]': 'S3cret!',
    })
    await wrapper.get('[data-test="ds-submit"]').trigger('click')
    await flushPromises()

    expect(createMock).toHaveBeenCalledTimes(1)
    const payload = createMock.mock.calls[0][0]
    expect(payload).toMatchObject({
      name: '新库',
      type: 'MYSQL',
      host: '10.0.0.5',
      username: 'reader',
      password: 'S3cret!',
    })
    expect(payload.httpPort).toBeUndefined()
    // 密码只在提交负载中出现，不应出现在渲染文本里
    expect(wrapper.text()).not.toContain('S3cret!')
  })

  it('编辑时密码留空：更新负载不含 password，也不会泄露原密码', async () => {
    listMock.mockResolvedValue([row()])
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="ds-row-edit"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-test="ds-submit"]').trigger('click')
    await flushPromises()

    expect(updateMock).toHaveBeenCalledTimes(1)
    const [id, payload] = updateMock.mock.calls[0]
    expect(id).toBe('ds_1')
    expect(payload.password).toBeUndefined()
  })

  it('弹窗内“测试连接”：编辑且未改密码时使用已保存凭据，并展示步骤结果', async () => {
    listMock.mockResolvedValue([row()])
    testStoredMock.mockResolvedValue(successfulTest(false))
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="ds-row-edit"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-test="ds-dialog-test"]').trigger('click')
    await flushPromises()

    expect(testStoredMock).toHaveBeenCalledWith('ds_1')
    expect(testInlineMock).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('连接测试失败')
    expect(wrapper.text()).toContain('TCP 连通性')
    expect(wrapper.text()).toContain('跳过')
  })

  it('行内测试会刷新列表并显示结果', async () => {
    listMock.mockResolvedValue([row()])
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="ds-row-test"]').trigger('click')
    await flushPromises()

    expect(testStoredMock).toHaveBeenCalledWith('ds_1')
    expect(listMock).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('连接测试通过')
  })

  it('弹窗内测试已保存的数据源：结果会写回状态，列表必须跟着刷新', async () => {
    listMock.mockResolvedValue([row()])
    testStoredMock.mockResolvedValue(successfulTest())
    const wrapper = render()
    await flushPromises()

    await wrapper.get('[data-test="ds-row-edit"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-test="ds-dialog-test"]').trigger('click')
    await flushPromises()

    expect(testStoredMock).toHaveBeenCalledWith('ds_1')
    // 初次加载 + 测试后刷新：否则"测试通过"但列表仍是旧状态（现场 2026-12-04 反馈）
    expect(listMock).toHaveBeenCalledTimes(2)
    // 已落库的测试不该再提示"不写入列表状态"
    expect(wrapper.find('[data-test="ds-test-not-persisted"]').exists()).toBe(false)
  })

  it('新建弹窗内测试：只是临时试连，不写状态，并明说不写入列表', async () => {
    const wrapper = render()
    await flushPromises()
    await openCreate(wrapper)
    await fill(wrapper, {
      '[data-test="ds-name"]': '新库',
      '[data-test="ds-host"]': '10.0.0.5',
      '[data-test="ds-username"]': 'reader',
      '[data-test="ds-password"]': 'S3cret!',
    })

    await wrapper.get('[data-test="ds-dialog-test"]').trigger('click')
    await flushPromises()

    expect(testInlineMock).toHaveBeenCalledTimes(1)
    expect(testStoredMock).not.toHaveBeenCalled()
    // 只有初次加载：临时测试不落库，也就不该刷新列表
    expect(listMock).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="ds-test-not-persisted"]').exists()).toBe(true)
  })

  it('删除需二次确认：取消则不调用接口，确认后删除并刷新', async () => {
    listMock.mockResolvedValue([row()])
    const wrapper = render()
    await flushPromises()

    confirmMock.mockResolvedValue(false)
    await wrapper.get('[data-test="ds-row-delete"]').trigger('click')
    await flushPromises()
    expect(deleteMock).not.toHaveBeenCalled()

    confirmMock.mockResolvedValue(true)
    await wrapper.get('[data-test="ds-row-delete"]').trigger('click')
    await flushPromises()

    expect(deleteMock).toHaveBeenCalledWith('ds_1')
    expect(listMock).toHaveBeenCalledTimes(2)
  })

  it('点击「结构」打开表结构弹窗并加载表列表', async () => {
    listMock.mockResolvedValue([row()])
    const tablesMock = vi.mocked(listTables)
    tablesMock.mockClear().mockResolvedValue([{ name: 'orders', type: 'BASE TABLE' }])

    const wrapper = render()
    await flushPromises()
    await wrapper.get('[data-test="ds-row-schema"]').trigger('click')
    await flushPromises()

    expect(tablesMock).toHaveBeenCalledWith('ds_1')
    expect(wrapper.find('[data-test="schema-dialog"]').exists()).toBe(true)
  })

  it('加载失败时提示错误而不是展示空白成功页', async () => {
    listMock.mockRejectedValue(new Error('无法连接后端服务'))
    const wrapper = render()
    await flushPromises()

    expect(vi.mocked(notifyError)).toHaveBeenCalledWith('无法连接后端服务')
    expect(wrapper.text()).toContain('暂无数据源')
  })

  it('新建时打开「快照不加锁」：负载带 snapshotLockingMode=NONE', async () => {
    const wrapper = render()
    await flushPromises()
    await openCreate(wrapper)

    await fill(wrapper, {
      '[data-test="ds-name"]': '免 RELOAD 库',
      '[data-test="ds-host"]': '10.0.0.6',
      '[data-test="ds-username"]': 'reader',
      '[data-test="ds-password"]': 'S3cret!',
    })
    // el-switch 渲染的是 checkbox input；切到 true 表示「不加锁」
    await wrapper.get('[data-test="ds-snapshot-locking"] input').setValue(true)
    await wrapper.get('[data-test="ds-submit"]').trigger('click')
    await flushPromises()

    expect(createMock).toHaveBeenCalledTimes(1)
    expect(createMock.mock.calls[0][0]).toMatchObject({ snapshotLockingMode: 'NONE' })
  })

  it('列表把「快照不加锁」标出来（权限受限现场需要一眼可见）', async () => {
    listMock.mockResolvedValue([row({ snapshotLockingMode: 'NONE' })])

    const wrapper = render()
    await flushPromises()

    expect(wrapper.find('[data-test="ds-no-lock-ds_1"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('快照不加锁')
  })

  it('CDC 预检 WARN：展示缺失权限、binlog 结论与可复制的 GRANT 语句', async () => {
    listMock.mockResolvedValue([row()])
    testStoredMock.mockResolvedValue({
      success: true,
      summary: '连接可用，但 CDC 前置条件有 2 项需处理（MySQL 8.0.46）',
      serverVersion: 'MySQL 8.0.46',
      checkedAt: '2026-11-24T00:00:00Z',
      steps: [
        { name: 'TCP 连通性', status: 'PASS', detail: '可建连', durationMs: 2 },
        { name: 'JDBC 认证与查询', status: 'PASS', detail: 'SELECT 1 通过', durationMs: 5 },
        { name: 'CDC 权限预检', status: 'WARN', detail: '缺少 REPLICATION CLIENT', durationMs: 4 },
        { name: 'binlog 配置预检', status: 'WARN', detail: '不满足 log_bin=OFF', durationMs: 3 },
      ],
      cdcReadiness: {
        privileges: [
          {
            privilege: 'REPLICATION CLIENT',
            state: 'MISSING',
            required: true,
            purpose: '读取 binlog 位点',
            evidence: '实测被拒',
          },
        ],
        binlogChecks: [
          {
            variable: 'log_bin',
            actual: 'OFF',
            expected: 'ON',
            severity: 'BLOCKER',
            needsRestart: true,
            remedy: '在 my.cnf 加 log_bin=ON 后重启 mysqld',
          },
        ],
        grantStatements: ["GRANT REPLICATION CLIENT ON *.* TO `reader`@`%`;"],
        blockers: ['账号缺少 REPLICATION CLIENT（读取 binlog 位点）'],
        notes: ['DBA 不肯给 RELOAD 时，可开启「快照不加锁」。'],
      },
    })

    const wrapper = render()
    await flushPromises()
    await wrapper.get('[data-test="ds-row-test"]').trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('需处理')
    expect(wrapper.text()).toContain('CDC 前置条件')
    expect(wrapper.text()).toContain('缺失')
    expect(wrapper.text()).toContain('log_bin')
    expect(wrapper.text()).toContain('需重启 mysqld')
    expect(wrapper.get('[data-test="cdc-grants"]').text()).toContain('GRANT REPLICATION CLIENT')
  })
})
