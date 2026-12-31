<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { getFeatureSwitches, updateFeatureSwitch } from '@/api/features'
import OpsTabs from '@/components/OpsTabs.vue'
import { useAuth } from '@/composables/useAuth'
import type { FeatureSwitchView } from '@/types/feature'
import { confirmDanger, errorMessage, notifySuccess } from '@/utils/feedback'

/**
 * 运维中心 → 功能开关（ADR-0066）。
 *
 * 只做一件事：把服务端登记的运行时功能开关摆出来，让 ADMIN 能开关。
 * 三条界面约定：
 * 1. 每项同时显示「当前状态」「配置默认」「是否覆盖」，避免调完以后没人说得清
 *    这个开关是配置写的还是谁在页面点的；
 * 2. 关闭前二次确认，并明确说明「已运行的作业不会被自动终止」——这是开关的边界，
 *    不能让人误以为关掉开关等于停作业；
 * 3. 开关以服务端返回为准：失败时重新拉取，不在本地假装成功。
 */
const auth = useAuth()
const isAdmin = computed(() => auth.currentUser.value?.role === 'ADMIN')

const loading = ref(false)
const error = ref('')
const features = ref<FeatureSwitchView[]>([])
const switching = ref('')

function formatTime(iso: string | null): string {
  if (!iso) return '未知'
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return iso
  return date.toLocaleString('zh-CN', { hour12: false })
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    features.value = await getFeatureSwitches()
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

async function apply(feature: FeatureSwitchView, next: boolean): Promise<void> {
  if (!isAdmin.value || switching.value) return
  if (!next && feature.enabled) {
    const ok = await confirmDanger(
      `关闭「${feature.name}」后入口隐藏，相关接口返回 403；已运行的作业不会被自动终止。确认关闭？`,
      `关闭${feature.name}`,
    )
    if (!ok) return
  }
  switching.value = feature.key
  error.value = ''
  try {
    const updated = await updateFeatureSwitch(feature.key, next)
    features.value = features.value.map((item) => (item.key === updated.key ? updated : item))
    notifySuccess(
      next
        ? `已开启「${updated.name}」，刷新任务页后可见新入口`
        : `已关闭「${updated.name}」`,
    )
  } catch (cause) {
    const message = errorMessage(cause)
    // 以服务端为准重新拉取（load 会清空 error，所以失败文案要在重拉之后写回）
    await load()
    error.value = message
  } finally {
    switching.value = ''
  }
}

function onToggle(feature: FeatureSwitchView, value: string | number | boolean): void {
  void apply(feature, Boolean(value))
}

function onReset(feature: FeatureSwitchView): void {
  void apply(feature, feature.defaultEnabled)
}

onMounted(load)
</script>

<template>
  <section class="ops-features">
    <header class="da-page-head">
      <div>
        <p class="da-eyebrow">运维中心 · Features</p>
        <div class="da-page-title">
          <h2>功能开关</h2>
          <span class="da-count">共 {{ features.length }} 项</span>
        </div>
        <p class="da-page-sub">
          运行时开关控制平台能力是否开放；修改后立即生效、无需重启，每次写入都会留审计。
        </p>
      </div>
      <div class="da-page-actions">
        <el-button :loading="loading" data-test="features-refresh" @click="load">刷新</el-button>
      </div>
    </header>

    <OpsTabs />

    <div v-if="error" data-test="features-error">
      <el-alert :title="error" type="error" show-icon :closable="false" />
    </div>

    <el-card v-loading="loading" shadow="never" class="features-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">平台能力</span>
          <el-tag v-if="!isAdmin" type="info" effect="plain" size="small">只读（仅 ADMIN 可修改）</el-tag>
        </div>
      </template>

      <ul v-if="features.length" class="feature-list" data-test="feature-list">
        <li
          v-for="feature in features"
          :key="feature.key"
          class="feature-item"
          :data-test="`feature-${feature.key}`"
        >
          <div class="feature-main">
            <div class="feature-title-row">
              <span class="feature-name">{{ feature.name }}</span>
              <el-tag
                :type="feature.enabled ? 'success' : 'info'"
                effect="plain"
                size="small"
                :data-test="`feature-${feature.key}-state`"
              >
                {{ feature.enabled ? '已开启' : '已关闭' }}
              </el-tag>
              <el-tag
                v-if="feature.overridden"
                type="warning"
                effect="plain"
                size="small"
                :data-test="`feature-${feature.key}-override`"
              >
                已覆盖默认值
              </el-tag>
            </div>
            <p class="feature-desc">{{ feature.description }}</p>
            <p class="feature-hint">{{ feature.effectHint }}</p>
            <p class="feature-meta">
              <span>配置默认：{{ feature.defaultEnabled ? '开启' : '关闭' }}</span>
              <span class="meta-sep" aria-hidden="true">·</span>
              <span v-if="feature.overridden" :data-test="`feature-${feature.key}-updated`">
                最近修改：{{ feature.updatedBy || '未知' }} · {{ formatTime(feature.updatedAt) }}
              </span>
              <span v-else>当前跟随配置文件</span>
            </p>
          </div>

          <div class="feature-actions">
            <el-switch
              :model-value="feature.enabled"
              :disabled="!isAdmin || switching === feature.key"
              :loading="switching === feature.key"
              :aria-label="`${feature.enabled ? '关闭' : '开启'}${feature.name}`"
              :data-test="`feature-${feature.key}-switch`"
              @change="(value: string | number | boolean) => onToggle(feature, value)"
            />
            <el-button
              v-if="isAdmin && feature.overridden"
              link
              size="small"
              :disabled="switching === feature.key"
              :data-test="`feature-${feature.key}-reset`"
              @click="onReset(feature)"
            >
              恢复默认（{{ feature.defaultEnabled ? '开启' : '关闭' }}）
            </el-button>
          </div>
        </li>
      </ul>

      <div v-else-if="!loading" class="da-empty" data-test="feature-empty">
        <p class="da-empty__title">暂无可配置的功能开关</p>
        <p class="da-empty__hint">服务端尚未登记任何运行时功能；请联系管理员确认服务版本。</p>
      </div>
    </el-card>
  </section>
</template>

<style scoped>
.ops-features {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
}

.card-title {
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.feature-list {
  display: flex;
  flex-direction: column;
  margin: 0;
  padding: 0;
  list-style: none;
}

.feature-item {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--da-space-5);
  padding: var(--da-space-4) 0;
  border-bottom: 1px solid var(--da-border);
}

.feature-item:first-child {
  padding-top: 0;
}

.feature-item:last-child {
  padding-bottom: 0;
  border-bottom: none;
}

.feature-main {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
  min-width: 0;
}

.feature-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--da-space-2);
}

.feature-name {
  color: var(--da-text-strong);
  font-size: var(--da-font-md);
  font-weight: var(--da-weight-semibold);
}

.feature-desc,
.feature-hint,
.feature-meta {
  margin: 0;
  line-height: var(--da-line-relaxed);
  overflow-wrap: anywhere;
}

.feature-desc {
  color: var(--da-text);
  font-size: var(--da-font-base);
}

.feature-hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.feature-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0 var(--da-space-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.meta-sep {
  color: var(--da-border-strong);
}

.feature-actions {
  display: flex;
  flex: none;
  flex-direction: column;
  align-items: flex-end;
  gap: var(--da-space-2);
  min-width: 120px;
}

@media (max-width: 720px) {
  .feature-item {
    flex-direction: column;
    gap: var(--da-space-3);
  }

  .feature-actions {
    flex-direction: row;
    align-items: center;
  }
}
</style>
