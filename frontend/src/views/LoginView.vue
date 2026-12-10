<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuth } from '@/composables/useAuth'
import { errorMessage } from '@/utils/feedback'

/**
 * 登录页（B12）。
 *
 * 只做一件事：拿到 token 后跳到目标页。刻意不在这里做「记住我」——
 * 管理后台的长会话应该由服务端 TTL 决定，而不是靠浏览器持久化凭据。
 *
 * 视觉上分两种密度：
 * - ≥960px：左侧品牌面板（石墨底）+ 右侧表单，让登录页承担「这是哪个产品」的说明；
 * - <960px：只留表单卡，品牌信息收进卡片顶部。
 */
const auth = useAuth()
const router = useRouter()
const route = useRoute()

const form = reactive({ username: '', password: '' })
const submitting = ref(false)
const error = ref('')

onMounted(() => {
  // 已登录就不该停在登录页
  if (auth.isAuthenticated.value) {
    void router.replace(redirectTarget())
  }
})

function redirectTarget(): string {
  const redirect = route.query.redirect
  return typeof redirect === 'string' && redirect.startsWith('/') ? redirect : '/'
}

async function onSubmit() {
  if (submitting.value) {
    return
  }
  error.value = ''
  submitting.value = true
  try {
    await auth.login(form.username.trim(), form.password)
    await router.replace(redirectTarget())
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="login-page" data-test="login-page">
    <div class="login-shell">
      <!-- 品牌面板：只陈述产品能力事实，不放任何装饰性图片或假按钮 -->
      <aside class="login-aside">
        <div class="aside-brand">
          <span class="aside-mark" aria-hidden="true">
            <img src="/brand/dataark-mark.png" alt="" width="52" height="52" decoding="async" />
          </span>
          <span class="aside-title">
            载数方舟<small>DataArk</small>
          </span>
        </div>
        <p class="aside-lead">
          把 MySQL 的数据变更实时同步到 Apache Doris，并把补数、核对、恢复收在同一套运维闭环里。
        </p>
        <ul class="aside-facts">
          <li><b>实时同步</b>Flink CDC 3.7 · 保存点续跑 · 状态自动收敛</li>
          <li><b>历史补数</b>时间/主键分片 · Stream Load · 断点续跑</li>
          <li><b>一致性核对</b>数量、缺失键、多余键、字段差异四类定位</li>
        </ul>
        <p class="aside-foot">单实例部署 · 三角色最小授权 · 全量操作审计</p>
      </aside>

      <div class="login-card">
        <div class="card-brand">
          <span class="card-mark" aria-hidden="true">
            <img src="/brand/dataark-mark.png" alt="" width="34" height="34" decoding="async" />
          </span>
          <span class="card-title">
            <b>载数方舟</b>
            <i>DataArk · MySQL → Doris 同步管理平台</i>
          </span>
        </div>

        <h1 class="card-heading">登录控制台</h1>
        <p class="card-sub">使用平台账号登录。会话有效期由服务端决定，退出后立即失效。</p>

        <el-alert
          v-if="error"
          class="login-error"
          type="error"
          :closable="false"
          show-icon
          :title="error"
          data-test="login-error"
        />

        <el-form label-position="top" class="login-form" @submit.prevent="onSubmit">
          <el-form-item label="用户名">
            <el-input
              v-model="form.username"
              autocomplete="username"
              placeholder="请输入用户名"
              data-test="login-username"
            />
          </el-form-item>
          <el-form-item label="密码">
            <el-input
              v-model="form.password"
              type="password"
              show-password
              autocomplete="current-password"
              placeholder="请输入密码"
              data-test="login-password"
              @keyup.enter="onSubmit"
            />
          </el-form-item>
          <el-button
            type="primary"
            class="login-submit"
            :loading="submitting"
            data-test="login-submit"
            @click="onSubmit"
          >
            {{ submitting ? '登录中…' : '登录' }}
          </el-button>
        </el-form>

        <p class="login-hint">
          首次部署：管理员密码来自 <code>DATAARK_ADMIN_PASSWORD</code>；未设置时由平台随机生成，
          写入元数据库同目录的 <code>initial-admin-password.txt</code>，登录后请立即修改并删除该文件。
        </p>
      </div>
    </div>
  </section>
</template>

<style scoped>
/*
 * 背景：暖白纸 + 极淡的网格与角落琥珀光晕。
 * 目的不是装饰，而是让居中卡片不像是「贴在纯色背景上的一块白方块」。
 */
.login-page {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100%;
  padding: 5vh var(--da-space-4);
  background-image:
    radial-gradient(1000px 420px at 82% -10%, rgba(231, 128, 26, 0.1), transparent 70%),
    radial-gradient(760px 380px at 6% 108%, rgba(43, 48, 55, 0.08), transparent 72%),
    linear-gradient(var(--da-border) 1px, transparent 1px),
    linear-gradient(90deg, var(--da-border) 1px, transparent 1px);
  background-size: 100% 100%, 100% 100%, 44px 44px, 44px 44px;
  background-position: center, center, -1px -1px, -1px -1px;
}

.login-shell {
  display: grid;
  grid-template-columns: minmax(0, 420px) minmax(0, 396px);
  gap: var(--da-space-5);
  width: 100%;
  max-width: 880px;
  align-items: stretch;
}

/* ── 左侧品牌面板 ─────────────────────────────────────────────── */
.login-aside {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
  padding: var(--da-space-5);
  border-radius: var(--da-radius-xl);
  background:
    radial-gradient(520px 260px at 110% 0%, rgba(231, 128, 26, 0.28), transparent 62%),
    linear-gradient(160deg, var(--da-panel-ink-from) 0%, var(--da-brand-ink) 46%, var(--da-panel-ink-to) 100%);
  color: var(--da-on-ink);
  box-shadow: var(--da-shadow-lg);
  overflow: hidden;
}

.aside-brand {
  display: flex;
  align-items: center;
  gap: 11px;
}

.aside-mark {
  display: inline-flex;
  width: 44px;
  height: 44px;
  border-radius: 11px;
  border: 1px solid rgba(255, 255, 255, 0.16);
  background: var(--da-icon-tile);
  overflow: hidden;
  box-shadow: 0 6px 18px -8px rgba(0, 0, 0, 0.6);
}

.aside-mark img {
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.aside-title {
  display: flex;
  align-items: baseline;
  gap: 7px;
  font-size: 19px;
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-tight);
  color: var(--da-on-ink-strong);
}

.aside-title small {
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-medium);
  letter-spacing: 0.1em;
  text-transform: uppercase;
  color: var(--da-brand-amber);
}

.aside-lead {
  margin: var(--da-space-2) 0 var(--da-space-1);
  font-size: var(--da-font-base);
  line-height: var(--da-line-relaxed);
  color: var(--da-on-ink);
}

.aside-facts {
  display: flex;
  flex-direction: column;
  gap: 9px;
  margin: 0;
  padding: 0;
  list-style: none;
  font-size: var(--da-font-sm);
  line-height: 1.55;
  color: var(--da-on-ink-muted);
}

.aside-facts li {
  position: relative;
  padding-left: 13px;
}

/* 每行前置的琥珀刻度：把「能力条目」读成一组，而不是三段散文 */
.aside-facts li::before {
  content: '';
  position: absolute;
  left: 0;
  top: 7px;
  width: 4px;
  height: 4px;
  border-radius: 50%;
  background: var(--da-brand-amber);
}

.aside-facts b {
  margin-right: 7px;
  color: var(--da-on-ink-strong);
  font-weight: var(--da-weight-semibold);
}

.aside-foot {
  margin: auto 0 0;
  padding-top: var(--da-space-3);
  border-top: 1px solid rgba(255, 255, 255, 0.12);
  font-size: var(--da-font-2xs);
  letter-spacing: 0.02em;
  color: var(--da-on-ink-faint);
}

/* ── 右侧表单卡 ───────────────────────────────────────────────── */
.login-card {
  display: flex;
  flex-direction: column;
  width: 100%;
  padding: var(--da-space-5);
  border-radius: var(--da-radius-xl);
  border: 1px solid var(--da-border);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-md);
}

