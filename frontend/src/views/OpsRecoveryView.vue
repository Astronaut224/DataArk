<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import OpsTabs from '@/components/OpsTabs.vue'
import LiveBadge from '@/components/LiveBadge.vue'
import RecoveryConfirmDialog from '@/components/RecoveryConfirmDialog.vue'
import { useAutoRefresh, type RefreshSource } from '@/composables/useAutoRefresh'
import {
  cancelJob,
  confirmFullRestart,
  createJob,
  getJob,
  listCandidates,
  listJobs,
  startJob,
} from '@/api/recovery'
import {
  RECOVERY_ITEM_STATUS_LABEL,
  RECOVERY_ITEM_STATUS_TAG,
  RECOVERY_JOB_STATUS_LABEL,
  RECOVERY_JOB_STATUS_TAG,
  RECOVERY_SOURCE_LABEL,
  RECOVERY_SOURCE_TAG,
  type RecoveryCandidate,
  type RecoveryItem,
  type RecoveryJob,
} from '@/types/recovery'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'

/**
 * 运维中心 → 作业恢复（ADR-0057 / B69 A3）。
 *
 * <p>这是「JobManager 重建后作业不回」的批量恢复入口。界面上必须让人看清三件事，
 * 否则一键恢复会变成新的风险来源：
 * <ol>
 *   <li><b>创建计划 ≠ 提交作业</b>：第一步只落计划，按钮文案与提示都要说清楚；</li>
 *   <li><b>没有恢复源的任务不会被提交</b>：这类行标「需人工决定」，全量重扫必须人看完代价并写原因；</li>
 *   <li><b>"已提交"不等于"在跑"</b>：容量不足会排队，页面把排队单独标出来。</li>
 * </ol>
 */
const candidates = ref<RecoveryCandidate[]>([])
const jobs = ref<RecoveryJob[]>([])
const loading = ref(false)
const error = ref('')
const busy = ref(false)

/** 正在处理的会话；默认取「未结束的」那条，没有就取最近一条。 */
const currentJobId = ref<string | null>(null)

const currentJob = computed<RecoveryJob | null>(() => {
  if (!currentJobId.value) {
    return null
  }
  return jobs.value.find((job) => job.id === currentJobId.value) ?? null
})

const unfinishedJob = computed<RecoveryJob | null>(
  () => jobs.value.find((job) => job.status === 'PENDING' || job.status === 'RUNNING') ?? null,
)

/** 没有候选时不能建会话（后端也会 409）；已有未结束会话时同理，避免两个会话抢同一批任务。 */
const canCreate = computed(
  () => candidates.value.length > 0 && unfinishedJob.value === null && !busy.value,
)

const createDisabledReason = computed(() => {
  if (unfinishedJob.value) {
    return `已有未结束的恢复会话（${unfinishedJob.value.id}）：先启动或取消它`
  }
  if (candidates.value.length === 0) {
    return '当前没有需要恢复的作业'
  }
  return ''
})

const canStart = computed(() => {
  const status = currentJob.value?.status
  return status === 'PENDING' || status === 'INTERRUPTED'
})

const canCancel = computed(() => {
  const status = currentJob.value?.status
  return status === 'PENDING' || status === 'RUNNING'
})

const needDecisionItems = computed(
  () => currentJob.value?.items.filter((item) => item.status === 'NEED_DECISION') ?? [],
)

async function load(mode: RefreshSource = 'manual'): Promise<void> {
  if (mode === 'manual') {
    loading.value = true
  }
  try {
    const [candidateList, jobList] = await Promise.all([listCandidates(), listJobs(10)])
    candidates.value = candidateList
    jobs.value = jobList
    // 未结束的优先；否则保持当前选中的那条（刷新时不要跳走）
    const unfinished = jobList.find((job) => job.status === 'PENDING' || job.status === 'RUNNING')
    const preferred = unfinished?.id ?? currentJobId.value ?? jobList[0]?.id ?? null
    currentJobId.value = jobList.some((job) => job.id === preferred) ? preferred : (jobList[0]?.id ?? null)
    error.value = ''
  } catch (cause) {
    if (mode === 'auto') {
      // 自动刷新失败保留上次数据：恢复进行中不该因为一次抖动把进度清空
      throw cause
    }
    candidates.value = []
    jobs.value = []
    error.value = errorMessage(cause, '作业恢复状态加载失败')
  } finally {
    if (mode === 'manual') {
      loading.value = false
    }
  }
}

