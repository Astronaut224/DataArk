<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import OpsTabs from '@/components/OpsTabs.vue'
import { getSsoSetting, saveSsoSetting } from '@/api/auth'
import type { SsoSetting } from '@/types/auth'
import { errorMessage, notifySuccess } from '@/utils/feedback'

/**
 * 统一登录设置（运维中心）。
 *
 * 三条界面约定，都对应后端的一条硬规则：
 * 1. **密钥只写不读**：输入框永远不回显；已配置时占位文字是「已配置（留空保持）」，
 *    留空提交就表示不改，只有点「清除密钥」才会真的删掉；
 * 2. **保存即生效**：不提示"重启后生效"——后端每次请求都读库，重启是多余动作；
 * 3. **来源要显示**：`source=ENV` 表示界面还没接管（改的是环境变量），`UI` 表示界面说了算。
 *    这条不显示的话，运维会分不清"我改了为什么没生效"到底是哪个来源在起作用。
 */
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const setting = ref<SsoSetting | null>(null)

const form = reactive({
  enabled: false,
  verifyUrl: '',
  psk: '',
  autoProvision: true,
  defaultLandingPath: '/overview',
})

const configured = computed(() => setting.value?.pskConfigured === true)
const fromUi = computed(() => setting.value?.source === 'UI')
const decryptFailed = computed(() => setting.value?.pskDecryptFailed === true)

onMounted(load)

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await getSsoSetting()
    setting.value = data
    form.enabled = data.enabled
    form.verifyUrl = data.verifyUrl ?? ''
    form.autoProvision = data.autoProvision
    form.defaultLandingPath = data.defaultLandingPath || '/overview'
    form.psk = ''
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

async function save() {
  saving.value = true
  error.value = ''
  try {
    const payload: Parameters<typeof saveSsoSetting>[0] = {
      enabled: form.enabled,
      verifyUrl: form.verifyUrl.trim(),
      autoProvision: form.autoProvision,
      defaultLandingPath: form.defaultLandingPath.trim() || '/overview',
    }
    // 只有真填了才提交密钥：留空表示"保持不变"，不能传空串（那会被当成清除）
    if (form.psk.trim()) {
      payload.psk = form.psk.trim()
    }
    const data = await saveSsoSetting(payload)
    applyResult(data)
    form.psk = ''
    notifySuccess('已保存，立即生效')
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    saving.value = false
  }
}

