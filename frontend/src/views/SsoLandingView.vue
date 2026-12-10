<script lang="ts">
/**
 * 已消费过的票据（**模块级**，跨组件实例共享）。
 *
 * 为什么不能用组件内的 `started` 标志：`<script setup>` 的顶层代码是**每个实例**执行的，
 * 路由重入/组件重建会拿到一个新的 false。而票据是单次消费的——第二次换票必然 401，
 * 而这第二个 401 会把第一次已经成功的登录态清掉（见 http.ts 的拦截器说明）。
 *
 * 用 Set 而不是一个布尔：同一个票据只换一次，但用户之后拿到**新**票据再进来仍要能工作。
 */
const exchangedTickets = new Set<string>()
</script>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuth } from '@/composables/useAuth'
import { errorMessage } from '@/utils/feedback'

/**
 * 统一登录落地页（`/sso/landing?ticket=...`）。
 *
 * 身份源把浏览器 302 到这里，本页做三件事：取票据 → 换本系统 token → 跳落地页。
 *
 * 四个刻意的顺序与取舍：
 * 1. **先清 URL 再发请求**：票据是一次性凭据，不该留在地址栏/浏览器历史里。
 * 2. **只跳服务端给的 landingPath**：不读 `route.query.redirect` 之类的前端参数，
 *    否则这里就成了开放重定向（登录成功后自动跳转，是最有说服力的钓鱼跳板）。
 * 3. **失败不重试**：票据单次消费，重试必然第二次失败，只会把错误信息变得更难懂。
 * 4. **票据级去重**：见上方模块级 {@link exchangedTickets}。
 */
const auth = useAuth()
const router = useRouter()
const route = useRoute()

const error = ref('')

onMounted(async () => {
  const ticket = typeof route.query.ticket === 'string' ? route.query.ticket : ''
  // 用 router.replace 而不是硬编码路径：非根 base 部署下写死 '/sso/landing' 会跳错地方
  await router.replace({ name: 'sso-landing', query: {} })

  if (!ticket) {
    error.value = '缺少登录票据，请从统一登录入口重新进入'
    return
  }
  if (exchangedTickets.has(ticket)) {
    // 同一票据已经换过（路由重入/组件重建）：什么都不做，等上一次的结果把页面带走
    return
  }
  exchangedTickets.add(ticket)

  try {
    const result = await auth.loginWithSsoTicket(ticket)
    await router.replace(result.landingPath || '/overview')
  } catch (cause) {
    error.value = errorMessage(cause)
  }
})
</script>

<template>
  <section class="sso-landing" data-test="sso-landing">
    <div class="sso-card">
      <!--
        品牌托盘与页头、登录页同一个处理：图标是石墨+琥珀的深色图形，
        直接压在背景上会在暗色模式糊掉，加一层暖白托盘后两种主题都成立。
      -->
      <span class="brand-tile" aria-hidden="true">
        <img src="/brand/dataark-mark.png" alt="" width="44" height="44" decoding="async" />
      </span>

      <p class="eyebrow">统一登录 · Single Sign-On</p>
      <h1>正在进入载数方舟</h1>

      <template v-if="error">
        <el-alert
          class="sso-error"
          type="error"
          :closable="false"
          show-icon
          :title="error"
          data-test="sso-error"
        />
        <p class="hint">可以用本系统的账号密码登录，或联系管理员处理后从统一登录入口重新进入。</p>
        <router-link to="/login" class="sso-action" data-test="sso-to-login">去登录页</router-link>
      </template>

      <template v-else>
        <p class="hint">正在校验登录票据，请稍候…</p>
        <el-skeleton :rows="1" animated data-test="sso-loading" />
      </template>
    </div>
  </section>
</template>

<style scoped>
/*
 * 这个页面渲染在应用外壳之外（不经过 App.vue 的导航），所以底色与排版要自己给全。
 * 视觉与登录页同源：暖白纸 + 极淡网格 + 居中一张纸卡。
 */
.sso-landing {
  display: grid;
  place-items: center;
  /* 它渲染在应用外壳的内容区里（有页头与内边距），所以不能写 100vh —— 会多出一条滚动条 */
  min-height: calc(100dvh - var(--da-header-h) - var(--da-gutter-y) * 2 - var(--da-space-4));
  padding: var(--da-space-4);
  background-color: var(--da-bg);
  background-image:
    radial-gradient(900px 380px at 78% -12%, rgba(231, 128, 26, 0.1), transparent 70%),
    linear-gradient(var(--da-border) 1px, transparent 1px),
    linear-gradient(90deg, var(--da-border) 1px, transparent 1px);
  background-size: 100% 100%, 44px 44px, 44px 44px;
  background-position: center, -1px -1px, -1px -1px;
  color: var(--da-text);
}

.sso-card {
  width: 100%;
  max-width: 27rem;
  padding: var(--da-space-5);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-xl);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-md);
  text-align: center;
}

.brand-tile {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  margin-bottom: var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: 11px;
  background: var(--da-icon-tile);
  box-shadow: var(--da-shadow-xs), inset 0 1px 0 rgba(255, 255, 255, 0.9);
  overflow: hidden;
}

.brand-tile img {
  width: 100%;
  height: 100%;
  object-fit: contain;
}

/* 眉标与全站一致：极小的全大写说明，前面一段琥珀刻度 */
.eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 6px;
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-eyebrow);
  text-transform: uppercase;
  color: var(--da-text-faint);
}

.eyebrow::before {
  content: '';
  width: 12px;
  height: 2px;
  border-radius: 2px;
  background: var(--da-accent);
}

h1 {
  margin: 0 0 var(--da-space-3);
  font-size: var(--da-font-lg);
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-tight);
  color: var(--da-text-strong);
}

.hint {
  margin: 0 0 var(--da-space-3);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.sso-error {
  margin-bottom: var(--da-space-3);
  text-align: left;
}

/* 失败后的出口：主按钮同款石墨实心，避免用蓝色链接破坏品牌一致性 */
.sso-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: var(--da-control-h);
  padding: 0 16px;
  border-radius: var(--da-radius);
  background: var(--da-cta-bg);
  color: var(--da-cta-fg);
  text-decoration: none;
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-medium);
  transition: background-color var(--da-dur-fast) var(--da-ease);
}

.sso-action:hover {
  background: var(--da-cta-bg-hover);
}

.sso-action:focus-visible {
  outline: 2px solid var(--da-accent-ink);
  outline-offset: 2px;
}

html.dark .sso-landing {
  background-image:
    radial-gradient(900px 380px at 78% -12%, rgba(240, 160, 75, 0.12), transparent 70%),
    linear-gradient(rgba(255, 255, 255, 0.035) 1px, transparent 1px),
    linear-gradient(90deg, rgba(255, 255, 255, 0.035) 1px, transparent 1px);
  background-size: 100% 100%, 44px 44px, 44px 44px;
}
</style>
