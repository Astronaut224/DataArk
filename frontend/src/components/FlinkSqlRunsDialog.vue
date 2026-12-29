<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useAutoRefresh } from '@/composables/useAutoRefresh'
import {
  isFlinkSqlDisabled,
  listFlinkSqlRuns,
  startFlinkSqlRun,
  stopFlinkSqlRun,
} from '@/api/flinkSql'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import type { FlinkSqlRun, FlinkSqlRunStatus, FlinkSqlTask } from '@/types/flinkSql'

const props = defineProps<{
  modelValue: boolean
  task: FlinkSqlTask | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const STATUS_LABEL: Record<FlinkSqlRunStatus, string> = {
  SUBMITTING: '提交中',
  RUNNING: '运行中',
  STOPPING: '停止中',
  STOPPED: '已停止',
  CANCELED: '已取消',
  FAILED: '失败',
  FINISHED: '已完成',
}

const STATUS_TAG: Record<FlinkSqlRunStatus, 'primary' | 'success' | 'info' | 'warning' | 'danger'> = {
  SUBMITTING: 'info',
  RUNNING: 'success',
  STOPPING: 'warning',
  STOPPED: 'info',
  CANCELED: 'info',
  FAILED: 'danger',
  FINISHED: 'success',
}

const ACTIVE_STATUSES: FlinkSqlRunStatus[] = ['SUBMITTING', 'RUNNING', 'STOPPING']

function statusLabel(status: FlinkSqlRunStatus): string {
  return STATUS_LABEL[status]
}

function statusTag(status: FlinkSqlRunStatus): 'primary' | 'success' | 'info' | 'warning' | 'danger' {
  return STATUS_TAG[status]
}

const runs = ref<FlinkSqlRun[]>([])
const loading = ref(false)
const error = ref('')
const startingBusy = ref(false)
const busyRunId = ref('')
const selectedRunId = ref('')

const selectedRun = computed(() => runs.value.find((run) => run.id === selectedRunId.value) ?? null)
const hasActiveRun = computed(() => runs.value.some((run) => ACTIVE_STATUSES.includes(run.status)))

watch(
  visible,
  (open) => {
    if (open) {
      selectedRunId.value = ''
      error.value = ''
      runs.value = []
      void load()
    }
  },
  { immediate: true },
)

async function load(silent = false): Promise<void> {
  if (!props.task) {
    return
  }
  if (!silent) {
    loading.value = true
    error.value = ''
  }
  try {
    const list = await listFlinkSqlRuns(props.task.id)
    runs.value = Array.isArray(list) ? list : []
    error.value = ''
  } catch (e) {
    const message = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `读取运行记录失败：${errorMessage(e)}`
    if (silent) {
      throw e
    }
    error.value = message
    notifyError(message)
  } finally {
    if (!silent) {
      loading.value = false
    }
  }
}

const { lastRunAt: polledAt } = useAutoRefresh({
  intervalMs: 3000,
  enabled: () => visible.value && hasActiveRun.value,
  run: () => load(true),
  storageKey: 'dataark.auto.flink-sql-run-list',
})

async function onStart(): Promise<void> {
  if (!props.task || startingBusy.value) {
    return
  }
  startingBusy.value = true
  error.value = ''
  try {
    const run = await startFlinkSqlRun(props.task.id)
    if (run.status === 'FAILED') {
      notifyError(run.message || '提交失败，请查看运行记录中的原因')
    } else {
      notifySuccess(`已提交到专属集群，job ${shortJobId(run.jobId)}`)
    }
    try {
      await load(true)
    } catch {
      // 启动已经成功；列表刷新失败由下一次手动/自动刷新恢复，不能误报为启动失败。
    }
  } catch (e) {
    const message = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : errorMessage(e, '启动 Flink SQL 运行失败')
    error.value = message
    notifyError(message)
  } finally {
    startingBusy.value = false
  }
}

async function onStop(run: FlinkSqlRun): Promise<void> {
  const confirmed = await confirmDanger(
    '停止将取消 Flink 作业、不生成保存点，并立即回收集群；已写入目标表的数据不会回滚。'
      + '确定停止这次运行吗？',
    '停止 Flink SQL 运行',
  )
  if (!confirmed) {
    return
  }
  if (busyRunId.value) {
    return
  }
  busyRunId.value = run.id
  error.value = ''
  try {
    const updated = await stopFlinkSqlRun(run.id)
    notifySuccess(`已请求停止（当前：${statusLabel(updated.status)}）`)
    try {
      await load(true)
    } catch {
      // 停止请求已发出；状态刷新失败时保留上一条状态，等待自动/手动刷新。
    }
  } catch (e) {
    const message = errorMessage(e, '停止 Flink SQL 运行失败')
    error.value = message
    notifyError(message)
  } finally {
    busyRunId.value = ''
  }
}

function selectRun(run: FlinkSqlRun): void {
  selectedRunId.value = run.id
}

function canStop(run: FlinkSqlRun): boolean {
  return run.status === 'RUNNING' && Boolean(run.jobId)
}

function shortJobId(jobId?: string | null): string {
  return jobId ? jobId.slice(0, 12) : '—'
}

function formatTime(value?: string | null): string {
  if (!value) {
    return '—'
  }
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

/** 启动按钮在提交中或存在活跃运行时禁用；按钮的 title 说明原因，避免只有灰按钮没有解释。 */
const startDisabled = computed(
  () => loading.value || startingBusy.value || hasActiveRun.value || !props.task,
)
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`运行记录 · ${task?.name ?? ''}`"
    width="min(1080px, 96vw)"
    top="6vh"
    data-test="flink-sql-runs-dialog"
  >
    <div class="run-toolbar">
      <div class="run-toolbar__hint">
        <el-tag size="small" effect="plain">当前版本 v{{ task?.currentVersion ?? '-' }}</el-tag>
        <span>
          启动会申请专属 Flink 集群（并行度固定 1）；停止 = 取消，不生成保存点。首期只支持启动、查看与停止。
        </span>
      </div>
      <div class="run-toolbar__actions">
        <span v-if="polledAt" class="auto-hint" data-test="flink-sql-runs-auto-hint">自动刷新中</span>
        <el-button :loading="loading" data-test="flink-sql-runs-refresh" @click="() => load()">
          刷新
        </el-button>
        <el-button
          type="primary"
          :loading="startingBusy"
          :disabled="startDisabled"
          :title="hasActiveRun ? '存在活跃运行，请先停止；不会重复启动' : undefined"
          data-test="flink-sql-run-start"
          @click="onStart"
        >
          启动运行
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      data-test="flink-sql-runs-error"
    />

    <el-table
      v-loading="loading"
      :data="runs"
      row-key="id"
      size="small"
      empty-text="暂无运行记录"
      data-test="flink-sql-runs-table"
    >
      <el-table-column label="状态" width="160">
        <template #default="{ row }">
          <span class="status-cell" :data-test="`flink-sql-run-status-${row.id}`">
            <el-tag :type="statusTag(row.status)" effect="light" size="small">
              {{ statusLabel(row.status) }}
            </el-tag>
            <el-tag
              v-if="row.flinkState === 'RESTARTING'"
              type="warning"
              effect="plain"
              size="small"
              :data-test="`flink-sql-run-restarting-${row.id}`"
            >
              Flink 重启中
            </el-tag>
          </span>
        </template>
      </el-table-column>
      <el-table-column label="作业 ID" min-width="176">
        <template #default="{ row }">
          <span class="da-mono job-id" :title="row.jobId ?? '尚未获得 Job ID'">
            {{ shortJobId(row.jobId) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="版本" width="72">
        <template #default="{ row }">v{{ row.taskVersion }}</template>
      </el-table-column>
      <el-table-column label="开始时间" min-width="168">
        <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
      </el-table-column>
      <el-table-column label="状态说明 / 失败原因" min-width="240">
        <template #default="{ row }">
          <span class="message" :title="row.message ?? ''">{{ row.message || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150">
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            :data-test="`flink-sql-run-detail-button-${row.id}`"
            @click="selectRun(row)"
          >
            详情
          </el-button>
          <el-button
            v-if="canStop(row)"
            link
            type="danger"
            :loading="busyRunId === row.id"
            :disabled="Boolean(busyRunId) && busyRunId !== row.id"
            :data-test="`flink-sql-run-stop-${row.id}`"
            @click="onStop(row)"
          >
            停止
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <section v-if="selectedRun" class="run-detail" data-test="flink-sql-run-detail">
      <header class="run-detail__head">
        <h3>运行详情</h3>
        <el-tag :type="statusTag(selectedRun.status)" effect="light" size="small">
          {{ statusLabel(selectedRun.status) }}
        </el-tag>
        <el-tag
          v-if="selectedRun.flinkState === 'RESTARTING'"
          type="warning"
          effect="plain"
          size="small"
          data-test="flink-sql-run-detail-restarting"
        >
          Flink 重启中
        </el-tag>
      </header>
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="运行 ID">
          <span class="da-mono">{{ selectedRun.id }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="任务版本">v{{ selectedRun.taskVersion }}</el-descriptions-item>
        <el-descriptions-item label="作业 ID" :span="2">
          <span class="da-mono">{{ selectedRun.jobId || '—' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="作业名" :span="2">{{ selectedRun.jobName }}</el-descriptions-item>
        <el-descriptions-item label="Flink 原始状态">{{ selectedRun.flinkState || '—' }}</el-descriptions-item>
        <el-descriptions-item label="专属集群">{{ selectedRun.clusterId || '—' }}</el-descriptions-item>
        <el-descriptions-item label="触发方式">{{ selectedRun.trigger }}</el-descriptions-item>
        <el-descriptions-item label="并行度">{{ selectedRun.parallelism }}</el-descriptions-item>
        <el-descriptions-item label="创建人">{{ selectedRun.createdBy }}</el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ formatTime(selectedRun.createdAt) }}</el-descriptions-item>
        <el-descriptions-item label="开始时间">{{ formatTime(selectedRun.startedAt) }}</el-descriptions-item>
        <el-descriptions-item label="结束时间">{{ formatTime(selectedRun.endedAt) }}</el-descriptions-item>
        <el-descriptions-item label="最近更新" :span="2">
          {{ formatTime(selectedRun.updatedAt) }}
        </el-descriptions-item>
      </el-descriptions>
      <el-alert
        v-if="selectedRun.message"
        class="run-detail__message"
        :type="selectedRun.flinkState === 'RESTARTING' ? 'warning' : 'info'"
        :closable="false"
        :title="selectedRun.message"
        data-test="flink-sql-run-detail-message"
      />
    </section>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.run-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-3);
  margin-bottom: var(--da-space-3);
}

.run-toolbar__hint {
  display: flex;
  flex: 1 1 420px;
  align-items: center;
  gap: var(--da-space-2);
  min-width: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.5;
}

.run-toolbar__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-1);
}

.auto-hint {
  margin-right: var(--da-space-1);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.job-id {
  color: var(--da-text-strong);
}

.status-cell {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-1);
}

.message {
  display: block;
  overflow: hidden;
  color: var(--da-text);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.run-detail {
  margin-top: var(--da-space-4);
}

.run-detail__head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
}

.run-detail__head h3 {
  margin: 0;
  color: var(--da-text-strong);
  font-size: var(--da-font-md);
}

.run-detail__message {
  margin-top: var(--da-space-3);
}
</style>
