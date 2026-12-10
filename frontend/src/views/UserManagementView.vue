<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import OpsTabs from '@/components/OpsTabs.vue'
import { createUser, listUsers, resetUserPassword, updateUser } from '@/api/auth'
import { useAuth } from '@/composables/useAuth'
import type { AuthUser } from '@/types/auth'
import { errorMessage, notifySuccess } from '@/utils/feedback'

/**
 * 用户管理（P0b）。
 *
 * 这页存在的直接原因：统一登录的"白名单放行"必须有一个地方勾。没有它，免登只能给
 * 本地还不存在的账号自动建只读号，管理员自己反而进不来（docs/SSO-P0-TASKS.md §6.10）。
 *
 * 三条界面约定：
 * 1. **「来源」列只读**：`password` / `sso` 是事实记录，不是开关——自动建的影子账号要能被一眼认出来，
 *    否则半年后没人敢清理用户表；
 * 2. **改角色/启停/放行即时生效**：每次只 PATCH 一个字段，失败就回读整表（不做乐观回滚的假成功）；
 * 3. **后端的 409 文案原样展示**：最后一个管理员护栏的提示里带着"请先指定另一位管理员"这种可操作信息，
 *    前端自己造一句反而会丢信息。
 */
const auth = useAuth()
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const users = ref<AuthUser[]>([])
const isAdmin = computed(() => auth.isAdmin.value)

const createVisible = ref(false)
const createForm = reactive({ username: '', displayName: '', password: '', role: 'VIEWER' })

const resetVisible = ref(false)
const resetTarget = ref<AuthUser | null>(null)
const resetForm = reactive({ newPassword: '' })

const ROLE_LABELS: Record<string, string> = {
  ADMIN: '管理员',
  OPERATOR: '可写',
  VIEWER: '只读',
}
const SOURCE_LABELS: Record<string, string> = {
  password: '密码',
  sso: '统一登录',
}

onMounted(load)

