<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { APP_NAME_EN, APP_NAME_ZH, APP_VERSION } from '@/constants'
import { useAuth } from '@/composables/useAuth'
import { useTheme } from '@/composables/useTheme'
import { brandAssetsFor } from '@/utils/brand'
import { notifySuccess } from '@/utils/feedback'

/**
 * 应用外壳（B12 起负责登录态展示）。
 *
 * 登录页不显示导航与用户区：未登录时展示菜单等于暗示「这些页面能进」。
 *
 * 视觉结构（2026-12 视觉升级）：
 *   顶部 2px 品牌线 → 页头（品牌 + 五项一级导航 + 配色族/主题/用户）
 *   → 内容区（单滚动容器，与页头同宽同边距）→ 页脚（版本与环境说明）
 * 层级只靠一条发丝线与一层顺色表面表达，不使用通栏渐变或悬浮投影。
 * 配色族（琥珀暖色 / 同系蓝）只换 token，不改变导航结构与信息密度（ADR-0067）。
 */
const auth = useAuth()
const router = useRouter()
const route = useRoute()
const loggingOut = ref(false)
const { isDark, palette, toggleTheme, togglePalette } = useTheme()
/** 品牌标志随配色族切换：琥珀族用原图标，同系蓝用蓝橙同步标志（ADR-0067 补充） */
const brand = computed(() => brandAssetsFor(palette.value))

const onLoginPage = computed(() => route.name === 'login')
const showShell = computed(() => auth.isAuthenticated.value && !onLoginPage.value)
/** 运维中心是 /ops/* 一组页面，导航的激活态按前缀判定 */
const isOps = computed(() => route.path.startsWith('/ops'))
const roleLabel = computed(() => {
  const role = auth.currentUser.value?.role
  if (role === 'ADMIN') return '管理员'
  if (role === 'OPERATOR') return '操作员'
  if (role === 'VIEWER') return '只读'
  return ''
})
/** 头像取显示名/用户名首字符：比默认图标更有「谁在操作」的辨识度 */
const avatarText = computed(() => {
  const name = auth.currentUser.value?.displayName || auth.currentUser.value?.username || ''
  return name.trim().charAt(0).toUpperCase() || '·'
})

onMounted(async () => {
  // 刷新页面后用 /auth/me 校验 token 是否仍然有效（服务端可能已过期/被撤销）
  if (auth.isAuthenticated.value) {
    await auth.refresh()
  }
})

async function onLogout() {
  loggingOut.value = true
  try {
    await auth.logout()
    notifySuccess('已退出登录')
    await router.replace({ name: 'login' })
  } finally {
    loggingOut.value = false
  }
}
</script>