/** 只有会话在跑（或等着人点）时才需要密集轮询；跑完就停，别白白打后端。 */
const pollingEnabled = computed(() => {
  const status = currentJob.value?.status
  return status === 'RUNNING' || status === 'PENDING'
})

const {
  lastRunAt: lastUpdatedAt,
  manualRefreshing,
  degraded: refreshDegraded,
  paused: refreshPaused,
  suspended: refreshSuspended,
  refreshNow,
  togglePause,
} = useAutoRefresh({
  intervalMs: 3000,
  enabled: pollingEnabled,
  run: (source) => load(source),
  storageKey: 'dataark.auto.ops-recovery',
})

async function onCreate(): Promise<void> {
  if (!canCreate.value) {
    return
  }
  const confirmed = await confirmDanger(
    `将把当前 ${candidates.value.length} 个任务做成一份恢复计划。`
      + '这一步**不会提交任何作业**，计划生成后还需要再点「启动」才会逐个提交。',
    '创建恢复计划',
  )
  if (!confirmed) {
    return
  }
  busy.value = true
  try {
    const job = await createJob()
    currentJobId.value = job.id
    notifySuccess(`已创建恢复计划（${job.total} 个任务），尚未提交任何作业`)
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '创建恢复计划失败'))
  } finally {
    busy.value = false
  }
}

async function onStart(): Promise<void> {
  const job = currentJob.value
  if (!job || !canStart.value) {
    return
  }
  const confirmed = await confirmDanger(
    `将逐个提交 ${job.total} 个作业（单线程，容量不足会自动排队）。`
      + '提交的是实时同步：作业起来后这张表会开始实时写入。',
    '启动恢复',
  )
  if (!confirmed) {
    return
  }
  busy.value = true
  try {
    await startJob(job.id)
    notifySuccess('已开始恢复：进度会自动刷新')
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '启动恢复失败'))
  } finally {
    busy.value = false
  }
}

async function onCancel(): Promise<void> {
  const job = currentJob.value
  if (!job || !canCancel.value) {
    return
  }
  const confirmed = await confirmDanger(
    '取消后：还没提交的任务不会再提交；已经提交的作业不会被停掉（需要单独停止）。',
    '取消恢复会话',
  )
  if (!confirmed) {
    return
  }
  busy.value = true
  try {
    await cancelJob(job.id)
    notifySuccess('已取消：未执行的任务没有提交')
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '取消恢复会话失败'))
  } finally {
    busy.value = false
  }
}

// ---------------------------------------------------------------- 确认全量重扫

const confirmVisible = ref(false)
const confirmItem = ref<RecoveryItem | null>(null)

function openConfirm(item: RecoveryItem): void {
  confirmItem.value = item
  confirmVisible.value = true
}

async function doConfirmFullRestart(reason: string): Promise<void> {
  const job = currentJob.value
  const item = confirmItem.value
  if (!job || !item) {
    return
  }
  busy.value = true
  try {
    await confirmFullRestart(job.id, item.id, reason)
    notifySuccess(`已提交全量重扫：${item.taskName}`)
    confirmVisible.value = false
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '提交全量重扫失败'))
  } finally {
    busy.value = false
  }
}

function formatTime(value?: string | null): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

async function selectJob(jobId: string): Promise<void> {
  currentJobId.value = jobId
  try {
    // 列表里的会话已含明细；这里显式拉一次，保证刚切换过去看到的是最新状态
    const job = await getJob(jobId)
    jobs.value = jobs.value.map((item) => (item.id === job.id ? job : item))
  } catch (cause) {
    notifyError(errorMessage(cause, '会话详情加载失败'))
  }
}

