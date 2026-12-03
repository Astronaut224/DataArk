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
import { fetchTableBounds } from '@/api/datasources'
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

/**
 * 本次要补的表（可多选）。
 *
 * <p>后端按「同一任务同时只允许一条 RUNNING 补数」排队：多张表会一次建好，
 * 第一个立即执行，其余由调度器在前一个结束后自动拉起——不用再"跑完一张建下一张"。
 */
const selectedTables = ref<string[]>([])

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
  if (!selectedTables.value.length && tableOptions.value.length) {
    selectedTables.value = [tableOptions.value[0].value]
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

const probing = ref(false)

/**
 * 探测区间：让后端跑一次 `SELECT MIN(col), MAX(col)` 并回填左闭右开区间。
 *
 * <p>为什么需要：补数区间是右开区间的，人工填 MAX 会漏掉最后一行；
 * 以前还得去数据库里写 SQL 查 min/max。
 */
async function onProbeBounds() {
  const sourceId = props.task?.source?.id
  const table = (selectedTables.value[0] ?? form.value.tableName).trim()
  const column = form.value.rangeColumn.trim()
  if (!sourceId || !table || !column) {
    notifyError('请先选择表并填写分片列')
    return
  }
  probing.value = true
  try {
    const bounds = await fetchTableBounds(sourceId, table, column)
    if (!bounds.suggestedStart || !bounds.suggestedEnd) {
      notifyError(
        `已取到 min=${bounds.min ?? '空'} max=${bounds.max ?? '空'}，但该列类型无法自动给出建议区间（${bounds.kind}），请手动填写`,
      )
      return
    }
    form.value.rangeStart = bounds.suggestedStart
    form.value.rangeEnd = bounds.suggestedEnd
    notifySuccess(`已填充区间：${bounds.suggestedStart} → ${bounds.suggestedEnd}（不含）`)
  } catch (error) {
    notifyError(errorMessage(error, '探测区间失败'))
  } finally {
    probing.value = false
  }
}

async function onCreateAndStart() {
  if (!props.task) {
    return
  }
  const tables = [...new Set(selectedTables.value.filter((table) => table.trim()))]
  if (tables.length === 0 || !form.value.rangeColumn.trim()) {
    notifyError('请选择要补的表并填写分片列')
    return
  }
  busy.value = true
  try {
    // 每张表一个作业：后端保证同任务只有一条 RUNNING，其余排队，结束后自动接上
    const created = []
    for (const table of tables) {
      created.push(await createBackfill(props.task.id, { ...form.value, tableName: table }))
    }
    const first = created[0]
    current.value = first
    await loadShards(first.id)
    const started = await startBackfill(first.id)
    current.value = started
    await loadShards(started.id)
    await load()
    emit('changed')

    if (created.length > 1) {
      notifySuccess(
        `已创建 ${created.length} 个补数作业：${tables[0]} 开始执行，其余 ${created.length - 1} 个自动排队`
      )
    } else {
      notifySuccess(`已规划 ${started.totalShards} 个分片，开始执行`)
    }
    if (started.status === 'SUCCEEDED') {
      notifySuccess(`补数完成，写入 ${started.rowsLoaded} 行`)
    } else if (started.status === 'PARTIAL' || started.status === 'FAILED') {
      notifyError(`补数未全部成功：${started.message ?? ''}`)
    }
  } catch (error) {
    notifyError(errorMessage(error, '创建补数作业失败'))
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
        <el-select
          v-model="selectedTables"
          multiple
          collapse-tags
          collapse-tags-tooltip
          data-test="backfill-table"
        >
          <el-option v-for="item in tableOptions" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
        <span class="hint">可多选：第一个立即执行，其余自动排队，前一个结束后接着跑</span>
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
        <el-button
          size="small"
          :loading="probing"
          data-test="backfill-probe"
          style="margin-left: 8px"
          @click="onProbeBounds"
        >探测区间</el-button>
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