<template>
  <el-config-provider :locale="zhCn">
    <div class="app-shell">
      <!-- 键盘用户的第一站：跳过导航直达主内容（屏幕阅读器与 Tab 都会先命中它） -->
      <a class="skip-link" href="#da-main">跳到主内容</a>

      <header class="app-header">
        <div class="app-header-inner">
          <router-link to="/overview" class="brand" :aria-label="`${APP_NAME_ZH} ${APP_NAME_EN} 首页`">
            <span class="brand-mark" aria-hidden="true">
              <img :src="brand.mark" alt="" width="34" height="34" decoding="async" />
            </span>
            <span class="brand-text">
              <span class="brand-title">
                {{ APP_NAME_ZH }}<small>{{ APP_NAME_EN }}</small>
              </span>
              <span class="brand-sub">MySQL → Apache Doris 实时同步管理</span>
            </span>
          </router-link>
          <nav v-if="showShell" class="app-nav" aria-label="主导航">
            <router-link to="/overview" class="nav-link">运行总览</router-link>
            <router-link to="/tasks" class="nav-link">同步任务</router-link>
            <router-link to="/datasources" class="nav-link">数据源</router-link>
            <router-link to="/migration" class="nav-link">Kettle 迁移</router-link>
            <!-- 运维中心是 /ops/* 一整组，用路径前缀判定激活态（exact-active 只认单个路径） -->
            <router-link
              to="/ops/environment"
              class="nav-link"
              :class="{ 'router-link-exact-active': isOps }"
              data-test="nav-ops"
            >
              运维中心
            </router-link>
          </nav>
          <div class="header-tools">
            <!-- 配色族切换：琥珀暖色（默认）/ 同系蓝。与明暗正交，两个按钮各管一件事 -->
            <button
              class="theme-toggle palette-toggle"
              type="button"
              :aria-label="palette === 'blue' ? '切换到琥珀暖色主题' : '切换到同系蓝主题'"
              :title="palette === 'blue' ? '切换到琥珀暖色主题' : '切换到同系蓝主题'"
              data-test="app-palette"
              @click="togglePalette"
            >
              <span class="palette-swatch" aria-hidden="true"></span>
              <span class="theme-toggle__text">{{ palette === 'blue' ? '同系蓝' : '琥珀' }}</span>
            </button>
            <!-- 主题开关放在登录态之外：未登录时若已是深色，也必须有办法切回浅色 -->
            <button
              class="theme-toggle"
              type="button"
              :aria-pressed="isDark"
              :aria-label="isDark ? '切换到浅色模式' : '切换到深色模式'"
              :title="isDark ? '切换到浅色模式' : '切换到深色模式'"
              data-test="app-theme"
              @click="toggleTheme"
            >
              <span class="theme-toggle__glyph" aria-hidden="true">{{ isDark ? '☀' : '☾' }}</span>
              <span class="theme-toggle__text">{{ isDark ? '浅色' : '深色' }}</span>
            </button>
            <div v-if="showShell" class="app-user" data-test="app-user">
              <span class="user-avatar" aria-hidden="true">{{ avatarText }}</span>
              <span class="user-meta">
                <span class="user-name">
                  {{ auth.currentUser.value?.displayName || auth.currentUser.value?.username }}
                </span>
                <span v-if="roleLabel" class="user-role">{{ roleLabel }}</span>
              </span>
              <el-button link type="primary" :loading="loggingOut" data-test="app-logout" @click="onLogout">
                退出
              </el-button>
            </div>
            <el-tag v-else effect="plain" type="info" data-test="app-version">v{{ APP_VERSION }}</el-tag>
          </div>
        </div>
      </header>

      <main id="da-main" class="app-main">
        <router-view v-slot="{ Component }">
          <!-- 页面切换：160ms 淡入上移。mode=out-in 避免两个页面同时占位导致高度抖动 -->
          <transition name="page" mode="out-in">
            <component :is="Component" :key="route.name" />
          </transition>
        </router-view>
      </main>

      <footer class="app-footer">
        <span class="footer-brand">{{ APP_NAME_ZH }} · {{ APP_NAME_EN }}</span>
        <span class="footer-sep" aria-hidden="true">·</span>
        <span class="footer-version">v{{ APP_VERSION }}</span>
        <span class="footer-sep" aria-hidden="true">·</span>
        <span>本仓库不包含任何生产地址或凭据</span>
      </footer>
    </div>
  </el-config-provider>
</template>

<style scoped>
/*
 * 外壳从「文档滚动」改为「视口框 + 单滚动容器」：
 * 页头/页脚固定占位，只有 .app-main 滚动。这样：
 * 1. 导航常驻，长表格里翻到第 200 行也还能切页，不用先滚回顶部；
 * 2. 页面内可以放心用 height:100% / flex:1 让表格填满剩余高度（父级高度已确定）；
 * 3. 全站不会出现「页面滚动条 + 表格滚动条」两条滚动条互相打架。
 */
.app-shell {
  position: relative;
  height: 100vh;
  height: 100dvh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--da-bg);
}

/*
 * 顶部 2px 品牌线：石墨 → 琥珀的极短渐变，只在页面最顶端出现一次。
 * 这是整套视觉里唯一的「装饰性渐变」，作用是让产品有可识别的封面。
 */
.app-shell::before {
  content: '';
  position: absolute;
  inset: 0 0 auto 0;
  height: 2px;
  z-index: 10;
  background: linear-gradient(90deg, var(--da-brand-ink) 0%, var(--da-brand-ink) 38%, var(--da-accent) 100%);
}

.skip-link {
  position: absolute;
  left: -9999px;
  top: 0;
  z-index: 3000;
  padding: 8px 14px;
  background: var(--da-surface);
  color: var(--el-color-primary);
  border: 1px solid var(--el-color-primary);
  border-radius: var(--da-radius-sm);
}

.skip-link:focus-visible {
  left: 12px;
  top: 8px;
}

