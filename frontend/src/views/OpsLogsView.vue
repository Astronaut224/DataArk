<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { listRuns } from '@/api/overview'
import OpsTabs from '@/components/OpsTabs.vue'
import LiveBadge from '@/components/LiveBadge.vue'
import { useAutoRefresh, type RefreshSource } from '@/composables/useAutoRefresh'
import { RUN_STATUS_LABEL, RUN_STATUS_TAG, type RunStatus } from '@/types/task'
import { errorMessage } from '@/utils/feedback'
import type { OverviewRunItem } from '@/types/overview'

/**
 * 运维中心 → 运行日志（V0.3.0）。
 *
 * 这里展示的是**平台自己的运行记录**（谁在什么时候提交、结果如何、错误摘要）。
 * Flink 作业内部日志（TaskManager stdout / checkpoint 日志）平台尚未采集，
 * 因此页面上明确写出「未接入」，而不是给一个假的日志流。
 */
const router = useRouter()

const items = ref<OverviewRunItem[]>([])
const loading = ref(false)
const error = ref('')
const status = ref('')
const limit = ref(50)
const selected = ref<OverviewRunItem | null>(null)
const drawerVisible = ref(false)

const STATUS_OPTIONS = Object.keys(RUN_STATUS_LABEL) as RunStatus[]

async function load(mode: RefreshSource = 'manual'): Promise<void> {
  if (mode === 'manual') loading.value = true
  try {
    items.value = await listRuns({
      limit: limit.value,
      ...(status.value ? { status: status.value } : {}),
    })
    // 只有成功才清错误条：自动刷新失败时清掉上一次的错误，会让人以为已经恢复
    error.value = ''
  } catch (cause) {
    if (mode === 'auto') {
      // 保留上一次的列表：运维正在看某条失败记录时，不该因为一次抖动整表清空
      throw cause
    }
    items.value = []
    error.value = errorMessage(cause, '运行日志加载失败')
  } finally {
    if (mode === 'manual') loading.value = false
  }
}

/** 运行日志 15 秒一轮：新运行记录什么时候出现是可预期的，但不需要秒级。 */
const {
  lastRunAt: lastUpdatedAt,
  manualRefreshing,
  degraded: refreshDegraded,
  paused: refreshPaused,
  suspended: refreshSuspended,
  refreshNow,
  togglePause,
} = useAutoRefresh({
  intervalMs: 15_000,
  enabled: true,
  run: (source) => load(source),
  storageKey: 'dataark.auto.ops-logs',
})

function openDetail(row: OverviewRunItem): void {
  selected.value = row
  drawerVisible.value = true
}

function toTask(taskId: string): void {
  void router.push({ name: 'task-detail', params: { id: taskId } })
}

function formatTime(value?: string | null): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

const selectedDuration = computed(() => {
  const row = selected.value
  if (!row?.startedAt) return '—'
  const end = row.endedAt ? new Date(row.endedAt).getTime() : Date.now()
  const sec = Math.round((end - new Date(row.startedAt).getTime()) / 1000)
  if (sec < 0) return '—'
  if (sec < 60) return `${sec} 秒`
  if (sec < 3600) return `${Math.floor(sec / 60)} 分 ${sec % 60} 秒`
  return `${Math.floor(sec / 3600)} 小时 ${Math.floor((sec % 3600) / 60)} 分`
})

onMounted(load)
</script>

