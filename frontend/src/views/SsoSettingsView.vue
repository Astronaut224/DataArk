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
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">运维中心 · SSO</p>
        <h2>统一登录</h2>
        <p class="da-page-sub">
          配置后，用户在 znws 顶栏点本系统的入口即可免密进入。保存立即生效，不需要重启。
        </p>
      </div>
      <div class="da-page-actions">
        <el-tag v-if="setting" :type="fromUi ? 'success' : 'info'" data-test="sso-source" effect="plain">
          {{ fromUi ? '界面配置生效' : '环境变量生效' }}
        </el-tag>
      </div>
    </header>

    <OpsTabs />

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

    <div v-loading="loading" class="sso-body">
      <!--
        面板一：开关。两个勾选框各自是一句完整的话，不需要额外标签——
        改之前它们挂在 el-form-item 的 label 槽里，标签与说明各占一行，纵向白吃 60px。
      -->
      <section class="da-panel">
        <header class="da-panel__head">
          <span class="da-panel__title">接入开关</span>
          <span class="da-panel__hint">保存立即生效；「允许统一登录」仍须在用户管理里逐个放行</span>
        </header>
        <div class="da-panel__body">
          <el-form class="switch-form" label-position="top">
            <el-form-item>
              <template #label>
                <span class="label-strong">启用统一登录</span>
              </template>
              <el-checkbox v-model="form.enabled" data-test="sso-enabled">
                允许用户从 znws 免登进入本系统
              </el-checkbox>
            </el-form-item>

            <el-form-item>
              <el-checkbox v-model="form.autoProvision" data-test="sso-auto-provision">
                本地没有账号时，自动创建普通用户（只读；绝不自动创建管理员）
              </el-checkbox>
            </el-form-item>
          </el-form>
        </div>
      </section>

      <!--
        面板二：验票地址 / 落地页 / 密钥。前两项两列并排（窄屏折成一列），
        密钥独占整行——它是页面上唯一「只写不读」的字段，独占一行更不容易被当成可回显的普通输入。
      -->
      <section class="da-panel">
        <header class="da-panel__head">
          <span class="da-panel__title">验票与密钥</span>
          <span class="da-panel__hint">密钥只写不读；留空保存表示保持不变</span>
        </header>
        <el-form class="config-form" label-position="top">
          <div class="da-panel__body config-body">
            <div class="grid">
              <el-form-item label="znws 验票地址">
                <el-input
                  v-model="form.verifyUrl"
                  placeholder="http://<身份源地址>/api/sso/verify"
                  data-test="sso-verify-url"
                />
                <p class="da-hint">
                  从 znws「设置 → 外部系统接入」里本系统条目的「接入信息」复制；改完保存立即生效。
                </p>
              </el-form-item>

              <el-form-item label="默认落地页">
                <el-input v-model="form.defaultLandingPath" placeholder="/overview" data-test="sso-landing" />
                <p class="da-hint">票据里带了落地路径时以票据为准；这里只做兜底。必须是以 / 开头的站内路径。</p>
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
              <p class="da-hint">
                密钥只写不读，保存后不会再显示。轮换时在 znws 重新生成，把新值粘贴到这里保存即可。
              </p>
            </el-form-item>
          </div>
          <footer class="da-panel__foot actions">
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
          </footer>
        </el-form>
      </section>
    </div>

    <p class="da-hint footnote">
      「允许统一登录」是<strong>账号级</strong>开关，在「用户管理」里逐个勾选。未放行的账号即使 znws 认了身份也会被拒绝——
      这是为了防止两个系统里同名账号被互相认领。
    </p>
  </section>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
  /* App.vue 的 .app-main 已给页面级内边距，这里不再叠加（原来 1.5rem/2rem 等于双层留白） */
  padding: 0;
}

.head-text {
  min-width: 0;
}

.page-error {
  flex: none;
  margin: 0;
}

.sso-body {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
  max-width: 62rem;
}

/* 面板要裁掉表单四角，否则内容会顶破 12px 圆角 */
.da-panel {
  overflow: hidden;
}

/* 两个开关各占一行、行距 12px：比 el-form-item 默认的 16px 下边距更紧凑 */
.switch-form :deep(.el-form-item) {
  margin-bottom: var(--da-space-3);
}

.switch-form :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}

.switch-form :deep(.el-form-item__label) {
  padding-bottom: 2px;
}

/* 验证地址 / 落地页两列并排；1680 宽下不会各拉成 800px 的长条 */
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(20rem, 1fr));
  gap: 0 var(--da-space-4);
}

.config-body :deep(.el-input) {
  width: 100%;
}

/* 说明文字紧跟控件，去掉 form-item 默认下边距造成的"说明与下一个控件一样远" */
.config-form :deep(.el-form-item) {
  margin-bottom: var(--da-space-3);
}

.config-form .da-hint {
  margin-top: 3px;
}

.label-strong {
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.actions {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.saved-at {
  margin-left: auto;
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  font-variant-numeric: tabular-nums;
}

.footnote {
  max-width: 76ch;
  margin: 0;
}

.footnote strong {
  color: var(--da-text);
}

@media (max-width: 900px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
