import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { describe, expect, it } from 'vitest'
import HealthPanel from '@/components/HealthPanel.vue'
import type { HealthData } from '@/types/health'

const health: HealthData = {
  status: 'UP',
  application: 'dataark-server',
  version: '0.1.0',
  profile: 'local',
  javaVersion: '21.0.11',
  startedAt: '2026-11-23T11:00:00Z',
  uptimeSeconds: 42,
}

function render(props: Record<string, unknown>) {
  return mount(HealthPanel, {
    props: {
      loading: false,
      health: null,
      errorMessage: '',
      traceId: '',
      checkedAt: '',
      ...props,
    },
    global: { plugins: [ElementPlus] },
  })
}

describe('HealthPanel', () => {
  it('加载中显示骨架屏，不显示任何“成功”信息', () => {
    const wrapper = render({ loading: true })

    expect(wrapper.find('[data-test="health-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="health-status"]').exists()).toBe(false)
  })

  it('成功态展示后端真实字段与 traceId', () => {
    const wrapper = render({ health, traceId: 'trace-0001', checkedAt: '2026/11/23 19:10:00' })

    expect(wrapper.get('[data-test="health-status"]').text()).toBe('UP')
    expect(wrapper.get('[data-test="health-version"]').text()).toBe('0.1.0')
    expect(wrapper.get('[data-test="health-trace-id"]').text()).toBe('trace-0001')
    expect(wrapper.text()).toContain('dataark-server')
    expect(wrapper.text()).toContain('42 秒')
  })

  it('失败态展示错误原因，而不是空白页或假成功', () => {
    const wrapper = render({ errorMessage: '无法连接后端服务，请确认 dataark-server 已启动且端口可达' })

    expect(wrapper.find('[data-test="health-error"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('无法连接后端服务')
    expect(wrapper.find('[data-test="health-status"]').exists()).toBe(false)
  })

  it('点击“重新检测”向父组件抛出 refresh 事件', async () => {
    const wrapper = render({ health })
    const button = wrapper.get('[data-test="health-refresh"]')

    await button.trigger('click')

    expect(wrapper.emitted('refresh')).toHaveLength(1)
  })
})