<template>
  <section class="ops-page">
    <header class="da-page-head">
      <div>
        <h2>运维中心</h2>
        <p class="da-page-sub">任务执行记录与错误摘要，用于定位失败原因。完整 Flink 作业日志尚未接入。</p>
      </div>
    </header>

    <OpsTabs />

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="平台采集的是运行记录（状态、触发方式、错误摘要、时间），未采集 Flink TaskManager 内部日志流。"
      data-test="ops-logs-notice"
    />

    <div class="toolbar">
      <el-select v-model="status" placeholder="全部状态" clearable class="status-select" data-test="ops-logs-status" @change="() => load('manual')">
        <el-option v-for="s in STATUS_OPTIONS" :key="s" :label="RUN_STATUS_LABEL[s]" :value="s" />
      </el-select>
      <el-select v-model="limit" class="limit-select" data-test="ops-logs-limit" @change="() => load('manual')">
        <el-option :value="20" label="最近 20 条" />
        <el-option :value="50" label="最近 50 条" />
        <el-option :value="100" label="最近 100 条" />
      </el-select>
      <el-button :loading="manualRefreshing" data-test="ops-logs-refresh" @click="refreshNow">刷新</el-button>
      <span class="hint">共 {{ items.length }} 条</span>
      <LiveBadge
        :last-updated-at="lastUpdatedAt"
        :interval-ms="15_000"
        :paused="refreshPaused"
        :degraded="refreshDegraded"
        :suspended="refreshSuspended"
        @toggle="togglePause"
      />
    </div>

    <el-alert v-if="error" type="error" show-icon :closable="false" :title="error" data-test="ops-logs-error" />

    <el-table
      v-loading="loading"
      :data="items"
      size="small"
      data-test="ops-logs-table"
      empty-text="没有运行记录：提交任务后这里会出现记录"
      @row-click="(row: OverviewRunItem) => openDetail(row)"
    >
      <el-table-column label="时间" width="160">
        <template #default="{ row }"><span class="da-num">{{ formatTime(row.createdAt) }}</span></template>
      </el-table-column>
      <el-table-column label="任务" min-width="180">
        <template #default="{ row }">
          <el-button link type="primary" @click.stop="toTask(row.taskId)">{{ row.taskName }}</el-button>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="RUN_STATUS_TAG[row.status as RunStatus] ?? 'info'">
            {{ RUN_STATUS_LABEL[row.status as RunStatus] ?? row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="触发" width="90">
        <template #default="{ row }">{{ row.trigger === 'RESUME' ? '恢复' : '提交' }}</template>
      </el-table-column>
      <el-table-column label="摘要" min-width="300">
        <template #default="{ row }">
          <span class="message">{{ row.message || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="90">
        <template #default="{ row }">
          <el-button link type="primary" data-test="ops-logs-detail" @click.stop="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-drawer v-model="drawerVisible" title="运行记录详情" size="480px" data-test="ops-logs-drawer">
      <template v-if="selected">
        <dl class="kv">
          <dt>任务</dt>
          <dd>{{ selected.taskName }}</dd>
          <dt>运行 ID</dt>
          <dd class="da-mono">{{ selected.id }}</dd>
          <dt>状态</dt>
          <dd>{{ RUN_STATUS_LABEL[selected.status as RunStatus] ?? selected.status }}</dd>
          <dt>触发方式</dt>
          <dd>{{ selected.trigger === 'RESUME' ? '从保存点恢复' : '提交' }}</dd>
          <dt>创建时间</dt>
          <dd>{{ formatTime(selected.createdAt) }}</dd>
          <dt>开始时间</dt>
          <dd>{{ formatTime(selected.startedAt) }}</dd>
          <dt>结束时间</dt>
          <dd>{{ formatTime(selected.endedAt) }}</dd>
          <dt>耗时</dt>
          <dd>{{ selectedDuration }}</dd>
        </dl>
        <h4>错误 / 摘要</h4>
        <pre class="message-block">{{ selected.message || '（无摘要）' }}</pre>
        <el-button type="primary" @click="toTask(selected.taskId)">进入任务详情</el-button>
      </template>
    </el-drawer>
  </section>
</template>

<style scoped>
.ops-page {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
}

.toolbar {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  flex: none;
}

.status-select {
  width: 150px;
}

.limit-select {
  width: 130px;
}

.hint {
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.message {
  display: block;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.kv {
  display: grid;
  grid-template-columns: 96px minmax(0, 1fr);
  gap: 0;
  margin: 0;
  border: 1px solid var(--da-border);
  border-radius: 6px;
}

.kv dt,
.kv dd {
  margin: 0;
  padding: var(--da-space-2);
  border-bottom: 1px solid var(--da-border);
  font-size: var(--da-font-sm);
}

.kv dt {
  background: var(--el-fill-color-lighter);
  color: var(--da-text-muted);
}

.kv dd {
  overflow-wrap: anywhere;
}

h4 {
  margin: var(--da-space-4) 0 var(--da-space-2);
  font-size: var(--da-font-base);
}

.message-block {
  margin: 0 0 var(--da-space-3);
  padding: var(--da-space-2);
  max-height: 40vh;
  overflow: auto;
  background: var(--el-fill-color-light);
  border-radius: 6px;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: 1.5;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
</style>
