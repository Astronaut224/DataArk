<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { useAuth } from '@/composables/useAuth'

/**
 * 运维中心的子导航。
 *
 * 三个子页同属一个一级入口，用页签式导航而不是再塞进顶栏——顶栏只有五个位置，
 * 把「运行环境/运行日志/审计日志」平铺上去会挤掉真正的业务入口。
 *
 * 审计日志只有 ADMIN 能查（后端强制 403），非管理员**不显示**这个页签：
 * 显示了却点进去 403，比不显示更糟。
 */
const route = useRoute()
const auth = useAuth()

const isAdmin = computed(() => auth.currentUser.value?.role === 'ADMIN')

const tabs = computed(() => [
  { name: 'ops-environment', label: '运行环境' },
  { name: 'ops-logs', label: '运行日志' },
  // B69：JM 重建后作业不会自己回来，这个页签是那个场景的入口
  { name: 'ops-recovery', label: '作业恢复' },
  // ADR-0066：运行时功能开关只有 ADMIN 能改（后端强制 403）；与审计/用户管理同一条约定
  ...(isAdmin.value ? [{ name: 'ops-features', label: '功能开关' }] : []),
  ...(isAdmin.value ? [{ name: 'ops-audit', label: '审计日志' }] : []),
  // 用户管理只有 ADMIN 能进（后端强制 403）：非管理员不显示页签，
  // 显示了却点进去 403 比不显示更糟（与审计日志同一条约定）
  ...(isAdmin.value ? [{ name: 'ops-users', label: '用户管理' }] : []),
  ...(isAdmin.value ? [{ name: 'ops-sso', label: '统一登录' }] : []),
])

/**
 * 当前激活的子页。
 *
 * 用 `route.name` 而不是路径前缀：三个子页是平级关系，页签名和路由名一一对应。
 * 取不到路由上下文时（组件单测里独立挂载）退回空串，不抛错——
 * 否则任何一个用到本组件的页面在隔离测试里都会直接失败。
 */
const active = computed(() => {
  try {
    return String(route?.name ?? '')
  } catch {
    return ''
  }
})
</script>

<template>
  <nav class="ops-tabs" aria-label="运维中心">
    <router-link
      v-for="tab in tabs"
      :key="tab.name"
      :to="{ name: tab.name }"
      class="ops-tab"
      :class="{ 'is-active': active === tab.name }"
      :data-test="`ops-tab-${tab.name}`"
    >
      {{ tab.label }}
    </router-link>
  </nav>
</template>

<style scoped>
/*
 * 子导航做成「分段条」而不是一排按钮。
 *
 * 改之前：每个页签是一块 6px 圆角的浅琥珀底块，六个页签并排时像六个按钮，
 * 与上方页头、下方白色面板抢层级——它只是「同一组视图」的切换器，不该看起来可提交。
 *
 * 改之后：一条贴地的基线 + 激活项 2px 琥珀下划线（与顶栏完全同一种激活语言），
 * 只靠字重与颜色变化表达选中。高度压到 30px，紧贴页头，不额外吃掉纵向空间。
 */
.ops-tabs {
  display: flex;
  flex: none;
  align-items: stretch;
  gap: 2px;
  /*
   * 基线用 inset box-shadow 而不是 border-bottom：
   * 这里是横向滚动容器（overflow-y: hidden 会裁掉溢出到盒子外的子元素），
   * 用 border 时激活态那 2px 琥珀条必须 `bottom: -1px` 才能压住它，正好被裁掉一半。
   * inset 阴影画在 padding box 内侧、且不随内容滚动，激活条 `bottom: 0` 就能完整覆盖它。
   */
  box-shadow: inset 0 -1px 0 var(--da-border);
  /* 窄屏横向滚动而不是换行：换行会把这条「一条线」的导航折成两行，破坏基线 */
  overflow-x: auto;
  overflow-y: hidden;
  white-space: nowrap;
  scrollbar-width: none;
  overscroll-behavior-x: contain;
}

/* 隐藏滚动条：页签本身已经是可点的指示器，再挂一条滚动条反而让页头变重 */
.ops-tabs::-webkit-scrollbar {
  display: none;
}

.ops-tab {
  position: relative;
  display: inline-flex;
  flex: none;
  align-items: center;
  height: 30px;
  padding: 0 var(--da-space-3);
  border-radius: var(--da-radius-sm) var(--da-radius-sm) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-medium);
  text-decoration: none;
  white-space: nowrap;
  transition: color var(--da-dur-fast) var(--da-ease),
    background-color var(--da-dur-fast) var(--da-ease);
}

.ops-tab:hover {
  background: var(--da-surface-2);
  color: var(--da-text-strong);
}

.ops-tab.is-active {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

/*
 * 激活下划线盖住基线：激活项底边 2px 琥珀条正好覆盖那条 1px 发丝线，
 * 视觉上「这条线在这一格变成了琥珀」，与顶栏导航的激活态一致。
 */
.ops-tab.is-active::after {
  content: '';
  position: absolute;
  right: var(--da-space-1);
  bottom: 0;
  left: var(--da-space-1);
  height: 2px;
  border-radius: 2px 2px 0 0;
  background: var(--da-accent);
}

.ops-tab:focus-visible {
  outline-offset: -2px;
}
</style>