.app-header {
  flex: none;
  background: var(--da-surface);
  border-bottom: 1px solid var(--da-border);
}

/* 页头内容与内容区同宽同边距：否则右侧导航与表格列左右对不齐 */
.app-header-inner {
  display: flex;
  align-items: stretch;
  gap: var(--da-space-4);
  height: var(--da-header-h);
  max-width: var(--da-content-max);
  margin: 0 auto;
  padding: 0 var(--da-gutter-x);
}

/* ── 品牌 ─────────────────────────────────────────────────────── */
.brand {
  display: flex;
  flex: none;
  align-items: center;
  gap: 10px;
  min-width: 0;
  text-decoration: none;
  color: inherit;
}

/*
 * 品牌标做成「应用图标」：浅色托盘 + 发丝线 + 内阴影。
 * 图标本身是深色图形，直接放在深色页头上会糊成一块，
 * 给它一个亮底托盘后，浅色/深色主题下都成立（这也是 macOS/Windows 图标托盘的常见做法）。
 * 托盘与图标都随配色族切换：琥珀族暖白托盘 + 原图标，同系蓝冷白托盘 + 蓝橙同步标志。
 */
.brand-mark {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  border: 1px solid var(--da-border);
  background: var(--da-icon-tile);
  box-shadow: var(--da-shadow-xs), inset 0 1px 0 rgba(255, 255, 255, 0.9);
  overflow: hidden;
  transition: transform var(--da-dur) var(--da-ease), box-shadow var(--da-dur) var(--da-ease);
}

.brand:hover .brand-mark {
  transform: translateY(-1px);
  box-shadow: var(--da-shadow-sm);
}

.brand-mark img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.brand-text {
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 1px;
  min-width: 0;
}

.brand-title {
  display: flex;
  align-items: baseline;
  gap: 6px;
  font-size: 15px;
  font-weight: var(--da-weight-semibold);
  line-height: 1.2;
  letter-spacing: var(--da-tracking-tight);
  color: var(--da-text-strong);
  white-space: nowrap;
}

.brand-title small {
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-medium);
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--da-text-faint);
}

/* 副标题在 1280 以下会被挤成两行，直接按容器宽度裁掉——它是品牌说明，不是操作依据 */
.brand-sub {
  overflow: hidden;
  font-size: var(--da-font-2xs);
  line-height: 1.3;
  color: var(--da-text-muted);
  white-space: nowrap;
  text-overflow: ellipsis;
}

/* ── 主导航 ───────────────────────────────────────────────────── */
/*
 * 导航做成「页头下方一条下划帧」而不是胶囊按钮组：
 * 胶囊在密集工具里会和按钮抢视觉，下划线只表达"当前在哪一节"。
 */
.app-nav {
  display: flex;
  align-items: stretch;
  gap: 2px;
  margin-left: auto;
  min-width: 0;
  overflow-x: auto;
  scrollbar-width: none;
}

.app-nav::-webkit-scrollbar {
  display: none;
}

.nav-link {
  position: relative;
  display: inline-flex;
  flex: none;
  align-items: center;
  padding: 0 12px;
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-medium);
  line-height: 1.5;
  color: var(--da-text-muted);
  text-decoration: none;
  white-space: nowrap;
  transition: color var(--da-dur-fast) var(--da-ease);
}

/* 下划线指示器：默认 scaleX(0)，hover/激活时展开 —— 位移不改变布局，不会引起抖动 */
.nav-link::after {
  content: '';
  position: absolute;
  left: 10px;
  right: 10px;
  bottom: 0;
  height: 2px;
  border-radius: 2px 2px 0 0;
  background: var(--da-accent);
  transform: scaleX(0);
  transform-origin: center bottom;
  transition: transform var(--da-dur) var(--da-ease), opacity var(--da-dur) var(--da-ease);
  opacity: 0;
}

.nav-link:hover {
  color: var(--da-text-strong);
}

.nav-link:hover::after {
  transform: scaleX(0.5);
  opacity: 0.4;
}

