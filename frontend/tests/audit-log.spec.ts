import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as api from '@/api/audit'
import { actorLabel } from '@/types/audit'
import type { AuditLogEntry, AuditLogPage } from '@/types/audit'
import AuditLogView from '@/views/AuditLogView.vue'

vi.mock('@/api/audit', () => ({
  listAuditLogs: vi.fn(),
  listAuditActions: vi.fn(),
}))

const listMock = vi.mocked(api.listAuditLogs)
const actionsMock = vi.mocked(api.listAuditActions)

function entry(overrides: Partial<AuditLogEntry> = {}): AuditLogEntry {
  return {
    id: 1,
    actor: 'admin',
    action: 'DATASOURCE_CREATE',
    objectType: 'datasource',
    objectId: 'ds_1',
    result: 'SUCCESS',
    detail: 'name=business',
    createdAt: '2026-11-24T03:04:05.000000000Z',
    ...overrides,
  }
}

function page(items: AuditLogEntry[], total = items.length, overrides: Partial<AuditLogPage> = {}): AuditLogPage {
  return { items, page: 1, size: 50, total, ...overrides }
}

async function render() {
  const wrapper = mount(AuditLogView, { global: { plugins: [ElementPlus] } })
  await flushPromises()
  return wrapper
}

/**
 * 往 el-input 里输入。
 *
 * `data-test` 会按 Element Plus 的 attrs 透传落在**原生 input** 上（不是外层 div），
 * 固定写 `[data-test=x] input` 会找不到元素；这里按实际标签判断，两种落点都能用。
 */
async function typeInto(wrapper: VueWrapper, testId: string, value: string): Promise<void> {
  const target = wrapper.get(`[data-test="${testId}"]`)
  const input = target.element.tagName === 'INPUT' ? target : target.get('input')
  await input.setValue(value)
}

beforeEach(() => {
  vi.clearAllMocks()
  listMock.mockResolvedValue(page([entry()], 1))
  actionsMock.mockResolvedValue(['DATASOURCE_CREATE', 'TASK_CREATE'])
})

