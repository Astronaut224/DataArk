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
      <span class="brand-mark">DA</span>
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
.sso-landing {
  display: grid;
  place-items: center;
  min-height: 100vh;
  padding: 2rem;
  background: #f5f7fb;
}

.sso-card {
  width: 100%;
  max-width: 30rem;
  padding: 2rem;
  border: 1px solid #dbe7f3;
  border-radius: 16px;
  background: #fff;
  box-shadow: 0 18px 50px -30px rgba(37, 99, 235, 0.45);
  text-align: center;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 3rem;
  height: 3rem;
  margin-bottom: 1rem;
  border-radius: 12px;
  background: #2563eb;
  color: #fff;
  font-weight: 700;
  letter-spacing: 0.05em;
}

h1 {
  margin: 0 0 0.75rem;
  font-size: 1.15rem;
  color: #0f172a;
}

.hint {
  margin: 0 0 1rem;
  color: #64748b;
  line-height: 1.7;
  font-size: 0.9rem;
}

.sso-error {
  margin-bottom: 1rem;
  text-align: left;
}

.sso-action {
  display: inline-block;
  padding: 0.55rem 1rem;
  border-radius: 8px;
  background: #2563eb;
  color: #fff;
  text-decoration: none;
  font-weight: 600;
}
</style>