async function clearSecret() {
  try {
    await ElMessageBox.confirm(
      '清除后统一登录将立即不可用（直到重新录入密钥）。确认清除？',
      '清除共享密钥',
      { type: 'warning', confirmButtonText: '清除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  saving.value = true
  error.value = ''
  try {
    const data = await saveSsoSetting({
      enabled: form.enabled,
      verifyUrl: form.verifyUrl.trim(),
      autoProvision: form.autoProvision,
      defaultLandingPath: form.defaultLandingPath.trim() || '/overview',
      clearPsk: true,
    })
    applyResult(data)
    form.psk = ''
    notifySuccess('密钥已清除')
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    saving.value = false
  }
}

function applyResult(data: SsoSetting) {
  setting.value = data
  form.enabled = data.enabled
  form.verifyUrl = data.verifyUrl ?? ''
  form.autoProvision = data.autoProvision
  form.defaultLandingPath = data.defaultLandingPath || '/overview'
}
</script>

<template>
  <section class="page">
    <OpsTabs />

    <header class="page-header">
      <div>
        <h1>统一登录</h1>
        <p class="subtitle">
          配置后，用户在 znws 顶栏点本系统的入口即可免密进入。保存立即生效，不需要重启。
        </p>
      </div>
      <el-tag v-if="setting" :type="fromUi ? 'success' : 'info'" data-test="sso-source">
        {{ fromUi ? '界面配置生效' : '环境变量生效' }}
      </el-tag>
    </header>

    <el-alert
      v-if="error"
      class="page-error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      data-test="sso-error"
    />
    <el-alert
      v-if="decryptFailed"
      class="page-error"
      type="warning"
      :closable="false"
      show-icon
      title="共享密钥解密失败（通常是更换了主密钥）。请重新录入密钥，否则统一登录不可用。"
      data-test="sso-decrypt-failed"
    />

    <el-card v-loading="loading" class="sso-card" shadow="never">
      <el-form label-position="top">
        <el-form-item>
          <template #label>
            <span class="label-strong">启用统一登录</span>
          </template>
          <el-checkbox v-model="form.enabled" data-test="sso-enabled">
            允许用户从 znws 免登进入本系统
          </el-checkbox>
        </el-form-item>

        <div class="grid">
          <el-form-item label="znws 验票地址">
            <el-input
              v-model="form.verifyUrl"
              placeholder="http://<身份源地址>/api/sso/verify"
              data-test="sso-verify-url"
            />
            <p class="hint">
              从 znws「设置 → 外部系统接入」里本系统条目的「接入信息」复制；改完保存立即生效。
            </p>
          </el-form-item>

          <el-form-item label="默认落地页">
            <el-input v-model="form.defaultLandingPath" placeholder="/overview" data-test="sso-landing" />
            <p class="hint">票据里带了落地路径时以票据为准；这里只做兜底。必须是以 / 开头的站内路径。</p>
          </el-form-item>
        </div>

        <el-form-item label="共享密钥（PSK）">
          <el-input
            v-model="form.psk"
            type="password"
            show-password
            :placeholder="configured ? '已配置（留空保持）' : '尚未配置，请粘贴 znws 生成的共享密钥'"
            data-test="sso-psk"
          />
          <p class="hint">
            密钥只写不读，保存后不会再显示。轮换时在 znws 重新生成，把新值粘贴到这里保存即可。
          </p>
        </el-form-item>

        <el-form-item>
          <el-checkbox v-model="form.autoProvision" data-test="sso-auto-provision">
            本地没有账号时，自动创建普通用户（只读；绝不自动创建管理员）
          </el-checkbox>
        </el-form-item>

        <div class="actions">
          <el-button type="primary" :loading="saving" data-test="sso-save" @click="save">保存配置</el-button>
          <el-button
            :disabled="!configured || saving"
            data-test="sso-clear-psk"
            @click="clearSecret"
          >
            清除密钥
          </el-button>
          <span v-if="setting?.updatedAt" class="saved-at" data-test="sso-updated-at">
            最近保存：{{ setting.updatedAt }}{{ setting.updatedBy ? `（${setting.updatedBy}）` : '' }}
          </span>
        </div>
      </el-form>
    </el-card>

    <p class="footnote">
      「允许统一登录」是**账号级**开关，在「用户管理」里逐个勾选。未放行的账号即使 znws 认了身份也会被拒绝——
      这是为了防止两个系统里同名账号被互相认领。
    </p>
  </section>
</template>

<style scoped>
.page {
  padding: 1.5rem 2rem 3rem;
}

.page-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 1rem;
  margin: 1rem 0;
}

h1 {
  margin: 0 0 0.35rem;
  font-size: 1.25rem;
}

.subtitle {
  margin: 0;
  color: #64748b;
  font-size: 0.9rem;
}

.page-error {
  margin-bottom: 1rem;
}

.sso-card {
  max-width: 60rem;
}

.grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(20rem, 1fr));
  gap: 0 1.5rem;
}

.label-strong {
  font-weight: 600;
}

.hint {
  margin: 0.35rem 0 0;
  color: #94a3b8;
  font-size: 0.8rem;
  line-height: 1.6;
}

.actions {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  margin-top: 0.5rem;
}

.saved-at {
  color: #94a3b8;
  font-size: 0.8rem;
}

.footnote {
  max-width: 60rem;
  margin: 1rem 0 0;
  color: #64748b;
  font-size: 0.85rem;
  line-height: 1.7;
}
</style>