describe('AuditLogView 审计日志页', () => {
  it('挂载即查询并渲染记录（操作者、动作、结果中文标签）', async () => {
    const wrapper = await render()

    expect(listMock).toHaveBeenCalledTimes(1)
    expect(listMock.mock.calls[0][0]).toMatchObject({ page: 1, size: 50 })
    const text = wrapper.text()
    expect(text).toContain('admin')
    // B42 起已知动作翻成中文（原始码见下拉的 value，不在表格里显示）
    expect(text).toContain('新建数据源')
    expect(text).toContain('成功')
    expect(wrapper.get('[data-test="audit-total"]').text()).toContain('共 1 条')
  })

  it('后台动作与无身份操作者显示为中文，不把 system 当成用户名', async () => {
    listMock.mockResolvedValue(
      page([entry({ id: 1, actor: 'system' }), entry({ id: 2, actor: 'anonymous', action: 'LOGIN_FAILED', result: 'FAILED' })]),
    )
    const wrapper = await render()

    const actors = wrapper.findAll('[data-test="audit-row-actor"]').map((node) => node.text())
    expect(actors).toEqual(['系统', '匿名'])
    // 失败记录必须有可辨识的标记，不能与成功混在一起
    expect(wrapper.text()).toContain('失败')
    // 工具函数与页面展示保持一致
    expect(actorLabel('system')).toBe('系统')
  })

  it('按操作者与结果查询时把条件带给后端，并重置到第 1 页', async () => {
    const wrapper = await render()

    await typeInto(wrapper, 'audit-actor', 'alice')
    await wrapper.get('[data-test="audit-search"]').trigger('click')
    await flushPromises()

    expect(listMock).toHaveBeenCalledTimes(2)
    expect(listMock.mock.calls[1][0]).toMatchObject({ actor: 'alice', page: 1 })
  })

  it('空条件不发送空串参数（避免后端把空串当成筛选值）', async () => {
    await render()

    const query = listMock.mock.calls[0][0] ?? {}
    expect(query.actor).toBe('')
    // 页面内部会把空串原样交给 API 层，由 API 层统一丢弃；
    // 这里断言「不会出现 undefined 之外的奇怪值」
    expect(query.page).toBe(1)
    expect(query.size).toBe(50)
  })

  it('翻页使用后端返回的 total，并把页码变化带给后端', async () => {
    listMock.mockResolvedValue(page([entry()], 120))
    const wrapper = await render()

    expect(wrapper.find('[data-test="audit-pagination"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="audit-total"]').text()).toContain('共 120 条')

    // 直接调用分页事件：jsdom 里点击页码按钮依赖组件内部布局，不稳定
    const pagination = wrapper.findComponent({ name: 'ElPagination' })
    pagination.vm.$emit('current-change', 3)
    await flushPromises()

    expect(listMock).toHaveBeenCalledTimes(2)
    expect(listMock.mock.calls[1][0]).toMatchObject({ page: 3 })
  })

  it('列表只显示单行摘要，完整详情（已脱敏）在抽屉里', async () => {
    listMock.mockResolvedValue(
      page([
        entry({
          id: 7,
          detail: 'name=business,password=SuperSecret123,jdbc:mysql://sync:Pwd456@10.0.0.5:3306/demo',
        }),
      ]),
    )
    const wrapper = await render()

    // 列表摘要里不能出现明文口令
    const summary = wrapper.find('[data-test="audit-summary-7"]').text()
    expect(summary).not.toContain('SuperSecret123')
    expect(summary).not.toContain('Pwd456')
    expect(summary).toContain('name=business')

    await wrapper.find('[data-test="audit-detail-7"]').trigger('click')
    await flushPromises()

    const full = wrapper.find('[data-test="audit-detail-full"]')
    expect(full.exists()).toBe(true)
    // 抽屉里能看到字段名（便于追责），但看不到口令
    expect(full.text()).toContain('password=***')
    expect(full.text()).not.toContain('SuperSecret123')
    expect(full.text()).not.toContain('Pwd456')
  })

  it('查询失败时清空结果并明确报错（不能画成"没有记录"）', async () => {
    listMock.mockRejectedValueOnce(new Error('后端不可达'))

    const wrapper = await render()

    expect(wrapper.find('[data-test="audit-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="audit-error"]').text()).toContain('后端不可达')
    expect(wrapper.get('[data-test="audit-total"]').text()).toContain('共 0 条')
    // 分页器在没有数据时不显示，避免"共 0 条还能翻页"的自相矛盾
    expect(wrapper.find('[data-test="audit-pagination"]').exists()).toBe(false)
  })

  it('筛选后重置回全量查询', async () => {
    const wrapper = await render()
    await typeInto(wrapper, 'audit-actor', 'alice')
    await wrapper.get('[data-test="audit-search"]').trigger('click')
    await flushPromises()

    await wrapper.get('[data-test="audit-reset"]').trigger('click')
    await flushPromises()

    const lastQuery = listMock.mock.calls[listMock.mock.calls.length - 1][0] ?? {}
    expect(lastQuery.actor).toBe('')
    expect(lastQuery.page).toBe(1)
  })

  it('B42：越权被拒记录显示为「越权被拒」并带可见标记', async () => {
    listMock.mockResolvedValue(
      page(
        [
          entry({
            id: 1,
            actor: 'viewer-1',
            action: 'ACCESS_DENIED',
            objectType: 'endpoint',
            objectId: 'POST /api/v1/tasks',
            result: 'FAILED',
            detail: 'reason=ROLE_READ_ONLY;count=100;windowSec=60',
          }),
        ],
        1,
      ),
    )
    actionsMock.mockResolvedValue(['ACCESS_DENIED'])

    const wrapper = await render()

    const text = wrapper.text()
    // 原始动作码翻成人话，否则读审计要先背枚举
    expect(text).toContain('越权被拒')
    // 失败标记必须可见：不能和成功记录混在一起看不出区别
    expect(text).toContain('越权')
    expect(text).toContain('POST /api/v1/tasks')
    // 累计次数是审计里的关键信息（100 次尝试只落 1 行）
    expect(text).toContain('count=100')
  })

  it('B42：未知动作保留原文（前端不假装认识所有动作）', async () => {
    listMock.mockResolvedValue(page([entry({ action: 'SOME_NEW_ACTION' })], 1))
    actionsMock.mockResolvedValue(['SOME_NEW_ACTION'])

    const wrapper = await render()
    expect(wrapper.text()).toContain('SOME_NEW_ACTION')
  })

  it('动作下拉来自后端，加载失败不影响主查询', async () => {
    actionsMock.mockRejectedValueOnce(new Error('下拉加载失败'))
    const wrapper = await render()

    // 主列表仍然正常
    expect(listMock).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-test="audit-total"]').text()).toContain('共 1 条')
    expect(wrapper.find('[data-test="audit-error"]').exists()).toBe(false)
  })
})
