import { ref } from 'vue'
import { brandAssetsFor } from '@/utils/brand'

/**
 * 主题（明暗 × 配色族）。
 *
 * 四个刻意的选择：
 * 1. **明暗用 `html.dark` 类而不是 CSS media query 单独成体系**：Element Plus 的暗色样式表就是按
 *    `html.dark` 写的（`element-plus/theme-chalk/dark/css-vars.css`），跟随它才能让组件一同变色，
 *    否则会出现「页面黑了、表格还是白的」；
 * 2. **配色族用 `html[data-palette]`**（ADR-0067）：`amber` 琥珀暖色（默认，既有品牌）与
 *    `blue` 同系蓝（与同系列产品同色系）。配色族只覆盖 `base.css` 的 token 与 EP 映射，
 *    不改变布局、组件皮肤与信息密度；
 * 3. **首次进入跟随系统**（只影响明暗）：用户没选过就尊重 `prefers-color-scheme`，选过就记住；
 *    配色族默认琥珀，不跟随系统（避免同一团队里不同人看到不同品牌色）；
 * 4. **只读写 localStorage 里两个键**：主题是纯本地偏好，不进后端、不进审计。
 */
const STORAGE_KEY = 'dataark.theme'
const PALETTE_KEY = 'dataark.palette'

export type ThemeName = 'light' | 'dark'
export type ThemePalette = 'amber' | 'blue'

/** 界面文案：琥珀为既有默认，蓝为同系列产品同色系。 */
export const PALETTE_LABELS: Record<ThemePalette, string> = {
  amber: '琥珀暖色',
  blue: '同系蓝',
}

const isDark = ref(false)
const palette = ref<ThemePalette>('amber')

function systemPrefersDark(): boolean {
  return typeof window !== 'undefined'
    && typeof window.matchMedia === 'function'
    && window.matchMedia('(prefers-color-scheme: dark)').matches
}

function apply(dark: boolean): void {
  isDark.value = dark
  if (typeof document === 'undefined') {
    return
  }
  document.documentElement.classList.toggle('dark', dark)
}

function applyPalette(next: ThemePalette): void {
  palette.value = next
  if (typeof document === 'undefined') {
    return
  }
  // 显式写属性（amber 也写）：CSS 里 :root 是琥珀默认值，属性只用于让状态可观测、可测试
  document.documentElement.setAttribute('data-palette', next)
  syncBrandAssets(next)
}

/**
 * 浏览器标签页图标跟随配色族（ADR-0067 补充）：
 * 页面内产品标志由组件按 palette 渲染，这里负责 index.html 里的 favicon / apple-touch-icon。
 * 找不到 link 时静默跳过（组件测试环境没有 index.html）。
 */
function syncBrandAssets(next: ThemePalette): void {
  const assets = brandAssetsFor(next)
  const setHref = (selector: string, href: string): void => {
    document.querySelectorAll<HTMLLinkElement>(selector).forEach((link) => {
      link.setAttribute('href', href)
    })
  }
  setHref('link[rel="icon"][sizes="32x32"]', assets.favicon32)
  setHref('link[rel="icon"][sizes="64x64"]', assets.favicon64)
  setHref('link[rel="apple-touch-icon"]', assets.appleTouchIcon)
}

function readStorage(key: string): string | null {
  try {
    return window.localStorage.getItem(key)
  } catch {
    // 隐私模式可能禁用 localStorage：读失败就退回默认偏好
    return null
  }
}

function writeStorage(key: string, value: string): void {
  try {
    window.localStorage.setItem(key, value)
  } catch {
    // 存不了就只在本次会话生效，不影响功能
  }
}

/**
 * 在挂载前调用，避免「先白后黑」/「先琥珀后蓝」的闪烁。
 */
export function initTheme(): void {
  const savedTheme = readStorage(STORAGE_KEY)
  apply(savedTheme === 'dark' || (savedTheme === null && systemPrefersDark()))
  applyPalette(readStorage(PALETTE_KEY) === 'blue' ? 'blue' : 'amber')
}

export function useTheme() {
  function toggleTheme(): void {
    const next = !isDark.value
    apply(next)
    writeStorage(STORAGE_KEY, next ? 'dark' : 'light')
  }

  function setPalette(next: ThemePalette): void {
    applyPalette(next)
    writeStorage(PALETTE_KEY, next)
  }

  function togglePalette(): void {
    setPalette(palette.value === 'blue' ? 'amber' : 'blue')
  }

  return { isDark, palette, toggleTheme, togglePalette, setPalette }
}
