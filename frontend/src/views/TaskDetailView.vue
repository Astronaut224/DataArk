<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getTask, getTaskCheckpoints, getTaskMetrics, listRuns, listVersions, cancelRun, stopRun, submitTask } from '@/api/task'
import { listBackfills } from '@/api/backfill'
import { listReconciliations } from '@/api/reconcile'
import { confirmDanger, errorMessage, notifyError, notifyInfo, notifySuccess } from '@/utils/feedback'
import { isTimeoutError } from '@/api/errors'
import ThroughputSparkline from '@/components/ThroughputSparkline.vue'
import LiveBadge from '@/components/LiveBadge.vue'
import { useAutoRefresh, type RefreshSource } from '@/composables/useAutoRefresh'
import TaskEditDialog from '@/components/TaskEditDialog.vue'
import TaskRunsDialog from '@/components/TaskRunsDialog.vue'
import BackfillDialog from '@/components/BackfillDialog.vue'
import ReconcileDialog from '@/components/ReconcileDialog.vue'
import TaskVersionsDialog from '@/components/TaskVersionsDialog.vue'
import {
  BACKFILL_STATUS_LABEL,
  BACKFILL_STATUS_TAG,
  RUN_STATUS_LABEL,
  RUN_STATUS_TAG,
  type BackfillJob,
  type CheckpointView,
  type TaskMetricsView,
  type ReconcileJob,
  type RunStatus,
  type RunView,
  type SyncTask,
  type TaskVersion,
  RUN_STATUS_TAG as runTags,
} from '@/types/task'
import { RECONCILE_STATUS_LABEL, RECONCILE_STATUS_TAG } from '@/types/task'

/**
 * 任务详情（V0.3.0）。
 *
 * 列表页曾经把 9 个动作平铺在一行，用户分不清「主要动作」和「任务内部细节」。
 * 这里把它们按关注点收进 5 个标签页：
 *   概览 / 运行记录 / 历史补数 / 数据核对 / 配置版本
 *
 * 动作本身**不重写**：运行、补数、核对、版本仍然打开原来的弹窗组件，
 * 保证权限判断、状态判定、二次确认与审计完全沿用 V0.2.0 的实现。
 */
const route = useRoute()
const router = useRouter()

const taskId = computed(() => String(route.params.id ?? ''))
const task = ref<SyncTask | null>(null)
const runs = ref<RunView[]>([])
const backfills = ref<BackfillJob[]>([])
const reconciles = ref<ReconcileJob[]>([])
const versions = ref<TaskVersion[]>([])
const checkpoints = ref<CheckpointView | null>(null)
const metrics = ref<TaskMetricsView | null>(null)
/** 指标窗口：默认 24h。切换后要重新拉一次，否则用户会以为数字是实时的。 */
const metricsWindow = ref<'1h' | '24h' | '7d'>('24h')

/** 窗口标签（界面必须显示，否则"处理量 0"会被读成"从没同步过"）。 */
const WINDOW_LABEL: Record<string, string> = { '1h': '近 1 小时', '24h': '近 24 小时', '7d': '近 7 天' }

/** CDC 延迟读数是否已经过时（采样停了但延迟数字还挂在页面上最容易误判）。 */
const cdcLagStale = computed(() => {
  const at = metrics.value?.cdcLagAt
  if (!at) return false
  return Date.now() - new Date(at).getTime() > 3 * 60 * 1000
})

