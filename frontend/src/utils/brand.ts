import type { ThemePalette } from '@/composables/useTheme'

/**
 * 品牌资产随配色族切换（ADR-0067 补充）。
 *
 * 原图标（石墨 + 琥珀）只适配琥珀暖色族；同系蓝族使用蓝橙同步标志，
 * 否则蓝色界面里放一枚琥珀图标会显得是「另一个产品」。
 * favicon 同步切换，避免浏览器标签页仍显示旧配色。
 */
export interface BrandAssets {
  /** 页头 / 登录页 / SSO 落地页的产品标志（透明底 768px） */
  mark: string
  favicon32: string
  favicon64: string
  faviconIco: string
  appleTouchIcon: string
}

const AMBER: BrandAssets = {
  mark: '/brand/dataark-mark.png',
  favicon32: '/brand/favicon-32.png',
  favicon64: '/brand/favicon-64.png',
  faviconIco: '/brand/favicon.ico',
  appleTouchIcon: '/brand/apple-touch-icon.png',
}

const BLUE: BrandAssets = {
  mark: '/brand/dataark-mark-blue.png',
  favicon32: '/brand/favicon-32-blue.png',
  favicon64: '/brand/favicon-64-blue.png',
  faviconIco: '/brand/favicon-blue.ico',
  appleTouchIcon: '/brand/apple-touch-icon-blue.png',
}

export function brandAssetsFor(palette: ThemePalette): BrandAssets {
  return palette === 'blue' ? BLUE : AMBER
}
