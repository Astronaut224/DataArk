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
    <OpsTabs />

    <header class="page-header">
      <div>
        <h1>用户管理</h1>
        <p class="subtitle">
          角色决定能做什么，「允许统一登录」决定能不能从统一登录入口免密进入。两者是两件事。
        </p>
      </div>
      <el-button type="primary" :disabled="!isAdmin" data-test="create-user" @click="openCreate">
        新建用户
      </el-button>
    </header>

    <el-alert
      v-if="error"
      class="page-error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      data-test="users-error"
    />

    <el-table v-loading="loading" :data="users" border data-test="users-table">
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
          <el-tag :type="row.source === 'sso' ? 'warning' : 'info'" data-test="user-source">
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

    <el-dialog v-model="createVisible" title="新建用户" width="480px">
      <el-form label-position="top">
        <el-form-item label="用户名（登录名，创建后不可改）">
          <el-input v-model="createForm.username" data-test="create-username" />
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="createForm.displayName" data-test="create-display-name" />
        </el-form-item>
        <el-form-item label="初始密码（至少 8 位）">
          <el-input v-model="createForm.password" type="password" show-password data-test="create-password" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="createForm.role" data-test="create-role">
            <el-option v-for="(label, value) in ROLE_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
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
      <p class="hint">为「{{ resetTarget?.username }}」设置新密码，成功后其全部会话立即失效。</p>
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

.hint {
  margin: 0 0 0.75rem;
  color: #64748b;
  font-size: 0.9rem;
}
</style>
