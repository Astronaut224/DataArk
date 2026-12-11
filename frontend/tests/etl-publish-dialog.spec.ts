import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import * as etlApi from '@/api/etl'
import EtlPublishDialog from '@/components/EtlPublishDialog.vue'
import type { EtlPublishView } from '@/types/etl'

/**
 * 规则变更发布向导（GL7 §6.3）的界面契约。
 *
 * 守三件事：
 * 1. **默认不改数据**：打开时默认选中「暂不发布」，绝不预选会改存量的策略；
 * 2. **风险由服务端判定**：高风险时必须勾选确认，否则提交按钮禁用；
 * 3. **不给"看起来成功"的假象**：预览失败要显示错误，而不是空白面板。
 */
vi.mock('@/api/etl', () => ({
  previewEtlPublish: vi.fn(),
  publishEtlRules: vi.fn(),
  getEtlPublishState: vi.fn(),
  validateEtl: vi.fn(),
  previewEtlImpact: vi.fn(),
  getEtlCapabilities: vi.fn(),
  isEtlDisabled: vi.fn(() => false),
}))

const previewMock = vi.mocked(etlApi.previewEtlPublish)
const publishMock = vi.mocked(etlApi.publishEtlRules)

function view(overrides: Partial<EtlPublishView> = {}): EtlPublishView {
  return {
    record: {
      id: 'preview',
      taskId: 'task_1',
      taskVersion: 2,
      strategy: 'HOLD',
      riskLevel: 'NONE',
      riskAcknowledged: false,
      mixedRules: false,
      decidedAt: '2026-12-11T00:00:00Z',
    },
    changes: [],
    mixed: false,
    mixedReason: '',
    estimate: null,
    ...overrides,
  }
}

function mountDialog() {
  return mount(EtlPublishDialog, {
    props: { modelValue: true, taskId: 'task_1' },
    global: { plugins: [ElementPlus] },
  })
}

describe('ETL 规则变更发布向导', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    previewMock.mockResolvedValue(view())
  })

  it('打开时默认选中「暂不发布」，并显示变更摘要', async () => {
    previewMock.mockResolvedValue(view({
      changes: [
        { scope: 'ods.orders', kind: 'COMPUTED_ADDED', severity: 'NORMAL',
          detail: '新增计算列 c_amount（存量行的该列不会自动回填）' },
      ],
    }))

    const wrapper = mountDialog()
    await flushPromises()

    const radios = wrapper.find('[data-test="publish-strategy"]')
    expect(radios.exists()).toBe(true)
    // 默认必须是"暂不发布"：绝不默认选会改数据的策略
    const checked = wrapper.findAll('input[type="radio"]').filter((item) => (item.element as HTMLInputElement).checked)
    expect(checked.length).toBe(1)
    expect(wrapper.text()).toContain('暂不发布')

    expect(wrapper.find('[data-test="publish-changes"]').text()).toContain('不会自动回填')
  })

  it('高风险变更未勾选确认时，提交按钮禁用', async () => {
    previewMock.mockResolvedValue(view({
      record: {
        id: 'preview', taskId: 'task_1', taskVersion: 2, strategy: 'HOLD',
        riskLevel: 'HIGH', riskAcknowledged: false, mixedRules: false,
        decidedAt: '2026-12-11T00:00:00Z',
      },
      changes: [
        { scope: 'ods.orders', kind: 'FILTER_TIGHTENED', severity: 'HIGH',
          detail: '行过滤条件变化：若收紧，目标端不满足新条件的行会被删除' },
      ],
    }))

    const wrapper = mountDialog()
    await flushPromises()

    const submit = wrapper.find('[data-test="publish-submit"]')
    expect(submit.attributes('disabled')).toBeDefined()

    // 勾选确认后才可提交
    await wrapper.find('[data-test="publish-ack"] input').setValue(true)
    expect(wrapper.find('[data-test="publish-submit"]').attributes('disabled')).toBeUndefined()
  })

  it('选择范围重算时必须填全三个字段才允许提交', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    const radios = wrapper.findAll('input[type="radio"]')
    // 第三个是"指定范围重算"
    await radios[2].setValue(true)
    await flushPromises()

    expect(wrapper.find('[data-test="publish-range"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="publish-submit"]').attributes('disabled')).toBeDefined()
  })

  it('提交成功后显示结果，且说明是否形成混合口径', async () => {
    publishMock.mockResolvedValue(view({
      record: {
        id: 'pub_1', taskId: 'task_1', taskVersion: 2, strategy: 'INCREMENTAL_ONLY',
        riskLevel: 'NONE', riskAcknowledged: false, mixedRules: true,
        decidedBy: 'admin', decidedAt: '2026-12-11T00:00:00Z',
      },
      mixed: true,
      mixedReason: '按「仅增量生效」发布了 v2',
    }))

    const wrapper = mountDialog()
    await flushPromises()
    await wrapper.find('[data-test="publish-submit"]').trigger('click')
    await flushPromises()

    const result = wrapper.find('[data-test="publish-result"]')
    expect(result.exists()).toBe(true)
    expect(result.text()).toContain('仅增量生效') // 服务端返回的策略标签
    expect(result.text()).toContain('两种口径')
  })

  it('预览失败要显式报错，不能留一个看起来正常的面板', async () => {
    previewMock.mockRejectedValue(new Error('读取失败'))

    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.find('[data-test="publish-error"]').text()).toContain('读取失败')
  })
})
