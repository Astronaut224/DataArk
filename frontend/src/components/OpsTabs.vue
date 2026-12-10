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
.ops-tabs {
  display: flex;
  flex: none;
  gap: 2px;
  padding-bottom: var(--da-space-1);
  border-bottom: 1px solid var(--da-border);
}

.ops-tab {
  padding: var(--da-space-1) var(--da-space-3);
  border-radius: 6px;
  color: var(--da-text-muted);
  font-size: var(--da-font-base);
  text-decoration: none;
}

.ops-tab:hover {
  background: var(--el-fill-color-light);
  color: var(--da-text-strong);
}

.ops-tab.is-active {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-weight: 600;
}
</style>
