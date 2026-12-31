import { createRouter, createWebHistory } from 'vue-router'
import { useAuth } from '@/composables/useAuth'
import { registerUnauthorizedHandler } from '@/api/http'

/**
 * 路由表（V0.3.0 信息架构）。
 *
 * 一级入口固定五个：运行总览 / 同步任务 / 数据源 / Kettle 迁移 / 运维中心。
 * 旧地址一律用 redirect 保留（外部书签、文档里的老链接不能 404）：
 *   `/`（原环境自检首页）→ `/overview`
 *   `/settings`（原引擎设置）→ `/ops/environment`
 *   `/audit`（原审计日志）→ `/ops/audit`
 *   `/migrations`（复数）→ `/migration`
 *
 * 所有业务页仍是懒加载：总览页会拉聚合接口，不该跟着登录页一起下载。
 */
const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { title: '登录', public: true },
    },
    {
      // 统一登录落地：身份源把浏览器带到这里，本页换票后跳转。
      // 必须 public——此时还没有 token，若走默认守卫会立刻被踢回登录页
      path: '/sso/landing',
      name: 'sso-landing',
      component: () => import('@/views/SsoLandingView.vue'),
      meta: { title: '统一登录', public: true },
    },
    {
      path: '/',
      redirect: { name: 'overview' },
    },
    {
      path: '/overview',
      name: 'overview',
      component: () => import('@/views/OverviewView.vue'),
      meta: { title: '运行总览' },
    },
    {
      path: '/tasks',
      name: 'tasks',
      component: () => import('@/views/TaskListView.vue'),
      meta: { title: '同步任务' },
    },
    {
      path: '/tasks/:id',
      name: 'task-detail',
      component: () => import('@/views/TaskDetailView.vue'),
      meta: { title: '任务详情' },
    },
    {
      path: '/datasources',
      name: 'datasources',
      // 按路由懒加载：数据源页面引入表单/表格组件，避免拖慢首屏
      component: () => import('@/views/DataSourceListView.vue'),
      meta: { title: '数据源' },
    },
    {
      path: '/datasources/:id/browse',
      name: 'datasource-browse',
      component: () => import('@/views/DataSourceBrowseView.vue'),
      meta: { title: '数据浏览' },
    },
    {
      path: '/migration',
      name: 'migration',
      component: () => import('@/views/MigrationView.vue'),
      meta: { title: 'Kettle 迁移' },
    },
    {
      // 旧路径兼容（V0.3.0 之前导航用的是复数形式）
      path: '/migrations',
      redirect: { name: 'migration' },
    },
    {
      path: '/ops',
      redirect: { name: 'ops-environment' },
    },
    {
      path: '/ops/environment',
      name: 'ops-environment',
      component: () => import('@/views/OpsEnvironmentView.vue'),
      meta: { title: '运行环境' },
    },
    {
      path: '/ops/logs',
      name: 'ops-logs',
      component: () => import('@/views/OpsLogsView.vue'),
      meta: { title: '运行日志' },
    },
    {
      // B69 / ADR-0057：JM 重建后的作业恢复（两步式：计划 → 启动）
      path: '/ops/recovery',
      name: 'ops-recovery',
      component: () => import('@/views/OpsRecoveryView.vue'),
      meta: { title: '作业恢复' },
    },
    {
      // ADR-0066：运行时功能开关（如 Flink SQL 流式任务），仅 ADMIN 可改
      path: '/ops/features',
      name: 'ops-features',
      component: () => import('@/views/OpsFeaturesView.vue'),
      meta: { title: '功能开关', adminOnly: true },
    },
    {
      path: '/ops/audit',
      name: 'ops-audit',
      component: () => import('@/views/AuditLogView.vue'),
      meta: { title: '审计日志', adminOnly: true },
    },
    {
      // 用户管理（P0b）：统一登录的白名单闸门就在这里勾，所以这一页不是可选项
      path: '/ops/users',
      name: 'ops-users',
      component: () => import('@/views/UserManagementView.vue'),
      meta: { title: '用户管理', adminOnly: true },
    },
    {
      // 统一登录配置（P1）：验票地址/密钥/自动建号，保存即生效
      path: '/ops/sso',
      name: 'ops-sso',
      component: () => import('@/views/SsoSettingsView.vue'),
      meta: { title: '统一登录', adminOnly: true },
    },
    {
      // 旧路径兼容：原「引擎设置」一级入口
      path: '/settings',
      redirect: { name: 'ops-environment' },
    },
    {
      // 旧路径兼容：原「审计日志」一级入口
      path: '/audit',
      redirect: { name: 'ops-audit' },
    },
    {
      path: '/:pathMatch(.*)*',
      redirect: { name: 'overview' },
    },
  ],
})

/**
 * 登录守卫（B12）。
 *
 * <p>默认**要求登录**（只有显式 `meta.public` 的页面放行）——漏配的后果是「该保护的没保护」，
 * 与安全的默认方向相反。后端同样有鉴权，前端守卫只是体验层，不作为唯一防线。
 *
 * <p>V0.3.0 追加：`adminOnly` 的页面（审计）对非 ADMIN 直接回总览，避免「点进去才 403」。
 */
router.beforeEach((to) => {
  const auth = useAuth()
  if (to.meta.public === true) {
    return true
  }
  if (!auth.isAuthenticated.value) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.meta.adminOnly === true && auth.currentUser.value?.role !== 'ADMIN') {
    return { name: 'overview' }
  }
  return true
})

router.afterEach((to) => {
  const title = typeof to.meta.title === 'string' ? to.meta.title : ''
  document.title = title ? `${title} · 载数方舟 DataArk` : '载数方舟 DataArk'
})

// 收到 401（token 过期/被撤销）时统一回登录页，并记住原本要去的地方
registerUnauthorizedHandler(() => {
  const current = router.currentRoute.value
  if (current.name === 'login') {
    return
  }
  void router.replace({ name: 'login', query: { redirect: current.fullPath } })
})

export default router