/* 小屏时品牌信息显示在卡片顶部；宽屏由左侧面板承担 */
.card-brand {
  display: none;
  align-items: center;
  gap: 10px;
  margin-bottom: var(--da-space-3);
}

.card-mark {
  display: inline-flex;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  border: 1px solid var(--da-border);
  background: var(--da-icon-tile);
  overflow: hidden;
}

.card-mark img {
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.card-title {
  display: flex;
  flex-direction: column;
  line-height: 1.25;
}

.card-title b {
  font-size: 15px;
  color: var(--da-text-strong);
}

.card-title i {
  font-style: normal;
  font-size: var(--da-font-2xs);
  color: var(--da-text-muted);
}

.card-heading {
  margin: 0;
  font-size: 21px;
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-tight);
  color: var(--da-text-strong);
}

.card-sub {
  margin: 5px 0 var(--da-space-4);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  color: var(--da-text-muted);
}

.login-form {
  display: flex;
  flex-direction: column;
}

.login-form :deep(.el-form-item) {
  margin-bottom: var(--da-space-3);
}

.login-submit {
  width: 100%;
  height: 38px;
  margin-top: var(--da-space-2);
  font-size: var(--da-font-md);
}

.login-error {
  margin-bottom: var(--da-space-3);
}

/* 部署提示：做成「脚注盒子」，与表单在视觉上分离，不抢主流程 */
.login-hint {
  margin: var(--da-space-4) 0 0;
  padding-top: var(--da-space-3);
  border-top: 1px solid var(--da-border);
  font-size: var(--da-font-2xs);
  line-height: 1.65;
  color: var(--da-text-muted);
}

.login-hint code {
  padding: 1px 4px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-xs);
  background: var(--da-surface-2);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  color: var(--da-text);
}

@media (max-width: 960px) {
  .login-shell {
    grid-template-columns: minmax(0, 1fr);
    max-width: 420px;
  }

  .login-aside {
    display: none;
  }

  .card-brand {
    display: flex;
  }
}

/* 深色下背景网格几乎不可见，改用更弱的网格线（scoped 下写 html.dark 前缀即可命中根元素） */
html.dark .login-page {
  background-image:
    radial-gradient(1000px 420px at 82% -10%, rgba(240, 160, 75, 0.12), transparent 70%),
    radial-gradient(760px 380px at 6% 108%, rgba(255, 255, 255, 0.03), transparent 72%),
    linear-gradient(rgba(255, 255, 255, 0.035) 1px, transparent 1px),
    linear-gradient(90deg, rgba(255, 255, 255, 0.035) 1px, transparent 1px);
  background-size: 100% 100%, 100% 100%, 44px 44px, 44px 44px;
}

html.dark .login-aside {
  /* 暗色下品牌面板改用主题表面色：石墨面板在深色页面里会「消失」，需要比页面稍亮一档 */
  background:
    radial-gradient(520px 260px at 110% 0%, rgba(240, 160, 75, 0.2), transparent 62%),
    linear-gradient(160deg, var(--da-surface-3) 0%, var(--da-surface) 55%, var(--da-bg) 100%);
  border: 1px solid var(--da-border);
}
</style>
