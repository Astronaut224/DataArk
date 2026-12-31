import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * 主题（明暗 × 配色族，ADR-0067）。
 *
 * 要守住的三件事：
 * 1. 配色族默认琥珀（既有品牌），不因用户首次进入而变化；
 * 2. 选择落 localStorage 并在 initTheme 时恢复（挂载前应用，避免闪一下）；
 * 3. 明暗与配色族正交：切深色不改变配色族，切配色族不改变明暗。
 */
vi.mock('vue-router', () => ({
  useRoute: () => ({ name: 'login', path: '/login' }),
  useRouter: () => ({ replace: vi.fn(), push: vi.fn() }),
}))

vi.mock('@/composables/useAuth', () => ({
  useAuth: () => ({
    isAuthenticated: { value: false },
    currentUser: { value: null },
    logout: vi.fn(),
    refresh: vi.fn(),
  }),
}))

import App from '@/App.vue'
import { initTheme, useTheme } from '@/composables/useTheme'
import { brandAssetsFor } from '@/utils/brand'

describe('主题配色族（ADR-0067）', () => {
  beforeEach(() => {
    localStorage.clear()
    document.documentElement.classList.remove('dark')
    document.documentElement.removeAttribute('data-palette')
    initTheme()
  })

  it('首次进入默认：浅色 + 琥珀配色族', () => {
    const { isDark, palette } = useTheme()
    expect(isDark.value).toBe(false)
    expect(palette.value).toBe('amber')
    expect(document.documentElement.getAttribute('data-palette')).toBe('amber')
    expect(document.documentElement.classList.contains('dark')).toBe(false)
  })

  it('切换配色族：写 html[data-palette] 并持久化，不影响明暗', () => {
    const { isDark, palette, togglePalette } = useTheme()
    togglePalette()
    expect(palette.value).toBe('blue')
    expect(document.documentElement.getAttribute('data-palette')).toBe('blue')
    expect(isDark.value).toBe(false)
    expect(localStorage.getItem('dataark.palette')).toBe('blue')

    togglePalette()
    expect(palette.value).toBe('amber')
    expect(document.documentElement.getAttribute('data-palette')).toBe('amber')
    expect(localStorage.getItem('dataark.palette')).toBe('amber')
  })

  it('明暗与配色族正交：切深色不改变配色族，切配色族不改变深色', () => {
    const { isDark, palette, togglePalette, toggleTheme } = useTheme()
    togglePalette()
    toggleTheme()
    expect(isDark.value).toBe(true)
    expect(palette.value).toBe('blue')
    expect(document.documentElement.classList.contains('dark')).toBe(true)
    expect(document.documentElement.getAttribute('data-palette')).toBe('blue')

    togglePalette()
    expect(isDark.value).toBe(true)
    expect(document.documentElement.getAttribute('data-palette')).toBe('amber')
  })

  it('initTheme 恢复上次选择（深色 + 同系蓝）', () => {
    localStorage.setItem('dataark.theme', 'dark')
    localStorage.setItem('dataark.palette', 'blue')
    initTheme()
    const { isDark, palette } = useTheme()
    expect(isDark.value).toBe(true)
    expect(palette.value).toBe('blue')
    expect(document.documentElement.classList.contains('dark')).toBe(true)
    expect(document.documentElement.getAttribute('data-palette')).toBe('blue')
  })

  it('非法配色值回退到琥珀，不让脏数据把主题变透明', () => {
    localStorage.setItem('dataark.palette', 'purple')
    initTheme()
    expect(useTheme().palette.value).toBe('amber')
    expect(document.documentElement.getAttribute('data-palette')).toBe('amber')
  })

  it('App 页头的配色族按钮真实切换 data-palette 与 localStorage', async () => {
    const wrapper = mount(App, {
      global: {
        plugins: [ElementPlus],
        stubs: { RouterView: true, RouterLink: { template: '<a><slot /></a>' } },
      },
    })
    const button = wrapper.get('[data-test="app-palette"]')
    expect(document.documentElement.getAttribute('data-palette')).toBe('amber')
    expect(wrapper.get('.brand-mark img').attributes('src')).toBe('/brand/dataark-mark.png')

    await button.trigger('click')
    await flushPromises()
    expect(document.documentElement.getAttribute('data-palette')).toBe('blue')
    expect(localStorage.getItem('dataark.palette')).toBe('blue')
    expect(button.text()).toContain('同系蓝')
    // 蓝色族使用蓝橙同步标志，而不是琥珀原图标
    expect(wrapper.get('.brand-mark img').attributes('src')).toBe('/brand/dataark-mark-blue.png')

    await button.trigger('click')
    await flushPromises()
    expect(document.documentElement.getAttribute('data-palette')).toBe('amber')
    expect(localStorage.getItem('dataark.palette')).toBe('amber')
    expect(wrapper.get('.brand-mark img').attributes('src')).toBe('/brand/dataark-mark.png')
  })

  it('品牌资产映射：琥珀族原图标 / 同系蓝蓝橙标志', () => {
    expect(brandAssetsFor('amber').mark).toBe('/brand/dataark-mark.png')
    expect(brandAssetsFor('blue').mark).toBe('/brand/dataark-mark-blue.png')
    expect(brandAssetsFor('blue').favicon32).toBe('/brand/favicon-32-blue.png')
    expect(brandAssetsFor('blue').appleTouchIcon).toBe('/brand/apple-touch-icon-blue.png')
  })

  it('浏览器标签页图标随配色族切换', () => {
    const makeLink = (rel: string, sizes?: string, href = '') => {
      const link = document.createElement('link')
      link.setAttribute('rel', rel)
      if (sizes) link.setAttribute('sizes', sizes)
      link.setAttribute('href', href)
      document.head.appendChild(link)
      return link
    }
    const l32 = makeLink('icon', '32x32', '/brand/favicon-32.png')
    const l64 = makeLink('icon', '64x64', '/brand/favicon-64.png')
    const apple = makeLink('apple-touch-icon', undefined, '/brand/apple-touch-icon.png')
    try {
      const { togglePalette } = useTheme()
      togglePalette()
      expect(l32.getAttribute('href')).toBe('/brand/favicon-32-blue.png')
      expect(l64.getAttribute('href')).toBe('/brand/favicon-64-blue.png')
      expect(apple.getAttribute('href')).toBe('/brand/apple-touch-icon-blue.png')

      togglePalette()
      expect(l32.getAttribute('href')).toBe('/brand/favicon-32.png')
      expect(l64.getAttribute('href')).toBe('/brand/favicon-64.png')
      expect(apple.getAttribute('href')).toBe('/brand/apple-touch-icon.png')
    } finally {
      l32.remove()
      l64.remove()
      apple.remove()
    }
  })
})
