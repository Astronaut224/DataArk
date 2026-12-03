import { ref } from 'vue'

/**
 * 主题（浅色 / 深色）。
 *
 * 三个刻意的选择：
 * 1. **用 `html.dark` 类而不是 CSS media query 单独成体系**：Element Plus 的暗色样式表就是按
 *    `html.dark` 写的（`element-plus/theme-chalk/dark/css-vars.css`），跟随它才能让组件一同变色，
 *    否则会出现「页面黑了、表格还是白的」；
 * 2. **首次进入跟随系统**：用户没选过就尊重 `prefers-color-scheme`，选过就记住，不被系统反复覆盖；
 * 3. **只读写 localStorage 里一个键**：主题是纯本地偏好，不进后端、不进审计。
 */
const STORAGE_KEY = 'dataark.theme'

export type ThemeName = 'light' | 'dark'

const isDark = ref(false)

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

/**
 * 在挂载前调用，避免「先白后黑」的闪烁。
 * localStorage 可能被隐私模式禁用，读失败就退回系统偏好。
 */
export function initTheme(): void {
  let saved: string | null = null
  try {
    saved = window.localStorage.getItem(STORAGE_KEY)
  } catch {
    saved = null
  }
  apply(saved === 'dark' || (saved === null && systemPrefersDark()))
}

export function useTheme() {
  function toggleTheme(): void {
    const next = !isDark.value
    apply(next)
    try {
      window.localStorage.setItem(STORAGE_KEY, next ? 'dark' : 'light')
    } catch {
      // 存不了就只在本次会话生效，不影响功能
    }
  }

  return { isDark, toggleTheme }
}
