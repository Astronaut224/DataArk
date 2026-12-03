import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import LiveBadge from '@/components/LiveBadge.vue'

/**
 * 自动刷新徽标（V0.4）。
 *
 * 这个组件看着只是个小标签，但它承担的是"别骗人"：自动刷新会让页面看起来很活，
 * 所以必须同时说清「多久刷一次」「上次刷到几点」「是不是正在失败」。
 */
function render(props: Record<string, unknown> = {}) {
  return mount(LiveBadge, { props })
}

describe('LiveBadge', () => {
  it('正常工作：显示节奏与上次更新时间', () => {
    const wrapper = render({ intervalMs: 10_000, lastUpdatedAt: new Date(2026, 11, 2, 13, 5, 7) })

    expect(wrapper.get('[data-test="live-badge-label"]').text()).toBe('自动 10s')
    expect(wrapper.get('[data-test="live-badge-time"]').text()).toBe('更新 13:05:07')
  })

  it('分钟级间隔用 m 而不是裸毫秒数', () => {
    const wrapper = render({ intervalMs: 60_000 })
    expect(wrapper.get('[data-test="live-badge-label"]').text()).toBe('自动 1m')
  })

  it('暂停：文案改成"已暂停"，并提示点击恢复', () => {
    const wrapper = render({ intervalMs: 5000, paused: true })

    expect(wrapper.get('[data-test="live-badge-label"]').text()).toBe('自动刷新已暂停')
    expect(wrapper.get('[data-test="live-badge-toggle"]').text()).toBe('恢复')
    expect(wrapper.classes()).toContain('is-paused')
    // 暂停时不应该还在"转"，否则看起来像是在跑
    expect(wrapper.find('.is-spinning').exists()).toBe(false)
  })

  it('降级：连刷失败时说"实时已降级"，而不是继续假装 10s', () => {
    const wrapper = render({ intervalMs: 10_000, degraded: true })

    expect(wrapper.get('[data-test="live-badge-label"]').text()).toBe('实时已降级')
    expect(wrapper.classes()).toContain('is-degraded')
    expect(wrapper.get('[data-test="live-badge-toggle"]').attributes('title'))
      .toContain('数据可能不是最新的')
  })

  it('页面在后台：不显示"暂停"（那是用户的动作），但也不转', () => {
    const wrapper = render({ intervalMs: 10_000, suspended: true })

    expect(wrapper.get('[data-test="live-badge-label"]').text()).toBe('页面在后台')
    expect(wrapper.find('.is-spinning').exists()).toBe(false)
  })

  it('没有更新时间时不渲染时间片段（首次加载前）', () => {
    const wrapper = render({ intervalMs: 3000, lastUpdatedAt: null })
    expect(wrapper.find('[data-test="live-badge-time"]').exists()).toBe(false)
  })

  it('点击触发 toggle 事件（由父组件决定暂停/恢复）', async () => {
    const wrapper = render({ intervalMs: 3000 })
    await wrapper.get('[data-test="live-badge-toggle"]').trigger('click')
    expect(wrapper.emitted('toggle')).toHaveLength(1)
  })
})