.nav-link.router-link-exact-active {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

.nav-link.router-link-exact-active::after {
  transform: scaleX(1);
  opacity: 1;
}

/* ── 右侧工具区 ───────────────────────────────────────────────── */
.header-tools {
  display: flex;
  flex: none;
  align-items: center;
  gap: var(--da-space-2);
  margin-left: auto;
}

/* 有导航时工具区紧贴导航；没有导航（登录页）时自己顶到右边 */
.app-nav + .header-tools {
  margin-left: 0;
}

/*
 * 主题开关：用原生 button 而不是 el-button —— 它需要 aria-pressed 语义，
 * 而 EP 的按钮会把 aria 属性透传到内部，读屏时变成一个「按下的按钮」而不是「开/关」。
 */
.theme-toggle {
  display: inline-flex;
  flex: none;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 9px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: transparent;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  font-family: inherit;
  cursor: pointer;
  transition: border-color var(--da-dur-fast) var(--da-ease), color var(--da-dur-fast) var(--da-ease),
    background-color var(--da-dur-fast) var(--da-ease);
}

.theme-toggle:hover {
  border-color: var(--da-border-strong);
  background: var(--da-surface-2);
  color: var(--da-text-strong);
}

.theme-toggle__glyph {
  font-size: 13px;
  line-height: 1;
}

/* 配色族色点：当前品牌强调色，随 data-palette 自动变化（不写死颜色） */
.palette-swatch {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: var(--da-accent);
  box-shadow: 0 0 0 2px var(--da-accent-soft);
}

.app-user {
  display: flex;
  flex: none;
  align-items: center;
  gap: var(--da-space-2);
  padding-left: var(--da-space-3);
  border-left: 1px solid var(--da-border);
  font-size: var(--da-font-base);
}

/* 头像：石墨底 + 亮字，和主按钮同一色系，比彩色头像克制 */
.user-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: var(--da-cta-bg);
  color: var(--da-cta-fg);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  line-height: 1;
}

.user-meta {
  display: flex;
  flex-direction: column;
  justify-content: center;
  line-height: 1.2;
  min-width: 0;
}

.user-name {
  overflow: hidden;
  max-width: 12em;
  color: var(--da-text-strong);
  font-weight: var(--da-weight-medium);
  white-space: nowrap;
  text-overflow: ellipsis;
}

.user-role {
  font-size: var(--da-font-2xs);
  color: var(--da-text-muted);
}

/* ── 内容区 ───────────────────────────────────────────────────── */
.app-main {
  flex: 1;
  min-height: 0;
  width: 100%;
  max-width: var(--da-content-max);
  margin: 0 auto;
  padding: var(--da-gutter-y) var(--da-gutter-x) var(--da-space-4);
  overflow-y: auto;
  overflow-x: hidden;
  /* 滚动内容不要顶到竖向滚动条上 */
  scrollbar-gutter: stable;
}

/* 页面切换过渡（配合 <transition name="page">） */
.page-enter-active {
  transition: opacity var(--da-dur-slow) var(--da-ease-out), transform var(--da-dur-slow) var(--da-ease-out);
}

.page-leave-active {
  transition: opacity var(--da-dur-fast) var(--da-ease), transform var(--da-dur-fast) var(--da-ease);
}

.page-enter-from {
  opacity: 0;
  transform: translateY(6px);
}

.page-leave-to {
  opacity: 0;
  transform: translateY(-3px);
}

/* ── 页脚 ─────────────────────────────────────────────────────── */
.app-footer {
  display: flex;
  flex: none;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: var(--da-footer-h);
  padding: 0 var(--da-gutter-x);
  border-top: 1px solid var(--da-border);
  background: var(--da-surface);
  font-size: var(--da-font-2xs);
  color: var(--da-text-faint);
}

.footer-brand {
  color: var(--da-text-muted);
  font-weight: var(--da-weight-medium);
}

.footer-version {
  font-family: var(--da-font-mono);
  font-variant-numeric: tabular-nums;
}

.footer-sep {
  color: var(--da-border-strong);
}

/* 窄屏（<1180）：页头品牌说明让位给导航，避免挤压成三行 */
@media (max-width: 1180px) {
  .brand-sub {
    display: none;
  }
}

@media (max-width: 900px) {
  .app-header-inner {
    padding: 0 var(--da-space-3);
    gap: var(--da-space-2);
  }

  .brand-text {
    display: none;
  }

  .theme-toggle__text {
    display: none;
  }

  .app-main {
    padding: var(--da-space-3);
  }

  .app-footer {
    display: none;
  }
}
</style>
