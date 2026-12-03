<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { APP_NAME_EN, APP_NAME_ZH, APP_VERSION } from '@/constants'
import { useAuth } from '@/composables/useAuth'
import { useTheme } from '@/composables/useTheme'
import { notifySuccess } from '@/utils/feedback'

/**
 * 应用外壳（B12 起负责登录态展示）。
 *
 * 登录页不显示导航与用户区：未登录时展示菜单等于暗示「这些页面能进」。
 */
const auth = useAuth()
const router = useRouter()
const route = useRoute()
const loggingOut = ref(false)
const { isDark, toggleTheme } = useTheme()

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
          <div class="brand">
            <span class="brand-mark" aria-hidden="true">DA</span>
            <div class="brand-text">
              <h1>{{ APP_NAME_ZH }} <small>{{ APP_NAME_EN }}</small></h1>
              <p>MySQL → Apache Doris 轻量级数据同步管理平台</p>
            </div>
          </div>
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
            <span aria-hidden="true">{{ isDark ? '☀' : '☾' }}</span>
            {{ isDark ? '浅色' : '深色' }}
          </button>
          <div v-if="showShell" class="app-user" data-test="app-user">
            <span class="user-name">
              {{ auth.currentUser.value?.displayName || auth.currentUser.value?.username }}
              <el-tag v-if="roleLabel" size="small" effect="plain" type="info">{{ roleLabel }}</el-tag>
            </span>
            <el-button link type="primary" :loading="loggingOut" data-test="app-logout" @click="onLogout">
              退出登录
            </el-button>
          </div>
          <el-tag v-else effect="plain" type="info" data-test="app-version">v{{ APP_VERSION }}</el-tag>
        </div>
      </header>

      <main id="da-main" class="app-main">
        <router-view />
      </main>

      <footer class="app-footer">
        载数方舟（DataArk）· 本地开发基线 · 本仓库不包含任何生产地址或凭据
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
  height: 100vh;
  height: 100dvh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--da-bg);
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
  border-radius: 6px;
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

/* 页头内容与内容区同宽同边距：原来页头通栏、内容 1180 居中，右侧导航与表格列左右对不齐 */
.app-header-inner {
  display: flex;
  align-items: center;
  gap: var(--da-space-3);
  height: var(--da-header-h);
  max-width: var(--da-content-max);
  margin: 0 auto;
  padding: 0 var(--da-gutter-x);
}

.brand {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  min-width: 0;
}

.brand-mark {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: 8px;
  background: linear-gradient(135deg, #2f6bd8, #4da3ff);
  color: #fff;
  font-size: 12px;
  font-weight: 700;
  letter-spacing: 0.5px;
}

.brand-text {
  min-width: 0;
}

.brand-text h1 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  line-height: 1.25;
  white-space: nowrap;
  color: var(--da-text-strong);
}

.brand-text h1 small {
  margin-left: 6px;
  font-size: var(--da-font-sm);
  font-weight: 500;
  color: var(--da-text-muted);
}

/* 副标题在 1280 以下会被挤成两行，直接按容器宽度裁掉——它是品牌说明，不是操作依据 */
.brand-text p {
  margin: 0;
  overflow: hidden;
  font-size: var(--da-font-sm);
  line-height: 1.3;
  color: var(--da-text-muted);
  white-space: nowrap;
  text-overflow: ellipsis;
}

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

.app-nav {
  display: flex;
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
  flex: none;
  padding: 5px 10px;
  border-radius: 6px;
  font-size: var(--da-font-base);
  line-height: 1.5;
  color: var(--da-text-muted);
  text-decoration: none;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.nav-link:hover {
  background: var(--el-fill-color-light);
  color: var(--da-text-strong);
}

.nav-link.router-link-exact-active {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-weight: 600;
}

/*
 * 主题开关：用原生 button 而不是 el-button —— 它需要 aria-pressed 语义，
 * 而 EP 的按钮会把 aria 属性透传到内部，读屏时变成一个「按下的按钮」而不是「开/关」。
 */
.theme-toggle {
  display: inline-flex;
  flex: none;
  align-items: center;
  gap: 4px;
  height: 28px;
  margin-left: auto;
  padding: 0 8px;
  border: 1px solid var(--da-border);
  border-radius: 6px;
  background: transparent;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  font-family: inherit;
  cursor: pointer;
}

.theme-toggle:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}

/* 有导航时开关不要抢走 margin-left:auto（导航自己顶到右边） */
.app-nav + .theme-toggle {
  margin-left: 0;
  margin-right: var(--da-space-2);
}

.app-user {
  display: flex;
  flex: none;
  align-items: center;
  gap: var(--da-space-2);
  font-size: var(--da-font-base);
}

.user-name {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
  color: var(--el-text-color-regular);
}

.app-footer {
  flex: none;
  height: var(--da-footer-h);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 0 var(--da-gutter-x);
  border-top: 1px solid var(--da-border);
  background: var(--da-surface);
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

/* 窄屏（<1100）：页头品牌说明让位给导航，避免挤压成三行 */
@media (max-width: 1100px) {
  .brand-text p {
    display: none;
  }
}

@media (max-width: 820px) {
  .app-header-inner {
    padding: 0 var(--da-space-3);
  }
  .brand-text {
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
