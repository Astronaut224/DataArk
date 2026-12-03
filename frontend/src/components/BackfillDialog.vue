<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useAutoRefresh } from '@/composables/useAutoRefresh'
import {
  cancelBackfill,
  createBackfill,
  getBackfill,
  listBackfills,
  listShards,
  retryFailedBackfill,
  startBackfill,
} from '@/api/backfill'
import { errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import {
  BACKFILL_STATUS_LABEL,
  BACKFILL_STATUS_TAG,
  SHARD_STATUS_LABEL,
  type BackfillJob,
  type BackfillPayload,
  type BackfillShard,
  type SyncTask,
} from '@/types/task'

const props = defineProps<{
  modelValue: boolean
  task: SyncTask | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  changed: []
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const form = ref<BackfillPayload>({
  tableName: '',
  mode: 'KEY',
  rangeColumn: 'id',
  rangeStart: '1',
  rangeEnd: '100000',
  shardCount: 4,
  batchSize: 2000,
  maxAttempts: 3,
})

const jobs = ref<BackfillJob[]>([])
const shards = ref<BackfillShard[]>([])
const current = ref<BackfillJob | null>(null)
const loading = ref(false)
const busy = ref(false)

/** 未配置 sequence 列时，补数与实时同步并发会被后端拒绝（B07）。 */
const sequenceProtected = computed(() => !!props.task?.sequenceColumn)

const tableOptions = computed(() =>
  (props.task?.tables ?? []).map((table) => ({
    label: table.sourceTable,
    value: table.sourceTable.includes('.') ? table.sourceTable.split('.').pop()! : table.sourceTable,
  })),
)

watch(visible, async (open) => {
  if (!open || !props.task) {
    return
  }
  if (!form.value.tableName && tableOptions.value.length) {
    form.value.tableName = tableOptions.value[0].value
  }
  current.value = null
  shards.value = []
  await load()
})

async function load() {
  if (!props.task) {
    return
  }
  loading.value = true
  try {
    const list = await listBackfills(props.task.id)
    jobs.value = Array.isArray(list) ? list : []
    if (!current.value && jobs.value.length) {
      current.value = jobs.value[0]
      await loadShards(current.value.id)
    }
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    loading.value = false
  }
}

async function loadShards(jobId: string) {
  try {
    const list = await listShards(jobId)
    shards.value = Array.isArray(list) ? list : []
  } catch (error) {
    shards.value = []
    notifyError(errorMessage(error))
  }
}

async function onCreateAndStart() {
  if (!props.task) {
    return
  }
  if (!form.value.tableName.trim() || !form.value.rangeColumn.trim()) {
    notifyError('请填写表名与分片列')
    return
  }
  busy.value = true
  try {
    const created = await createBackfill(props.task.id, { ...form.value })
    notifySuccess(`已规划 ${created.totalShards} 个分片，开始执行`)
    current.value = created
    await loadShards(created.id)
    const started = await startBackfill(created.id)
    current.value = started
    await loadShards(started.id)
    await load()
    emit('changed')
    if (started.status === 'SUCCEEDED') {
      notifySuccess(`补数完成，写入 ${started.rowsLoaded} 行`)
    } else if (started.status === 'PARTIAL' || started.status === 'FAILED') {
      notifyError(`补数未全部成功：${started.message ?? ''}`)
    }
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busy.value = false
  }
}

async function onRefresh() {
  if (!current.value) {
    return
  }
  busy.value = true
  try {
    const [job, list] = await Promise.all([getBackfill(current.value.id), listShards(current.value.id)])
    current.value = job
    shards.value = list
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busy.value = false
  }
}

/**
 * 补数进度自动刷新（V0.4）。
 *
 * <p>补数是**平台自己线程池里跑的**，终态与分片推进在服务端立即可知——过去却要求
 * 用户每隔几秒点一次「刷新进度」，这是纯浪费。
 *
 * <p>边界：只在弹窗可见**且当前作业非终态**时轮询；终态（SUCCEEDED/PARTIAL/FAILED/
 * CANCELED）立即停。失败不弹提示（静默），否则网络抖动会在弹窗里刷一串红条。
 */
const jobActive = computed(
  () => current.value?.status === 'PLANNED' || current.value?.status === 'RUNNING',
)

async function pollProgress(): Promise<void> {
  if (!current.value) return
  // 不置 busy：busy 会禁用「取消/重试」按钮，自动刷新期间用户必须还能操作
  const [job, list] = await Promise.all([
    getBackfill(current.value.id),
    listShards(current.value.id),
  ])
  current.value = job
  shards.value = list
  // 作业刚从进行中变终态：主动通知父页刷新（列表页的运行数、总览的补数卡片要跟着变）
  if (!jobActive.value) {
    emit('changed')
  }
}

const { lastRunAt: progressUpdatedAt } = useAutoRefresh({
  intervalMs: 3000,
  enabled: computed(() => visible.value && jobActive.value),
  run: () => pollProgress(),
  storageKey: 'dataark.auto.backfill',
})

async function onCancel() {
  if (!current.value) {
    return
  }
  busy.value = true
  try {
    current.value = await cancelBackfill(current.value.id)
    await loadShards(current.value.id)
    await load()
    emit('changed')
    notifySuccess('已取消补数作业')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busy.value = false
  }
}

async function onRetry() {
  if (!current.value) {
    return
  }
  busy.value = true
  try {
    current.value = await retryFailedBackfill(current.value.id)
    await loadShards(current.value.id)
    await load()
    emit('changed')
    notifySuccess('已重试失败分片')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busy.value = false
  }
}

function progressText(job: BackfillJob): string {
  return `${job.succeededShards}/${job.totalShards} 片成功${job.failedShards ? `，${job.failedShards} 片失败` : ''}`
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`历史补数 · ${task?.name ?? ''}`"
    width="min(980px, 94vw)"
    top="7vh"
    data-test="backfill-dialog"
  >
    <el-alert
      v-if="task && !sequenceProtected"
      class="concurrency-warning"
      type="warning"
      :closable="false"
      show-icon
      data-test="backfill-concurrency-warning"
      title="该任务未配置 sequence 列：补数与实时同步并发写同一张表会互相覆盖"
      description="实测迟到的旧值会覆盖新值（ADR-0013）。若任务正在实时同步，补数会被拒绝：请先停止实时任务，或为该任务配置 sequence 列。"
    />

    <el-form label-width="96px" class="backfill-form">
      <el-form-item label="同步表" required>
        <el-select v-model="form.tableName" data-test="backfill-table">
          <el-option v-for="item in tableOptions" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
        <span class="hint">只能选任务里已配置的表</span>
      </el-form-item>
      <el-form-item label="分片方式">
        <el-radio-group v-model="form.mode" data-test="backfill-mode">
          <el-radio-button label="KEY">主键区间</el-radio-button>
          <el-radio-button label="TIME">时间区间</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="分片列" required>
        <el-input v-model="form.rangeColumn" data-test="backfill-column" style="width: 200px" />
        <span class="hint">{{ form.mode === 'KEY' ? '整型主键列，如 id' : '时间列，如 created_at' }}</span>
      </el-form-item>
      <el-form-item label="区间" required>
        <el-input v-model="form.rangeStart" data-test="backfill-start" style="width: 220px" />
        <span class="range-sep">→</span>
        <el-input v-model="form.rangeEnd" data-test="backfill-end" style="width: 220px" />
        <span class="hint">{{ form.mode === 'KEY' ? '整数，左闭右开' : 'ISO 时间，左闭右开，如 2026-01-01T00:00:00' }}</span>
      </el-form-item>
      <el-form-item label="分片数">
        <el-input-number v-model="form.shardCount" :min="1" :max="256" data-test="backfill-shards" />
        <span class="hint">每批 {{ form.batchSize }} 行，最多重试 {{ form.maxAttempts }} 次</span>
      </el-form-item>
    </el-form>

    <div class="actions">
      <el-button type="primary" :loading="busy" data-test="backfill-create" @click="onCreateAndStart">
        创建并执行
      </el-button>
      <el-button :loading="loading" data-test="backfill-list-refresh" @click="load">刷新列表</el-button>
      <span v-if="jobs.length" class="hint">该任务共有 {{ jobs.length }} 次补数记录</span>
    </div>

    <div v-if="current" class="progress" data-test="backfill-progress">
      <div class="progress-head">
        <el-tag :type="BACKFILL_STATUS_TAG[current.status]" size="small" data-test="backfill-status">
          {{ BACKFILL_STATUS_LABEL[current.status] }}
        </el-tag>
        <span class="progress-text">
          {{ progressText(current) }} · 已写入 {{ current.rowsLoaded }} 行
          <template v-if="current.message"> · {{ current.message }}</template>
        </span>
        <div class="progress-buttons">
          <!-- 自动刷新只在作业进行中生效；给一个"正在自动跟随"的提示，免得用户以为按钮坏了 -->
          <span
            v-if="jobActive && progressUpdatedAt"
            class="auto-hint"
            data-test="backfill-auto-hint"
          >自动刷新中</span>
          <el-button link type="primary" :loading="busy" data-test="backfill-refresh" @click="onRefresh">刷新进度</el-button>
          <el-button
            v-if="current.status === 'RUNNING' || current.status === 'PLANNED'"
            link
            type="danger"
            :loading="busy"
            data-test="backfill-cancel"
            @click="onCancel"
          >取消</el-button>
          <el-button
            v-if="current.status === 'PARTIAL' || current.status === 'FAILED'"
            link
            type="primary"
            :loading="busy"
            data-test="backfill-retry"
            @click="onRetry"
          >重试失败分片</el-button>
        </div>
      </div>

      <el-table :data="shards" size="small" max-height="240" data-test="backfill-shards-table">
        <el-table-column label="分片" width="70">
          <template #default="{ row }">#{{ row.shardIndex }}</template>
        </el-table-column>
        <el-table-column label="条件" min-width="280">
          <template #default="{ row }"><span class="mono">{{ row.predicate }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">{{ SHARD_STATUS_LABEL[row.status as keyof typeof SHARD_STATUS_LABEL] }}</template>
        </el-table-column>
        <el-table-column label="尝试" width="70">
          <template #default="{ row }">{{ row.attempts }}</template>
        </el-table-column>
        <el-table-column label="读取/写入" width="120">
          <template #default="{ row }">{{ row.rowsRead }} / {{ row.rowsLoaded }}</template>
        </el-table-column>
        <el-table-column label="错误" min-width="180">
          <template #default="{ row }"><span class="error">{{ row.lastError || '-' }}</span></template>
        </el-table-column>
      </el-table>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.concurrency-warning {
  margin-bottom: 12px;
}
.backfill-form :deep(.el-select) {
  width: 260px;
}
.hint {
  margin-left: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.range-sep {
  margin: 0 8px;
  color: var(--el-text-color-secondary);
}
.actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 8px 0 12px;
}
.progress-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.progress-text {
  font-size: 13px;
  color: var(--el-text-color-regular);
}
.progress-buttons {
  margin-left: auto;
  display: flex;
  gap: 4px;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
}
.error {
  color: var(--el-color-danger);
  font-size: 12px;
}
</style>