async function load() {
  loading.value = true
  error.value = ''
  try {
    users.value = await listUsers()
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

/** 每次只改一个字段：不要把一个字段的变更顺带把别的字段也提交上去。 */
async function patchUser(user: AuthUser, patch: Partial<AuthUser>) {
  if (saving.value) {
    return
  }
  saving.value = true
  try {
    const updated = await updateUser(user.id, {
      ...(patch.role !== undefined ? { role: patch.role } : {}),
      ...(patch.enabled !== undefined ? { enabled: patch.enabled } : {}),
      ...(patch.ssoLoginAllowed !== undefined ? { ssoLoginAllowed: patch.ssoLoginAllowed } : {}),
      ...(patch.displayName !== undefined ? { displayName: patch.displayName } : {}),
    })
    const index = users.value.findIndex((item) => item.id === updated.id)
    if (index >= 0) {
      users.value[index] = updated
    }
    notifySuccess('已保存')
  } catch (cause) {
    // 顺序很关键：load() 开头会清空 error（它代表"加载失败"），
    // 若先写 error 再 load，提示会被自己刷掉——用户只看到"什么都没发生"。
    // 所以先回读，再把原因写回去。
    const message = errorMessage(cause)
    await load()
    error.value = message
  } finally {
    saving.value = false
  }
}

async function onToggleEnabled(user: AuthUser, next: boolean) {
  if (!next) {
    try {
      await ElMessageBox.confirm(`确认停用「${user.username}」？该账号已登录的会话会立即失效。`, '停用账号', {
        type: 'warning',
        confirmButtonText: '停用',
        cancelButtonText: '取消',
      })
    } catch {
      return
    }
  }
  await patchUser(user, { enabled: next })
}

async function onRoleChange(user: AuthUser, next: string) {
  await patchUser(user, { role: next as AuthUser['role'] })
}

async function onSsoChange(user: AuthUser, next: boolean) {
  await patchUser(user, { ssoLoginAllowed: next })
}

function openCreate() {
  createForm.username = ''
  createForm.displayName = ''
  createForm.password = ''
  createForm.role = 'VIEWER'
  createVisible.value = true
}

async function submitCreate() {
  saving.value = true
  try {
    await createUser({
      username: createForm.username.trim(),
      displayName: createForm.displayName.trim() || undefined,
      password: createForm.password,
      role: createForm.role,
    })
    createVisible.value = false
    notifySuccess('用户已创建')
    await load()
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    saving.value = false
  }
}

function openReset(user: AuthUser) {
  resetTarget.value = user
  resetForm.newPassword = ''
  resetVisible.value = true
}

async function submitReset() {
  if (!resetTarget.value) {
    return
  }
  saving.value = true
  try {
    await resetUserPassword(resetTarget.value.id, resetForm.newPassword)
    resetVisible.value = false
    ElMessage.success('密码已重置，该用户需重新登录')
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <section class="page">
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">运维中心 · Users</p>
        <div class="title-row">
          <h2>用户管理</h2>
          <span class="da-count">{{ users.length }} 个账号</span>
        </div>
        <p class="da-page-sub">
          角色决定能做什么，「允许统一登录」决定能不能从统一登录入口免密进入。两者是两件事。
        </p>
      </div>
      <div class="da-page-actions">
        <el-button type="primary" :disabled="!isAdmin" data-test="create-user" @click="openCreate">
          新建用户
        </el-button>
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
      data-test="users-error"
    />

    <!--
      账号表从「裸表格」收进 .da-panel：表头与说明同一行，表格贴边（flush），
      页面上不再有第二个白色矩形与页头抢层级。表格去掉了 border 属性——
      竖线把 6 列切成一格一格，与全站「只用横线分信息」的表格语言不一致。
    -->
    <section class="da-panel">
      <header class="da-panel__head">
        <span class="da-panel__title">账号列表</span>
        <span class="da-panel__hint">
          「来源」是事实记录不是开关：自动建的影子账号一眼可辨；改角色 / 启停 / 放行即时生效
        </span>
      </header>
      <div class="da-panel__body da-panel__body--flush">
        <el-table v-loading="loading" :data="users" size="small" data-test="users-table">
          <el-table-column prop="username" label="用户名" min-width="140" />
          <el-table-column label="显示名" min-width="140">
            <template #default="{ row }">{{ row.displayName || row.username }}</template>
          </el-table-column>
          <el-table-column label="角色" min-width="130">
            <template #default="{ row }">
              <el-select
                :model-value="row.role"
                :disabled="saving"
                data-test="user-role"
                @change="(value: string) => onRoleChange(row, value)"
              >
                <el-option v-for="(label, value) in ROLE_LABELS" :key="value" :label="label" :value="value" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="启用" width="90">
            <template #default="{ row }">
              <el-switch
                :model-value="row.enabled"
                :disabled="saving"
                data-test="user-enabled"
                @change="(value: boolean) => onToggleEnabled(row, value)"
              />
            </template>
          </el-table-column>
          <el-table-column label="来源" width="120">
            <template #default="{ row }">
              <el-tag :type="row.source === 'sso' ? 'warning' : 'info'" data-test="user-source" effect="plain">
                {{ SOURCE_LABELS[row.source ?? 'password'] }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="允许统一登录" width="150">
            <template #default="{ row }">
              <el-switch
                :model-value="row.ssoLoginAllowed === true"
                :disabled="saving"
                data-test="user-sso-allowed"
                @change="(value: boolean) => onSsoChange(row, value)"
              />
            </template>
          </el-table-column>
          <el-table-column label="最近登录" min-width="170">
            <template #default="{ row }">{{ row.lastLoginAt || '—' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="120">
            <template #default="{ row }">
              <el-button link type="primary" :disabled="saving" data-test="reset-password" @click="openReset(row)">
                重置密码
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <p data-test="users-empty">
              还没有其他账号。可以在这里新建，或开启「允许统一登录」让免登用户自动建成只读账号。
            </p>
          </template>
        </el-table>
      </div>
    </section>

    <el-dialog v-model="createVisible" title="新建用户" width="480px">
      <el-form class="dialog-form" label-position="top">
        <el-form-item label="用户名（登录名，创建后不可改）">
          <el-input v-model="createForm.username" data-test="create-username" />
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="createForm.displayName" data-test="create-display-name" />
          <p class="da-hint">留空时列表按用户名显示；显示名随时可改，用户名不能。</p>
        </el-form-item>
        <el-form-item label="初始密码（至少 8 位）">
          <el-input v-model="createForm.password" type="password" show-password data-test="create-password" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="createForm.role" data-test="create-role">
            <el-option v-for="(label, value) in ROLE_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
          <p class="da-hint">新建账号默认「只读」；管理员权限请按需授予，并注意至少保留一位可用管理员。</p>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" data-test="create-submit" @click="submitCreate">
          创建
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="resetVisible" title="重置密码" width="420px">
      <p class="da-hint dialog-lead">为「{{ resetTarget?.username }}」设置新密码，成功后其全部会话立即失效。</p>
      <el-input
        v-model="resetForm.newPassword"
        type="password"
        show-password
        placeholder="至少 8 位"
        data-test="reset-new-password"
      />
      <template #footer>
        <el-button @click="resetVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" data-test="reset-submit" @click="submitReset">
          确认重置
        </el-button>
      </template>
    </el-dialog>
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

.title-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.page-error {
  flex: none;
  margin: 0;
}

/* 面板要裁掉表格四角，否则表格的直角会顶破 12px 圆角 */
.da-panel {
  overflow: hidden;
}

/* 表单：标签在上、控件在下、说明再下一行；说明与控件左对齐，读起来是一条竖线 */
.dialog-form :deep(.el-form-item__content) {
  display: block;
}

.dialog-form :deep(.el-select) {
  width: 100%;
}

.dialog-form :deep(.el-input) {
  width: 100%;
}

.dialog-form .da-hint {
  margin-top: 3px;
}

.dialog-lead {
  margin: 0 0 var(--da-space-3);
}

@media (max-width: 720px) {
  .da-panel__hint {
    display: none;
  }
}
</style>
