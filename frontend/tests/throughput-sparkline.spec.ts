import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import ThroughputSparkline from '@/components/ThroughputSparkline.vue'

/**
 * 吞吐趋势折线图（V0.3.3）。
 *
 * 手写 SVG 的好处就是这些断言能直接做：ECharts 画在 canvas 上，
 * 测试只能截图对比，既慢又脆。
 */
describe('ThroughputSparkline 吞吐趋势', () => {
  const pts = [
    { bucket: '2026-12-02T00:00:00Z', rows: 1 },
    { bucket: '2026-12-02T01:00:00Z', rows: 11 },
    { bucket: '2026-12-02T02:00:00Z', rows: 0 },
    { bucket: '2026-12-02T03:00:00Z', rows: 5 },
  ]

  it('每个采样点画一个圆点，折线点数与数据一致', () => {
    const wrapper = mount(ThroughputSparkline, { props: { points: pts } })

    const dots = wrapper.findAll('[data-test^="throughput-dot-"]')
    expect(dots.length).toBe(pts.length)

    const line = wrapper.get('[data-test="throughput-line"]')
    // attributes() 的返回类型是 string | undefined，这里显式兜底，避免 noUncheckedIndexedAccess 下报错
    const coordCount = (line.attributes('points') ?? '').trim().split(/\s+/).length
    expect(coordCount).toBe(pts.length)
  })

  it('没有数据时给出说明，而不是画一条空折线', () => {
    const wrapper = mount(ThroughputSparkline, { props: { points: [] } })

    expect(wrapper.find('[data-test="throughput-empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="throughput-line"]').exists()).toBe(false)
  })

  it('rows 全为 0 时不除零：仍然渲染出点，且不产生 NaN 坐标', () => {
    const zero = pts.map((p) => ({ ...p, rows: 0 }))
    const wrapper = mount(ThroughputSparkline, { props: { points: zero } })

    const line = wrapper.get('[data-test="throughput-line"]')
    expect(line.attributes('points')).not.toContain('NaN')
    expect(wrapper.findAll('[data-test^="throughput-dot-"]').length).toBe(zero.length)
  })

  it('峰值写进提示：运维要能直接用这个数判断吞吐量级', () => {
    const wrapper = mount(ThroughputSparkline, { props: { points: pts } })
    expect(wrapper.text()).toContain('峰值 11 行/小时')
  })

  it('单点数据不炸（没有分母为 0 的插值）', () => {
    const single = { bucket: '2026-12-02T01:00:00Z', rows: 11 }
    const wrapper = mount(ThroughputSparkline, { props: { points: [single] } })
    const line = wrapper.get('[data-test="throughput-line"]')
    expect(line.attributes('points')).not.toContain('NaN')
  })
})