onMounted(() => {
  void load()
})
</script>

<template>
  <section class="ops-page">
    <header class="da-page-head">
      <div>
        <h2>运维中心</h2>
        <p class="da-page-sub">
          JobManager 重建后作业不会自己回来：这里把「被 Flink 弄丢的作业」按恢复源批量拉起来。
        </p>
      </div>
    </header>

    <OpsTabs />

    <el-alert
      type="warning"
      :closable="false"
      show-icon
      data-test="recovery-notice"
    >
      <template #title>
        两步式：<strong>创建计划不会提交任何作业</strong>，点「启动」才会逐个提交；
        没有 checkpoint / 保存点的任务不会被提交，需要人工确认是否全量重扫。
      </template>
    </el-alert>

    <div class="toolbar">
      <el-button :loading="manualRefreshing" data-test="recovery-refresh" @click="refreshNow">刷新</el-button>
      <el-button
        type="primary"
        :disabled="!canCreate"
        :loading="busy"
        data-test="recovery-create"
        @click="onCreate"
      >
        创建恢复计划（不提交作业）
      </el-button>
      <span v-if="createDisabledReason" class="hint" data-test="recovery-create-hint">{{ createDisabledReason }}</span>
      <LiveBadge
        :last-updated-at="lastUpdatedAt"
        :interval-ms="3000"
        :paused="refreshPaused"
        :degraded="refreshDegraded"
        :suspended="refreshSuspended"
        @toggle="togglePause"
      />
    </div>

    <el-alert v-if="error" type="error" show-icon :closable="false" :title="error" data-test="recovery-error" />

    <section class="block">
      <h3 class="block-title">可恢复的作业<span class="count">{{ candidates.length }}</span></h3>
      <el-table
        :data="candidates"
        size="small"
        data-test="recovery-candidates"
        empty-text="没有作业被判定为「在 Flink 中已不存在」——无需恢复"
      >
        <el-table-column label="任务" min-width="180">
          <template #default="{ row }">
            <span class="strong">{{ row.taskName }}</span>
            <span class="muted"> · {{ row.taskId }}</span>
          </template>
        </el-table-column>
        <el-table-column label="丢失时间" width="160">
          <template #default="{ row }"><span class="da-num">{{ formatTime(row.lostAt) }}</span></template>
        </el-table-column>
        <el-table-column label="版本" width="120">
          <template #default="{ row }">
            <span v-if="row.versionChanged" class="warn-text">
              v{{ row.lostTaskVersion }} → v{{ row.currentVersion }}
            </span>
            <span v-else class="da-num">v{{ row.currentVersion }}</span>
          </template>
        </el-table-column>
        <el-table-column label="恢复源" width="130">
          <template #default="{ row }">
            <el-tag :type="RECOVERY_SOURCE_TAG[row.source as keyof typeof RECOVERY_SOURCE_TAG]" size="small" effect="plain">
              {{ RECOVERY_SOURCE_LABEL[row.source as keyof typeof RECOVERY_SOURCE_LABEL] }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="说明" min-width="220">
          <template #default="{ row }">
            <span v-if="row.notes?.length" class="muted">{{ row.notes.join('；') }}</span>
            <span v-else class="muted">可从状态接上</span>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <section v-if="jobs.length" class="block">
      <div class="block-head">
        <h3 class="block-title">恢复会话</h3>
        <el-select
          :model-value="currentJobId ?? ''"
          size="small"
          class="job-select"
          data-test="recovery-job-select"
          @update:model-value="(value: string) => selectJob(value)"
        >
          <el-option
            v-for="job in jobs"
            :key="job.id"
            :value="job.id"
            :label="`${RECOVERY_JOB_STATUS_LABEL[job.status]} · ${formatTime(job.createdAt)} · ${job.total} 个任务`"
          />
        </el-select>
      </div>

      <template v-if="currentJob">
        <el-alert
          :type="currentJob.status === 'COMPLETED' ? 'success' : currentJob.status === 'INTERRUPTED' ? 'warning' : 'info'"
          :closable="false"
          show-icon
          :title="`${RECOVERY_JOB_STATUS_LABEL[currentJob.status as keyof typeof RECOVERY_JOB_STATUS_LABEL]}`
            + `：提交 ${currentJob.succeeded} / 失败 ${currentJob.failed} / 跳过或待定 ${currentJob.skipped}`"
          :description="currentJob.message ?? ''"
          data-test="recovery-job-summary"
        />

        <div class="toolbar">
          <el-button
            type="primary"
            size="small"
            :disabled="!canStart"
            :loading="busy"
            data-test="recovery-start"
            @click="onStart"
          >
            {{ currentJob.status === 'INTERRUPTED' ? '继续恢复' : '启动恢复' }}
          </el-button>
          <el-button
            size="small"
            :disabled="!canCancel"
            :loading="busy"
            data-test="recovery-cancel"
            @click="onCancel"
          >
            取消会话
          </el-button>
          <el-tag :type="RECOVERY_JOB_STATUS_TAG[currentJob.status as keyof typeof RECOVERY_JOB_STATUS_TAG]" size="small">
            {{ RECOVERY_JOB_STATUS_LABEL[currentJob.status as keyof typeof RECOVERY_JOB_STATUS_LABEL] }}
          </el-tag>
          <span class="hint">创建人：{{ currentJob.actor ?? '—' }}</span>
        </div>

        <el-table :data="currentJob.items" size="small" data-test="recovery-items" empty-text="没有明细">
          <el-table-column label="任务" min-width="180">
            <template #default="{ row }">
              <span class="strong">{{ row.taskName }}</span>
              <span class="muted"> · v{{ row.taskVersion }}</span>
            </template>
          </el-table-column>
          <el-table-column label="恢复源" width="120">
            <template #default="{ row }">
              <el-tag :type="RECOVERY_SOURCE_TAG[row.source as keyof typeof RECOVERY_SOURCE_TAG]" size="small" effect="plain">
                {{ RECOVERY_SOURCE_LABEL[row.source as keyof typeof RECOVERY_SOURCE_LABEL] }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <el-tag :type="RECOVERY_ITEM_STATUS_TAG[row.status as keyof typeof RECOVERY_ITEM_STATUS_TAG]" size="small">
                {{ RECOVERY_ITEM_STATUS_LABEL[row.status as keyof typeof RECOVERY_ITEM_STATUS_LABEL] }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="run / 说明" min-width="260">
            <template #default="{ row }">
              <span v-if="row.runAfter" class="da-num">{{ row.runAfter }}</span>
              <span v-if="row.message" class="muted"> · {{ row.message }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="150" align="right">
            <template #default="{ row }">
              <el-button
                v-if="row.status === 'NEED_DECISION'"
                size="small"
                type="warning"
                plain
                :data-test="`recovery-confirm-${row.id}`"
                @click="openConfirm(row)"
              >
                确认全量重扫
              </el-button>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>

        <el-alert
          v-if="needDecisionItems.length"
          type="warning"
          :closable="false"
          show-icon
          data-test="recovery-need-decision"
          :title="`有 ${needDecisionItems.length} 个任务没有恢复源，尚未提交：全量重扫会重读整张表，期间该表数据滞后`"
        />
      </template>
    </section>

    <RecoveryConfirmDialog
      v-model="confirmVisible"
      :item="confirmItem"
      :busy="busy"
      @confirm="doConfirmFullRestart"
    />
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

.block {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.block-head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.block-title {
  margin: 0;
  font-size: var(--da-font-base);
  color: var(--da-text-strong);
}

.count {
  margin-left: var(--da-space-1);
  padding: 0 6px;
  border-radius: 8px;
  background: var(--el-fill-color-light);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.job-select {
  width: 320px;
}

.hint {
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.muted {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.strong {
  color: var(--da-text-strong);
}

.warn-text {
  color: var(--el-color-warning);
}
</style>