/** 延迟的人话展示：<1s 用毫秒，否则用秒。 */
function formatLag(ms?: number | null): string {
  if (ms == null || ms < 0) return '—'
  return ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(1)} s`
}

/** 处理量：直接给数字，别用 1.2k 这种，运维对数很敏感。 */
function formatRows(rows?: number | null): string {
  if (rows == null) return '—'
  return rows.toLocaleString('zh-CN')
}

async function onWindowChange(): Promise<void> {
  if (!taskId.value) return
  try {
    metrics.value = await getTaskMetrics(taskId.value, metricsWindow.value)
  } catch {
    // 切窗口失败保留旧读数：比清空更能说明"上一次的结果是什么"
  }
}

const loading = ref(false)
const error = ref('')
const activeTab = ref('overview')
const submitting = ref(false)

const editVisible = ref(false)
const runsVisible = ref(false)
const backfillVisible = ref(false)
const reconcileVisible = ref(false)
const versionsVisible = ref(false)

const activeRun = computed(() => runs.value.find((run) => ['QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING'].includes(run.status)) ?? null)
const latestRun = computed(() => runs.value[0] ?? null)

/**
 * 有活跃运行时 5 秒一轮（用户正盯着"到底跑没跑起来"，这是全平台最需要跟手的地方）；
 * 空闲 30 秒（与后端巡检周期一致，再快没有新信息）。
 */
const refreshIntervalMs = computed(() => (activeRun.value ? 5_000 : 30_000))

/**
 * 任一弹窗打开时暂停父页轮询。
 *
 * <p>不只是省一次请求：运行记录/补数/核对弹窗自己会轮询（3 秒），父页再同时刷一遍
 * 就是两倍请求，而且父页表格在弹窗背后跳动，关闭弹窗时会看到"数据闪了一下"。
 */
const refreshEnabled = computed(
  () => !editVisible.value
    && !runsVisible.value
    && !backfillVisible.value
    && !reconcileVisible.value
    && !versionsVisible.value,
)

const {
  lastRunAt: lastUpdatedAt,
  manualRefreshing,
  degraded: refreshDegraded,
  paused: refreshPaused,
  suspended: refreshSuspended,
  refreshNow,
  togglePause,
} = useAutoRefresh({
  intervalMs: refreshIntervalMs,
  enabled: refreshEnabled,
  run: (source) => load(source),
  storageKey: 'dataark.auto.task-detail',
})

/**
 * checkpoint 展示口径（V0.3.1）。
 *
 * 三种状态要分清，否则容易误导：
 *   NONE    作业还没跑满一个 checkpoint 周期 —— 正常，不是故障；
 *   HEALTHY 有成功过且失败没超过成功数；
 *   FAILING 只失败没成功，或失败比成功多 —— 需要人看。
 */
const checkpointTag = computed<{ type: 'success' | 'warning' | 'danger' | 'info'; text: string }>(() => {
  const ck = checkpoints.value
  if (!ck || !ck.available) return { type: 'info', text: '未采集' }
  if (ck.status === 'FAILING') return { type: 'danger', text: '异常' }
  if (ck.status === 'HEALTHY') return { type: 'success', text: '正常' }
  return { type: 'warning', text: '等待首次 checkpoint' }
})

/**
 * 刷新（V0.4）。
 *
 * <p>拆成两组，是为了让"自动刷新"真的便宜：
 * - **易变组**（每轮都拉）：运行记录、补数、核对、checkpoint、指标 —— 这些是会自己变的东西；
 * - **配置组**（只在手动刷新时拉）：任务本体、版本列表 —— 它们只在有人改配置时变，
 *   每 5 秒重拉既浪费又会在用户正看版本时替换数据。
 *
 * <p>`auto` 路径绝不把已有数据清空：网络抖一下就让整页变空，比慢 5 秒糟得多。
 */
async function load(mode: RefreshSource = 'manual'): Promise<void> {
  if (!taskId.value) return
  if (mode === 'manual') {
    loading.value = true
    error.value = ''
    // 配置组：失败才算整页失败（拿不到任务本体，页面没有可显示的主体）
    const [detail, versionList] = await Promise.allSettled([
      getTask(taskId.value),
      listVersions(taskId.value),
    ])
    if (detail.status === 'fulfilled') {
      task.value = detail.value
    } else {
      task.value = null
      error.value = errorMessage(detail.reason, '任务加载失败')
    }
    if (versionList.status === 'fulfilled') {
      versions.value = versionList.value
    }
  }

  try {
    // 易变组并行拉取；任一失败不影响其它区块（沿用原实现的降级语义）
    const [r, b, c, ck, mt] = await Promise.allSettled([
      listRuns(taskId.value),
      listBackfills(taskId.value),
      listReconciliations(taskId.value),
      getTaskCheckpoints(taskId.value),
      getTaskMetrics(taskId.value, metricsWindow.value),
    ])
    if (r.status === 'fulfilled') runs.value = r.value
    if (b.status === 'fulfilled') backfills.value = b.value
    if (c.status === 'fulfilled') reconciles.value = c.value
    // checkpoint 采集失败不该让整页报错：保留上一次的读数（可能是 undefined，界面显示"未采集"）
    if (ck.status === 'fulfilled') checkpoints.value = ck.value
    if (mt.status === 'fulfilled') metrics.value = mt.value

    // 五个全失败 = 后端整体不可达：交给轮询器退避，别继续每 5 秒硬打
    const allFailed = [r, b, c, ck, mt].every((item) => item.status === 'rejected')
    if (mode === 'auto' && allFailed) {
      throw (r as PromiseRejectedResult).reason
    }
  } finally {
    if (mode === 'manual') loading.value = false
  }
}

async function onStart(): Promise<void> {
  if (!task.value) return
  submitting.value = true
  try {
    await submitTask(task.value.id)
    notifySuccess('已提交，运行状态见「运行记录」')
    await load()
  } catch (cause) {
    if (isTimeoutError(cause)) {
      // 超时 ≠ 失败：后端可能已提交成功，只是没在超时时间内返回（现场 2026-12-04）
      notifyInfo('启动请求超时：后端可能仍在提交，请稍后刷新查看运行记录（通常 1 分钟内会出现）')
      await load()
    } else {
      notifyError(errorMessage(cause, '提交失败'))
    }
  } finally {
    submitting.value = false
  }
}

async function onStop(): Promise<void> {
  const run = activeRun.value
  if (!run) return
  const ok = await confirmDanger('停止这次运行？', `任务 ${task.value?.name ?? ''} 的运行将被停止，已写入的数据不会回滚。`)
  if (!ok) return
  try {
    await stopRun(run.id)
    notifySuccess('已发出停止请求')
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '停止失败'))
  }
}

/**
 * 强制取消：STOPPING 卡住时的唯一出口（不生成保存点）。
 * 保存点拿不到/作业在崩溃重启时，取消能立刻停掉 Flink 作业，不用去服务器 curl。
 */
async function onForceCancel(): Promise<void> {
  const run = activeRun.value
  if (!run) return
  const ok = await confirmDanger(
    '强制取消这次运行？',
    `任务 ${task.value?.name ?? ''} 的 Flink 作业会立即被取消（不生成保存点），已写入的数据不会回滚；下次启动会重新做全量快照。`,
  )
  if (!ok) return
  try {
    await cancelRun(run.id)
    notifySuccess('已请求强制取消（不生成保存点）')
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '强制取消失败'))
  }
}

function formatTime(value?: string | null): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

function tableSummary(t: SyncTask): string {
  const tables = t.tables?.length ?? 0
  const columns = (t.tables ?? []).reduce((sum, item) => sum + (item.columns?.length ?? 0), 0)
  return `${tables} 表 / ${columns} 字段`
}

// 注意不能直接写 `watch(taskId, load)`：watch 会把新值当第一个参数传进去，
// 于是 `mode` 变成任务 id 字符串，`mode === 'manual'` 不成立 → loading 与错误处理全失效。
//
// 只保留 immediate watch：它在 setup 阶段就加载，同时覆盖「同一路由内切换任务 id」。
// 原来还额外挂了一个 onMounted(load)，等于进页面就打两遍全部接口（V0.4 修掉）。
watch(taskId, () => { void load('manual') }, { immediate: true })
</script>

<template>
  <section class="detail">
    <header class="da-page-head detail-head">
      <div class="head-main">
        <div class="crumb-row">
          <el-button link type="primary" class="back-link" data-test="detail-back" @click="router.push({ name: 'tasks' })">← 返回任务列表</el-button>
        </div>
        <p class="da-eyebrow">任务详情 · Task Detail</p>
        <div class="title-row">
          <h2>{{ task?.name ?? '任务详情' }}</h2>
          <el-tag v-if="activeRun" :type="runTags[activeRun.status as RunStatus]" size="small">
            {{ RUN_STATUS_LABEL[activeRun.status as RunStatus] }}
          </el-tag>
          <el-tag v-else-if="latestRun" :type="RUN_STATUS_TAG[latestRun.status as RunStatus]" size="small" effect="plain">
            最近：{{ RUN_STATUS_LABEL[latestRun.status as RunStatus] }}
          </el-tag>
        </div>
        <p v-if="task" class="chain">
          {{ task.source?.name }} ({{ task.source?.type }}.{{ task.source?.database }})
          <span class="arrow">→</span>
          {{ task.sink?.name }} ({{ task.sink?.type }}.{{ task.sink?.database }})
        </p>
      </div>
      <div class="da-page-actions head-actions">
        <LiveBadge
          :last-updated-at="lastUpdatedAt"
          :interval-ms="refreshIntervalMs"
          :paused="refreshPaused"
          :degraded="refreshDegraded"
          :suspended="refreshSuspended"
          @toggle="togglePause"
        />
        <el-button :loading="manualRefreshing" data-test="detail-refresh" @click="refreshNow">刷新</el-button>
        <el-button
          v-if="!activeRun"
          type="primary"
          :loading="submitting"
          data-test="detail-start"
          @click="onStart"
        >启动</el-button>
        <el-button
          v-else-if="activeRun?.status === 'STOPPING' || activeRun?.flinkState === 'RESTARTING'"
          type="danger"
          data-test="detail-force-cancel"
          @click="onForceCancel"
        >强制取消</el-button>
        <el-button v-else type="danger" plain data-test="detail-stop" @click="onStop">停止</el-button>
        <el-button data-test="detail-edit" @click="editVisible = true">编辑配置</el-button>
      </div>
    </header>

    <el-alert v-if="error" type="error" show-icon :closable="false" :title="error" data-test="detail-error" />
    <el-alert
      v-if="latestRun && latestRun.status === 'FAILED'"
      type="error"
      show-icon
      :closable="false"
      :title="`最近一次运行失败：${latestRun.message || '无错误信息'}`"
      data-test="detail-latest-failure"
    />

    <el-tabs v-model="activeTab" class="detail-tabs" data-test="detail-tabs">
      <el-tab-pane name="overview" label="任务概览">
        <div v-if="task" class="da-panel section-panel">
          <div class="da-panel__head">
            <span class="da-panel__title">任务配置</span>
            <span class="da-panel__hint">当前版本 v{{ task.currentVersion }} 的只读快照</span>
          </div>
          <div class="overview-grid da-panel__body">
          <div class="fact"><span class="fact-label">源数据源</span><span>{{ task.source?.name }} · {{ task.source?.database }}</span></div>
          <div class="fact"><span class="fact-label">目标数据源</span><span>{{ task.sink?.name }} · {{ task.sink?.database }}</span></div>
          <div class="fact"><span class="fact-label">表 / 字段</span><span>{{ tableSummary(task) }}</span></div>
          <div class="fact"><span class="fact-label">当前版本</span><span>v{{ task.currentVersion }}</span></div>
          <div class="fact"><span class="fact-label">并行度</span><span>{{ task.parallelism }}</span></div>
          <div class="fact"><span class="fact-label">建表策略</span><span>{{ task.schemaChangeBehavior }}</span></div>
          <div class="fact"><span class="fact-label">server-id</span><span>{{ task.serverId || '自动分配' }}</span></div>
          <div class="fact"><span class="fact-label">sequence 列</span><span>{{ task.sequenceColumn || '未配置' }}</span></div>
          </div>
        </div>
        <div class="ck-card da-panel" data-test="detail-checkpoints">
          <div class="ck-head da-panel__head">
            <h4>Checkpoint 状态</h4>
            <el-tag :type="checkpointTag.type" size="small" data-test="detail-ck-status">
              {{ checkpointTag.text }}
            </el-tag>
            <span v-if="checkpoints?.collectedAt" class="ck-at">
              采集于 {{ formatTime(checkpoints.collectedAt) }}（每 30 秒一轮）
            </span>
          </div>
          <div v-if="checkpoints?.available" class="ck-grid da-panel__body">
            <div class="fact">
              <span class="fact-label">成功 / 失败</span>
              <span data-test="detail-ck-counts">
                {{ checkpoints.completed ?? '—' }} / {{ checkpoints.failed ?? '—' }}
              </span>
            </div>
            <div class="fact">
              <span class="fact-label">最近一次大小</span>
              <span>{{ checkpoints.lastSizeText || '—' }}</span>
            </div>
            <div class="fact">
              <span class="fact-label">最近一次耗时</span>
              <span>{{ checkpoints.lastDurationText || '—' }}</span>
            </div>
            <div class="fact">
              <span class="fact-label">最近成功时间</span>
              <span>{{ formatTime(checkpoints.lastCompletedAt) }}</span>
            </div>
            <div class="fact">
              <span class="fact-label">从检查点恢复</span>
              <span>
                {{ checkpoints.restored ? `${checkpoints.restored} 次` : '否' }}
              </span>
            </div>
            <div class="fact">
              <span class="fact-label">checkpoint 编号</span>
              <span>{{ checkpoints.lastId ?? '—' }}</span>
            </div>
          </div>
          <p v-else class="hint">
            还没采集到 checkpoint 数据。可能是引擎未配置、作业刚启动（首轮约 30 秒），或作业已结束。
          </p>
          <p v-if="checkpoints?.externalPath" class="ck-path">
            落盘路径：<code>{{ checkpoints.externalPath }}</code>
          </p>
        </div>
        <div class="ck-card da-panel" data-test="detail-metrics">
          <div class="ck-head da-panel__head">
            <h4>实时指标</h4>
            <el-radio-group v-model="metricsWindow" size="small" data-test="detail-metrics-window" @change="onWindowChange">
              <el-radio-button value="1h">1 小时</el-radio-button>
              <el-radio-button value="24h">24 小时</el-radio-button>
              <el-radio-button value="7d">7 天</el-radio-button>
            </el-radio-group>
            <span v-if="!metrics?.available" class="ck-at">窗口内没有采样，说明这段时间任务没在跑</span>
          </div>
          <div v-if="metrics?.available" class="ck-grid da-panel__body">
            <div class="fact">
              <span class="fact-label">处理量（{{ WINDOW_LABEL[metrics.window] ?? metrics.window }}）</span>
              <span data-test="detail-metrics-rows">{{ formatRows(metrics.processedRows) }} 行</span>
            </div>
            <div class="fact">
              <span class="fact-label">CDC 延迟</span>
              <span data-test="detail-metrics-lag">
                {{ formatLag(metrics.cdcLagMs) }}
                <span v-if="cdcLagStale" class="stale">（读数已过时）</span>
              </span>
            </div>
            <div class="fact">
              <span class="fact-label">checkpoint 耗时</span>
              <span>{{ metrics.checkpointMs != null ? formatLag(metrics.checkpointMs) : '—' }}</span>
            </div>
            <div class="fact">
              <span class="fact-label">延迟采样时间</span>
              <span>{{ formatTime(metrics.cdcLagAt) }}</span>
            </div>
          </div>
          <p v-else class="hint">
            还没有采集到指标。跑起来之后约 30 秒会有第一批读数。
          </p>
          <ThroughputSparkline
            v-if="metrics?.available"
            :points="metrics.throughput"
            :height="110"
          />
          <p class="ck-path">
            口径：处理量 = 窗口内源端读取行数增量（不是新增目标行数，也不是 Doris 落库成功数）；
            延迟 = Flink CDC 源算子 currentFetchEventTimeLag，取各 subtask 最大值。
          </p>
        </div>
        <p class="hint">
          Checkpoint 与上面的实时指标都来自平台巡检（每 30 秒一轮）；明细见下方「Checkpoint 状态」。
        </p>
      </el-tab-pane>

      <el-tab-pane name="runs" :label="`运行记录（${runs.length}）`">
        <div class="tab-toolbar">
          <el-button size="small" data-test="detail-open-runs" @click="runsVisible = true">打开运行面板（停止/恢复/保存点）</el-button>
        </div>
        <el-table :data="runs" size="small" data-test="detail-runs" empty-text="还没有运行记录">
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <el-tag size="small" :type="RUN_STATUS_TAG[row.status as RunStatus]">
                {{ RUN_STATUS_LABEL[row.status as RunStatus] }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="版本" width="70">
            <template #default="{ row }">v{{ row.taskVersion }}</template>
          </el-table-column>
          <el-table-column label="触发" width="80">
            <template #default="{ row }">{{ row.trigger === 'RESUME' ? '恢复' : '提交' }}</template>
          </el-table-column>
          <el-table-column label="创建时间" width="160">
            <template #default="{ row }"><span class="da-num">{{ formatTime(row.createdAt) }}</span></template>
          </el-table-column>
          <el-table-column label="摘要" min-width="280">
            <template #default="{ row }"><span class="reason">{{ row.message || '—' }}</span></template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane name="backfills" :label="`历史补数（${backfills.length}）`">
        <div class="tab-toolbar">
          <el-button size="small" data-test="detail-open-backfill" @click="backfillVisible = true">打开补数面板（新建/重试/取消）</el-button>
        </div>
        <el-table :data="backfills" size="small" empty-text="还没有补数作业">
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <el-tag size="small" :type="BACKFILL_STATUS_TAG[row.status as keyof typeof BACKFILL_STATUS_TAG]">
                {{ BACKFILL_STATUS_LABEL[row.status as keyof typeof BACKFILL_STATUS_LABEL] }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="表" min-width="140">
            <template #default="{ row }">{{ row.tableName }} → {{ row.sinkTable }}</template>
          </el-table-column>
          <el-table-column label="分片" width="120">
            <template #default="{ row }">{{ row.succeededShards }} / {{ row.totalShards }} 成功</template>
          </el-table-column>
          <el-table-column label="失败分片" width="96">
            <template #default="{ row }"><span class="da-num">{{ row.failedShards }}</span></template>
          </el-table-column>
          <el-table-column label="更新时间" width="160">
            <template #default="{ row }"><span class="da-num">{{ formatTime(row.updatedAt) }}</span></template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane name="reconcile" :label="`数据核对（${reconciles.length}）`">
        <div class="tab-toolbar">
          <el-button size="small" data-test="detail-open-reconcile" @click="reconcileVisible = true">打开核对面板（新建/续跑/差异）</el-button>
        </div>
        <el-table :data="reconciles" size="small" empty-text="还没有核对记录">
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <el-tag size="small" :type="RECONCILE_STATUS_TAG[row.status as keyof typeof RECONCILE_STATUS_TAG]">
                {{ RECONCILE_STATUS_LABEL[row.status as keyof typeof RECONCILE_STATUS_LABEL] }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="表" min-width="140">
            <template #default="{ row }">{{ row.tableName }}</template>
          </el-table-column>
          <el-table-column label="缺失/多余/字段差异" width="180">
            <template #default="{ row }">
              <span class="da-num">{{ row.missingKeys }} / {{ row.extraKeys }} / {{ row.fieldDiffs }}</span>
            </template>
          </el-table-column>
          <el-table-column label="完成时间" width="160">
            <template #default="{ row }"><span class="da-num">{{ formatTime(row.endedAt) }}</span></template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane name="versions" :label="`配置版本（${versions.length}）`">
        <div class="tab-toolbar">
          <el-button size="small" data-test="detail-open-versions" @click="versionsVisible = true">打开版本面板（历史只读）</el-button>
        </div>
        <el-table :data="versions" size="small" empty-text="还没有版本记录">
          <el-table-column label="版本" width="90">
            <template #default="{ row }">v{{ row.version }}</template>
          </el-table-column>
          <el-table-column label="创建时间" width="170">
            <template #default="{ row }"><span class="da-num">{{ formatTime(row.createdAt) }}</span></template>
          </el-table-column>
          <el-table-column label="创建人" width="120">
            <template #default="{ row }">{{ row.createdBy || '—' }}</template>
          </el-table-column>
          <el-table-column label="校验和" min-width="200">
            <template #default="{ row }"><span class="da-mono">{{ row.checksum?.slice(0, 16) || '—' }}</span></template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <TaskEditDialog v-model="editVisible" :task="task" :datasources="[]" @saved="load" />
    <TaskRunsDialog v-model="runsVisible" :task="task" @changed="load" />
    <BackfillDialog v-model="backfillVisible" :task="task" @changed="load" />
    <ReconcileDialog v-model="reconcileVisible" :task="task" @changed="load" />
    <TaskVersionsDialog v-model="versionsVisible" :task="task" />
  </section>
</template>

<style scoped>
/*
 * 详情页 = 页头 + 五个页签。视觉上只做两件事：
 * 1. 把「任务配置 / Checkpoint / 实时指标」统一成同一种面板骨架（标题条 + 发丝线 + body），
 *    原来前两者是裸网格、后者是自绘卡片，读起来像三个不同版本的页面拼在一起；
 * 2. 页签内的表格套上面板外框，避免白表格直接铺在暖白底上。
 */
.detail {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
}

.detail-head {
  align-items: flex-start;
}

.head-main {
  min-width: 0;
}

.crumb-row {
  display: flex;
  align-items: center;
  margin-bottom: 2px;
}

/* 返回链接：高度交给内容，避免把面包屑行撑成一行按钮 */
.back-link {
  height: auto;
  padding: 0;
  font-size: var(--da-font-sm);
}

.title-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.title-row h2 {
  margin: 0;
  font-size: var(--da-font-xl);
  font-weight: var(--da-weight-semibold);
  line-height: var(--da-line-tight);
  letter-spacing: var(--da-tracking-tight);
  color: var(--da-text-strong);
}

/* 链路用等宽字体：库名与数据源名是标识符，等宽下更易比对 */
.chain {
  margin: 5px 0 0;
  color: var(--da-text-muted);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.arrow {
  margin: 0 6px;
  color: var(--da-text-faint);
}

.head-actions {
  flex-wrap: wrap;
  justify-content: flex-end;
}

/* ── 面板 ─────────────────────────────────────────────────────── */
.section-panel {
  margin-bottom: var(--da-space-3);
}

/* 事实网格：两列到四列自适应；每格自带标签与值，靠间距分组 */
.overview-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: var(--da-space-3) var(--da-space-4);
}

.fact {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
  font-size: var(--da-font-base);
  color: var(--da-text-strong);
}

.fact > span:last-child {
  overflow-wrap: anywhere;
}

.fact-label {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.hint {
  margin: var(--da-space-3) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

/*
 * Checkpoint / 指标面板：与「任务配置」同一骨架。
 * 历史教训（V0.3.1）：这里曾引用过不存在的 CSS 变量（--da-surface-2 / --da-radius-md），
 * 变量不存在是**静默失效**——卡片变透明、圆角变 0，只能靠计算样式才看得出来。
 * 所以本文件只用 base.css 里确实定义过的 token。
 */
.ck-card {
  margin-top: var(--da-space-3);
  padding: 0;
  overflow: hidden;
}

.ck-head {
  gap: var(--da-space-2);
}

.ck-head h4 {
  margin: 0;
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.ck-at {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

/* 头部最后一个元信息推到右端（采集时间/口径说明天然属于右对齐） */
.ck-head .ck-at:last-child {
  margin-left: auto;
}

.ck-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(190px, 1fr));
  gap: var(--da-space-3) var(--da-space-4);
  margin-top: 0;
}

.ck-path {
  margin: 0;
  padding: 0 var(--da-space-4) var(--da-space-4);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  color: var(--da-text-muted);
  word-break: break-all;
}

/* 过时读数：灰色小字，不标红（读数过时不等于故障，避免和真正的 FAILING 混淆） */
.stale {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.ck-path code {
  padding: 1px 4px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-xs);
  background: var(--da-surface-2);
  font-family: var(--da-font-mono, monospace);
  font-size: var(--da-font-2xs);
}

/* 卡片里那段「还没采集到…」的空态也要有内边距，否则贴着边框 */
.ck-card > .hint {
  margin: 0;
  padding: var(--da-space-4);
}

/* ── 页签 ─────────────────────────────────────────────────────── */
.detail-tabs {
  min-width: 0;
}

.tab-toolbar {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
  flex-wrap: wrap;
}

/* 页签里的表格统一套外框：白表格直接落在暖白底上看不出边界 */
.detail-tabs :deep(.el-table) {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-lg);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-xs);
  overflow: hidden;
}

.reason {
  display: block;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
</style>
