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
    <div class="login-card">
      <div class="brand">
        <span class="brand-mark">DA</span>
        <div>
          <h1>载数方舟</h1>
          <p>DataArk · MySQL → Doris 同步管理平台</p>
        </div>
      </div>

      <el-alert
        v-if="error"
        class="login-error"
        type="error"
        :closable="false"
        show-icon
        :title="error"
        data-test="login-error"
      />

      <el-form label-position="top" @submit.prevent="onSubmit">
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
  </section>
</template>

<style scoped>
.login-page {
  display: flex;
  justify-content: center;
  padding: 8vh 16px;
}
.login-card {
  width: 100%;
  max-width: 380px;
  padding: 28px;
  border-radius: 10px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
  /* 跟随主题：写死的黑阴影在深色底上完全看不见 */
  box-shadow: var(--el-box-shadow-light);
}
.brand {
  display: flex;
  gap: 12px;
  align-items: center;
  margin-bottom: 18px;
}
.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: 10px;
  background: var(--el-color-primary);
  color: #fff;
  font-weight: 700;
  letter-spacing: 1px;
}
.brand h1 {
  margin: 0;
  font-size: 18px;
}
.brand p {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.login-error {
  margin-bottom: 14px;
}
.login-submit {
  width: 100%;
}
.login-hint {
  margin: 16px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}
.login-hint code {
  background: var(--el-fill-color-light);
  padding: 1px 4px;
  border-radius: 3px;
  font-size: var(--da-font-sm);
}
</style>
