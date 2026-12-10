<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useAutoRefresh } from '@/composables/useAutoRefresh'
import {
  cancelOrchestration,
  cancelRun,
  confirmOrchestration,
  createOrchestration,
  deleteSavepoint,
  getCapacity,
  listOrchestrations,
  listRuns,
  listSavepoints,
  refreshRun,
  resumeTask,
  retryOrchestrationResume,
  retryQueuedRun,
  stopRun,
} from '@/api/task'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import SwitchoverPanel from './SwitchoverPanel.vue'
import {
  ORCHESTRATION_STATUS_LABEL,
  ORCHESTRATION_STATUS_TAG,
  RUN_STATUS_LABEL,
  RUN_STATUS_TAG,
  type CapacityView,
  type OrchestrationPayload,
  type OrchestrationStatus,
  type OrchestrationView,
  type RunView,
  type SavepointView,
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

const runs = ref<RunView[]>([])
const loading = ref(false)
const busyRunId = ref<string | null>(null)
const savepointPath = ref('')
const resuming = ref(false)
const capacity = ref<CapacityView | null>(null)

/**
 * 三个区块改页签展示（运行记录 / 补数编排 / 保存点）。
 *
 * 为什么重置成 runs：弹窗是「看这次任务现在怎么样」用的，每次打开都应先落在运行记录；
 * 若保留上次的页签，用户会以为「运行记录空了」——比多一次点击更糟。
 */
const activeTab = ref<'runs' | 'orchestration' | 'savepoints'>('runs')

const activeRun = computed(() => runs.value.find((run) => ['QUEUED', 'RUNNING', 'SUBMITTING', 'STOPPING'].includes(run.status)) ?? null)

watch(visible, async (open) => {
  if (open) {
    savepointPath.value = ''
    // 每次打开都回到「运行记录」页签
    activeTab.value = 'runs'
    await load()
  }
  // 关闭时不需要手动停轮询：useAutoRefresh 的 enabled 依赖 visible，会自动停表
})

/** B18：编排（暂停实时 → 补数 → 恢复）。同一任务最多一条进行中。 */
const orchestrations = ref<OrchestrationView[]>([])
const orcBusy = ref(false)
const showOrcForm = ref(false)
const orcForm = ref<OrchestrationPayload>({
  tableName: '',
  mode: 'KEY',
  rangeColumn: 'id',
  rangeStart: '1',
  rangeEnd: '',
  shardCount: 4,
  batchSize: 1000,
})

/** 进行中的编排（PENDING 也算：它还没执行，但已经占位）。 */
const activeOrchestration = computed(
  () => orchestrations.value.find((item) => item.active) ?? orchestrations.value[0] ?? null,
)

/** PENDING 只能确认/取消；进行中只能取消；FAILED_RESUME 才能重试恢复。 */
function canConfirm(orc: OrchestrationView | null): boolean {
  return orc?.status === 'PENDING'
}

function canCancel(orc: OrchestrationView | null): boolean {
  return orc != null && orc.active && orc.status !== 'RESUMING'
}

function canRetryResume(orc: OrchestrationView | null): boolean {
  return orc?.status === 'FAILED_RESUME'
}

/** 所有失败态都要在界面上显眼地说明"现在同步是什么状态"。 */
function isFailed(orc: OrchestrationView | null): boolean {
  return orc?.status === 'FAILED_BACKFILL' || orc?.status === 'FAILED_RESUME'
}

async function loadOrchestrations() {
  if (!props.task) {
    return
  }
  try {
    const list = await listOrchestrations(props.task.id)
    // 守卫：接口异常返回/旧后端没有该端点时，不能让 computed 崩在这里
    orchestrations.value = Array.isArray(list) ? list : []
  } catch {
    // 编排区块是次要信息，取不到不该影响运行列表
    orchestrations.value = []
  }
}

function openOrcForm() {
  showOrcForm.value = true
  orcForm.value = {
    tableName: orcForm.value.tableName || '',
    mode: 'KEY',
    rangeColumn: 'id',
    rangeStart: '1',
    rangeEnd: '',
    shardCount: 4,
    batchSize: 1000,
  }
}

async function onCreateOrchestration() {
  if (!props.task) {
    return
  }
  const payload = orcForm.value
  if (!payload.tableName.trim() || !payload.rangeColumn.trim()
    || !payload.rangeStart.trim() || !payload.rangeEnd.trim()) {
    notifyError('请填写表名、分片列与起止范围')
    return
  }
  orcBusy.value = true
  try {
    await createOrchestration(props.task.id, { ...payload, tableName: payload.tableName.trim() })
    notifySuccess('编排已创建（待确认）：确认后才会停止实时同步')
    showOrcForm.value = false
    await loadOrchestrations()
  } catch (error) {
    notifyError(errorMessage(error, '创建编排失败'))
  } finally {
    orcBusy.value = false
  }
}

async function onConfirmOrchestration() {
  const orc = activeOrchestration.value
  if (!orc) {
    return
  }
  orcBusy.value = true
  try {
    await confirmOrchestration(orc.id)
    notifySuccess('已开始：正在停止实时同步')
    await loadOrchestrations()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '开始编排失败'))
  } finally {
    orcBusy.value = false
  }
}

async function onCancelOrchestration() {
  const orc = activeOrchestration.value
  if (!orc) {
    return
  }
  orcBusy.value = true
  try {
    await cancelOrchestration(orc.id)
    notifySuccess('编排已取消（会尽力恢复实时同步）')
    await loadOrchestrations()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '取消失败'))
  } finally {
    orcBusy.value = false
  }
}

async function onRetryResume() {
  const orc = activeOrchestration.value
  if (!orc) {
    return
  }
  orcBusy.value = true
  try {
    await retryOrchestrationResume(orc.id)
    notifySuccess('正在重试恢复实时同步')
    await loadOrchestrations()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '重试恢复失败'))
  } finally {
    orcBusy.value = false
  }
}

/** B03：已登记的保存点（独立于 run 列表：run 字段会被下一次运行覆盖） */
const savepoints = ref<SavepointView[]>([])
const deletingId = ref<number | null>(null)

/** 页签标签带计数：不点进去也能知道保存点有没有、运行记录积了多少条 */
const runsTabLabel = computed(() => `运行记录（${runs.value.length}）`)
const savepointsTabLabel = computed(() => `保存点（${savepoints.value.length}）`)

async function load(silent = false) {
  if (!props.task) {
    return
  }
  // 轮询刷新不打 loading：每几秒闪一次加载态会让状态列看起来在跳
  if (!silent) {
    loading.value = true
  }
  try {
    const [list, cap] = await Promise.all([
      listRuns(props.task.id),
      getCapacity().catch(() => null),
    ])
    runs.value = Array.isArray(list) ? list : []
    capacity.value = cap
    // 编排与保存点都是次要信息：取不到不该把运行列表一起清空
    await loadOrchestrations()
    try {
      const sps = await listSavepoints(props.task.id)
      savepoints.value = Array.isArray(sps) ? sps : []
    } catch {
      savepoints.value = []
    }
  } catch (error) {
    if (silent) {
      // 静默轮询失败：保留上一次的运行列表，把错误交给 useAutoRefresh 记退避与降级。
      // 原实现这里会 `runs.value = []`——每 3 秒网络抖一下就把用户正在看的列表清空。
      throw error
    }
    runs.value = []
    notifyError(errorMessage(error))
  } finally {
    if (!silent) {
      loading.value = false
    }
  }
}

/**
 * 活跃运行存在时轮询刷新（B09 用真实浏览器发现的缺陷）。
 *
 * <p>问题现场：点「停止」后前端只 `load()` 一次，那一刻状态是 STOPPING；
 * 之后平台巡检把 run 收敛成 STOPPED，但弹窗**再也不刷新**，用户看到的是永远"停止中"，
 * 必须手动点「刷新列表」才正确。jsdom 组件测试发现不了——它们只断言"调过一次接口"。
 *
 * <p>V0.4：轮询本体改由 {@link useAutoRefresh} 统一实现（可见性暂停 / 单飞 / 失败退避），
 * 这里只声明"什么时候该刷"。边界不变：弹窗关闭、无活跃 run、组件卸载都会停。
 */
const ACTIVE_STATUSES = ['QUEUED', 'RUNNING', 'SUBMITTING', 'STOPPING']

const hasActiveRun = computed(
  () =>
    visible.value
    && runs.value.some(
      (run) => ACTIVE_STATUSES.includes(run.status) || run.flinkState === 'RESTARTING',
    ),
)

const { lastRunAt: polledAt } = useAutoRefresh({
  intervalMs: 3000,
  enabled: hasActiveRun,
  run: () => load(true),
  storageKey: 'dataark.auto.run-list',
})

/**
 * 删除保存点（B03）：真实删除由 Flink 执行，失败会带原因返回。
 *
 * 不做"本地先标记已删"——那会让人以为磁盘释放了，实际还在。
 */
async function onDeleteSavepoint(savepoint: SavepointView) {
  deletingId.value = savepoint.id
  try {
    await deleteSavepoint(savepoint.id)
    notifySuccess('保存点已删除')
    await load()
  } catch (error) {
    notifyError(errorMessage(error, '删除保存点失败'))
    // 失败也要刷新：状态可能已变成 DELETING/FAILED，让用户看到真实情况
    await load()
  } finally {
    deletingId.value = null
  }
}

async function onRefresh(run: RunView) {
  busyRunId.value = run.id
  try {
    const updated = await refreshRun(run.id)
    notifySuccess(`状态已更新：${RUN_STATUS_LABEL[updated.status]}`)
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busyRunId.value = null
  }
}

async function onStop(run: RunView) {
  busyRunId.value = run.id
  try {
    await stopRun(run.id)
    notifySuccess('已请求优雅停止（Flink 将尝试触发保存点）')
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busyRunId.value = null
  }
}

async function onCancel(run: RunView) {
  busyRunId.value = run.id
  try {
    const forced = run.status === 'STOPPING'
    if (forced) {
      const ok = await confirmDanger(
        '强制取消这次运行？',
        '立即取消 Flink 作业（不生成保存点），已写入的数据不会回滚；下次启动会重新做全量快照。',
      )
      if (!ok) return
    }
    await cancelRun(run.id)
    notifySuccess(forced ? '已请求强制取消（不生成保存点）' : '已请求取消')
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busyRunId.value = null
  }
}

async function onRetryQueued(run: RunView) {
  busyRunId.value = run.id
  try {
    const updated = await retryQueuedRun(run.id)
    if (updated.status === 'QUEUED') {
      notifyError(updated.message ?? '仍在排队：集群 slot 不足')
    } else {
      notifySuccess(`已提交，job ${updated.jobId?.slice(0, 12) ?? ''}`)
    }
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busyRunId.value = null
  }
}

/** B14：把某次运行记录下来的保存点路径填进恢复框（HDFS/S3 路径很长，手抄必错）。 */
function useSavepoint(path: string) {
  savepointPath.value = path
}

async function onResume() {
  if (!props.task) {
    return
  }
  if (!savepointPath.value.trim()) {
    notifyError('请填写保存点路径')
    return
  }
  resuming.value = true
  try {
    await resumeTask(props.task.id, savepointPath.value.trim())
    notifySuccess('已从保存点发起恢复')
    savepointPath.value = ''
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    resuming.value = false
  }
}

function shortJobId(jobId?: string): string {
  return jobId ? jobId.slice(0, 12) : '-'
}

function formatTime(value?: string): string {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`运行记录 · ${task?.name ?? ''}`"
    width="min(1180px, 96vw)"
    top="7vh"
    data-test="run-dialog"
  >
    <!--
      三块内容改页签：容量/恢复条/运行表、补数编排、保存点。
      原来全部竖着叠，运行记录一多就把下面两块顶到很远（弹窗主体被限高后需要滚很久才看得到编排）。
      el-tabs 的 tab-pane 默认 lazy=false，用 v-show 切换 —— 三块始终挂载，现有 data-test 与用例不受影响。
    -->
    <el-tabs v-model="activeTab" class="run-tabs">
      <el-tab-pane name="runs" :label="runsTabLabel">
        <div class="runs-pane">
          <!--
            容量条：一行读数，用发丝线框起来并等距排布。
            原来是一块圆角浅灰底 + 8px 间距，数字和标签混在一起，
            运维扫一眼抓不到"可用 slot 是多少"这个唯一关键值。
          -->
          <div v-if="capacity" class="capacity">
            <span class="capacity-item">
              集群 slot：<b class="num">{{ capacity.slotsAvailable }}</b> 可用 / <span class="num">{{ capacity.slotsTotal }}</span> 总
            </span>
            <span v-if="capacity.slotBudget > 0" class="capacity-item">
              平台配额 <span class="num">{{ capacity.slotBudget }}</span>，已用 <span class="num">{{ capacity.slotsInUse }}</span>
            </span>
            <span class="capacity-item">排队中：<b class="num">{{ capacity.queuedRuns }}</b></span>
            <!-- B16：只看 slot 会让人以为集群很空；内存取不到时显示"未评估"而不是 0 -->
            <span v-if="capacity.memoryKnown" class="capacity-item" data-test="capacity-memory">
              内存：<b class="num">{{ Math.round(capacity.freeMemoryMb / 1024) }}</b> /
              <span class="num">{{ Math.round(capacity.physicalMemoryMb / 1024) }}</span> GB 可用
              <span v-if="capacity.minFreeMemoryMb > 0">
                （准入下限 {{ Math.round(capacity.minFreeMemoryMb / 1024 * 10) / 10 }} GB）
              </span>
            </span>
            <span v-else class="capacity-item" data-test="capacity-memory-unknown">
              内存：未评估（{{ capacity.message }}）
            </span>
            <span v-if="capacity.message !== 'ok'" class="capacity-warn">{{ capacity.message }}</span>
          </div>

          <el-alert
            v-if="activeRun"
            class="active-hint"
            type="success"
            :closable="false"
            show-icon
            :title="`当前有活跃运行：${RUN_STATUS_LABEL[activeRun.status]}（job ${shortJobId(activeRun.jobId)}）`"
            data-test="run-active"
          />

          <div class="resume-bar">
            <el-input
              v-model="savepointPath"
              placeholder="从保存点恢复：file:///… 、hdfs://… 或 s3://… （可在下方列表点击「填入恢复」）"
              clearable
              data-test="run-savepoint"
            />
            <el-button :loading="resuming" data-test="run-resume" @click="onResume">恢复</el-button>
            <!-- 有活跃运行时自动跟随；写明"自动刷新中"，用户才不会反复点刷新 -->
            <span
              v-if="polledAt"
              class="auto-hint"
              data-test="runs-auto-hint"
            >自动刷新中</span>
            <!-- 注意必须包一层箭头函数：`@click="load"` 会把 MouseEvent 当成 silent 传进去 -->
            <el-button :loading="loading" data-test="run-refresh" @click="() => load()">刷新列表</el-button>
          </div>

          <!--
            表格上方单独一条表头：带条数、以及"展开行看完整报错"的唯一提示。
            运行记录多的时候，用户不知道一共有几条、也不知道那 2 行截断的说明去哪看全文。
          -->
          <div class="table-head">
            <span class="table-head__title">运行记录</span>
            <span class="da-count">{{ runs.length }}</span>
            <span class="da-grow" />
            <span class="table-head__hint">说明列只显示前 2 行，点行首箭头看完整原文</span>
          </div>

          <el-table :data="runs" v-loading="loading" size="small" class="runs-table" data-test="run-table" empty-text="还没有运行记录">
            <!--
              失败运行的 message 常常是一大段 Flink 报错：实测在 261px 宽的「说明」列里折成 15 行，
              单行高 281px，一个弹窗只放得下 1~2 条。表格里限 2 行，完整原文放进行展开区
              —— 点击展开是「非 hover」的获取途径，键盘也能 Tab 到展开按钮。
            -->
            <el-table-column type="expand" width="36">
              <template #default="{ row }">
                <div class="run-message" :data-test="`run-message-${row.id}`">
                  <div class="run-message-head">说明原文（{{ (row.message || '').length }} 字）</div>
                  <div class="run-message-body">{{ row.message || '（无说明）' }}</div>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="116">
              <template #default="{ row }">
                <!--
                  状态改成「圆点 + 文字」：原来是一枚彩色 el-tag，
                  一行里唯一的高饱和色块落在状态上，密集列表看久了像一排交通灯。
                  圆点只承担颜色语义，文字仍是正文色。
                -->
                <span class="status-cell" :data-test="`run-status-${row.id}`">
                  <span
                    class="da-dot"
                    :class="{
                      'da-dot--ok': RUN_STATUS_TAG[row.status as keyof typeof RUN_STATUS_TAG] === 'success',
                      'da-dot--warn': RUN_STATUS_TAG[row.status as keyof typeof RUN_STATUS_TAG] === 'warning',
                      'da-dot--bad': RUN_STATUS_TAG[row.status as keyof typeof RUN_STATUS_TAG] === 'danger',
                      'da-dot--live': row.flinkState === 'RESTARTING',
                    }"
                  />
                  {{ RUN_STATUS_LABEL[row.status as keyof typeof RUN_STATUS_LABEL] }}
                </span>
                <!-- 崩溃重启：status 仍是 RUNNING，只有 flinkState 能看出来（2026-12-03 现场事故） -->
                <el-tag
                  v-if="row.flinkState === 'RESTARTING'"
                  type="warning"
                  size="small"
                  class="restart-tag"
                  :data-test="`run-restarting-${row.id}`"
                >重启中</el-tag>
                <!-- B16：排队位置可见，否则用户不知道"还要等几个" -->
                <span
                  v-if="row.status === 'QUEUED' && row.queueSeq"
                  class="queue-seq"
                  :data-test="`run-queue-seq-${row.id}`"
                >#{{ row.queueSeq }}</span>
              </template>
            </el-table-column>
            <el-table-column label="版本" width="64">
              <template #default="{ row }"><span class="mono">v{{ row.taskVersion }}</span></template>
            </el-table-column>
            <el-table-column label="触发" width="70">
              <template #default="{ row }">{{ row.trigger === 'RESUME' ? '恢复' : '提交' }}</template>
            </el-table-column>
            <el-table-column label="Job ID" width="120">
              <template #default="{ row }">
                <span class="mono">{{ shortJobId(row.jobId) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="保存点" min-width="140">
              <template #default="{ row }">
                <template v-if="row.savepointPath">
                  <!-- 点击即填入恢复框：B14 之前用户只能去 Flink 侧抄这个路径 -->
                  <el-button
                    link
                    type="primary"
                    :data-test="`run-savepoint-use-${row.id}`"
                    @click="useSavepoint(row.savepointPath)"
                  >
                    填入恢复
                  </el-button>
                  <span class="mono savepoint-text" :title="row.savepointPath">{{ row.savepointPath }}</span>
                </template>
                <span v-else class="hint">—</span>
              </template>
            </el-table-column>
            <el-table-column label="创建时间" width="140">
              <template #default="{ row }">
                <span class="mono time-cell">{{ formatTime(row.createdAt) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="说明" min-width="240">
              <template #default="{ row }">
                <!-- 说明是"日志片段"而不是文案：等宽字 + 次级底，读起来像在看日志的摘录 -->
                <span class="message clamp-2" :title="row.message || ''">{{ row.message || '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="172" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="['QUEUED', 'RUNNING', 'SUBMITTING'].includes(row.status) || row.flinkState === 'RESTARTING'"
                  link
                  type="primary"
                  :loading="busyRunId === row.id"
                  :data-test="`run-stop-${row.id}`"
                  @click="onStop(row)"
                >停止</el-button>
                <!--
                  STOPPING 也允许取消：保存点失败/作业在重启时，「停止」只会重复要保存点（后端 409），
                  「取消」是唯一的强制出口（不生成保存点）。现场只能去服务器 curl Flink，就是缺这个入口。
                -->
                <el-button
                  v-if="['RUNNING', 'SUBMITTING', 'STOPPING'].includes(row.status) || row.flinkState === 'RESTARTING'"
                  link
                  type="danger"
                  :loading="busyRunId === row.id"
                  :data-test="`run-cancel-${row.id}`"
                  @click="onCancel(row)"
                >{{ row.status === 'STOPPING' ? '强制取消' : '取消' }}</el-button>
                <el-button
                  v-if="row.status === 'QUEUED'"
                  link
                  type="primary"
                  :loading="busyRunId === row.id"
                  :data-test="`run-retry-${row.id}`"
                  @click="onRetryQueued(row)"
                >重试提交</el-button>
                <el-button
                  v-if="row.jobId"
                  link
                  type="primary"
                  :loading="busyRunId === row.id"
                  :data-test="`run-refresh-${row.id}`"
                  @click="onRefresh(row)"
                >刷新</el-button>
              </template>
            </el-table-column>
          </el-table>

        </div>
      </el-tab-pane>

      <el-tab-pane name="orchestration" label="补数编排">
        <!-- B18：编排（暂停实时 → 补数 → 恢复）。没有 sequence 列时这是唯一安全的补数方式 -->
        <div class="orchestration" data-test="run-orchestration">
          <div class="subpanel">
            <div class="subpanel__head">
              <span class="subpanel__title">补数编排（暂停实时 → 补数 → 恢复）</span>
              <span class="da-grow" />
              <el-button
                v-if="!showOrcForm && !activeOrchestration"
                size="small"
                type="primary"
                data-test="orc-new"
                @click="openOrcForm"
              >新建编排</el-button>
            </div>
            <div class="subpanel__note">
              没有 sequence 列时，实时与补数并发写会回退；用编排串起来才安全
            </div>
            <div class="subpanel__body">
              <!-- 新建表单：创建只是落 PENDING，不会立即停实时 -->
              <div v-if="showOrcForm" class="orc-form" data-test="orc-form">
                <el-input v-model="orcForm.tableName" placeholder="源表名，如 orders" data-test="orc-table" />
                <el-select v-model="orcForm.mode" data-test="orc-mode">
                  <el-option label="主键范围（KEY）" value="KEY" />
                  <el-option label="时间范围（TIME）" value="TIME" />
                </el-select>
                <el-input v-model="orcForm.rangeColumn" placeholder="分片列，如 id" data-test="orc-column" />
                <el-input v-model="orcForm.rangeStart" placeholder="起始（含）" data-test="orc-start" />
                <el-input v-model="orcForm.rangeEnd" placeholder="结束（不含）" data-test="orc-end" />
                <div class="orc-form__actions">
                  <el-button size="small" :loading="orcBusy" type="primary" data-test="orc-submit" @click="onCreateOrchestration">
                    创建（待确认）
                  </el-button>
                  <el-button size="small" data-test="orc-form-cancel" @click="showOrcForm = false">取消</el-button>
                  <span class="hint">创建后还要点「确认开始」才会停止实时同步。</span>
                </div>
              </div>

              <!-- 当前编排 -->
              <div v-if="activeOrchestration" class="orc-current" data-test="orc-current">
                <el-tag
                  :type="ORCHESTRATION_STATUS_TAG[activeOrchestration.status as OrchestrationStatus]"
                  size="small"
                  :data-test="`orc-status-${activeOrchestration.status}`"
                >
                  {{ ORCHESTRATION_STATUS_LABEL[activeOrchestration.status as OrchestrationStatus] }}
                </el-tag>
                <span class="mono orc-id">{{ activeOrchestration.id }}</span>
                <el-button
                  v-if="canConfirm(activeOrchestration)"
                  size="small"
                  type="danger"
                  :loading="orcBusy"
                  data-test="orc-confirm"
                  @click="onConfirmOrchestration"
                >确认开始（将停止实时同步）</el-button>
                <el-button
                  v-if="canCancel(activeOrchestration)"
                  size="small"
                  :loading="orcBusy"
                  data-test="orc-cancel"
                  @click="onCancelOrchestration"
                >取消编排</el-button>
                <el-button
                  v-if="canRetryResume(activeOrchestration)"
                  size="small"
                  type="danger"
                  :loading="orcBusy"
                  data-test="orc-retry-resume"
                  @click="onRetryResume"
                >重试恢复同步</el-button>

                <!-- 失败态要把"同步现在是什么状态"说清楚，不能只说失败 -->
                <el-alert
                  v-if="isFailed(activeOrchestration)"
                  :title="activeOrchestration.status === 'FAILED_RESUME'
                    ? '恢复失败：实时同步当前未运行，需要立即处理'
                    : '补数失败：实时同步已恢复，可重新发起补数'"
                  :type="activeOrchestration.status === 'FAILED_RESUME' ? 'error' : 'warning'"
                  :closable="false"
                  show-icon
                  data-test="orc-failed"
                >
                  <div class="mono">{{ activeOrchestration.message }}</div>
                </el-alert>
                <div v-else-if="activeOrchestration.message" class="hint orc-message" data-test="orc-message">
                  {{ activeOrchestration.message }}
                </div>
              </div>

              <p v-if="!showOrcForm && !activeOrchestration" class="subpanel__empty">
                没有进行中的编排：新建后先落「待确认」，确认才会暂停实时同步。
              </p>
            </div>
          </div>
        </div>

      </el-tab-pane>

      <el-tab-pane name="savepoints" :label="savepointsTabLabel">
        <!-- B03：保存点独立成块。它们不属于某一次运行——run 的字段会被覆盖，保存点文件却还在 -->
        <div v-if="savepoints.length" data-test="run-savepoints">
          <div class="subpanel">
            <div class="subpanel__head">
              <span class="subpanel__title">已登记保存点</span>
              <span class="da-count">{{ savepoints.length }}</span>
              <span class="da-grow" />
              <span class="subpanel__hint">删除由 Flink 真实执行；正被运行使用的不能删</span>
            </div>
            <el-table :data="savepoints" size="small" max-height="180" class="subpanel__table" data-test="run-savepoint-table">
              <el-table-column label="状态" width="90">
                <template #default="{ row }">
                  <el-tag
                    :type="row.status === 'ACTIVE' ? 'success' : row.status === 'FAILED' ? 'danger' : 'info'"
                    size="small"
                    effect="plain"
                  >
                    {{ row.status }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="路径" min-width="260">
                <template #default="{ row }">
                  <span class="mono">{{ row.path }}</span>
                  <div v-if="row.message" class="hint">{{ row.message }}</div>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="150">
                <template #default="{ row }">
                  <el-button
                    link
                    type="primary"
                    :disabled="row.status !== 'ACTIVE' || row.inUse"
                    :data-test="`savepoint-use-${row.id}`"
                    @click="useSavepoint(row.path)"
                  >恢复</el-button>
                  <el-button
                    link
                    type="danger"
                    :disabled="row.status !== 'ACTIVE' || row.inUse"
                    :loading="deletingId === row.id"
                    :data-test="`savepoint-delete-${row.id}`"
                    @click="onDeleteSavepoint(row)"
                  >删除</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>

        <p v-else class="hint savepoints-empty">
          还没有登记保存点：Flink 侧生成保存点后会出现在这里。
        </p>
      </el-tab-pane>
    </el-tabs>

    <template #footer>
      <el-button data-test="run-dialog-close" @click="visible = false">关闭</el-button>
    </template>

    <!-- B04：配置升级「先起后停」切换。单独组件是为了让"创建≠启动"这条语义有地方写清楚 -->
    <SwitchoverPanel :task="task" :visible="visible" @changed="emit('changed')" />
  </el-dialog>
</template>

<style scoped>
/*
 * 页签撑满弹窗主体：只有内容区滚动，标题与底部「关闭」永远在原位。
 * 高度链条是 el-dialog(flex, max-height:88vh) → __body(flex:1) → .run-tabs(100%) → __content(flex:1)，
 * 链条中任何一环缺 min-height:0，flex 子项都会按内容撑开而不会出现内部滚动。
 */
.run-tabs {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.run-tabs :deep(.el-tabs__header) {
  flex: none;
  margin-bottom: var(--da-space-2);
}

.run-tabs :deep(.el-tabs__content) {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

/* 运行记录页：容量条/恢复条固定，运行表吃掉剩余高度并在表体内滚动 */
.runs-pane {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  height: 100%;
  min-height: 0;
}

/*
 * 运行表的滚动上限直接给到「真正滚动的那个元素」（body-wrapper），而不是根节点。
 *
 * 实测教训：
 * 1. 先试 flex:1 —— 弹窗 body 的高度来自 flex:1 而非 height，子元素 height:100% 解析成 auto，
 *    高度链条断掉，30 条记录把表格撑到 3000px；
 * 2. 再试给根节点 max-height —— 根被限住了，但 EP 的 inner-wrapper 仍按内容高(856px)撑开，
 *    结果是被 overflow:hidden 硬裁掉最后几行（正是「行被切掉半行」的老问题）。
 * 所以上限只能加在 body-wrapper 上：它是 flex:1 + overflow 的元素，限住它才是真的滚动。
 */
.runs-pane > .el-table {
  flex: 0 1 auto;
  min-height: 0;
}

.runs-pane > .el-table :deep(.el-table__body-wrapper) {
  max-height: 46vh;
  overflow: auto;
  overscroll-behavior: contain;
}

.savepoints-empty {
  margin: var(--da-space-2) 0;
}

/* 编排现在独占一个页签，不再需要「与上方运行表分隔」的那条虚线和上边距 */
.orchestration {
  margin-top: 0;
  padding-top: 0;
  border-top: none;
}

/* 编排表单改成手风琴式的紧凑网格：一行放 3~5 个短控件，窄屏自动降列 */
.orc-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
}

.orc-form :deep(.el-input),
.orc-form :deep(.el-select) {
  width: 100%;
}

.orc-form__actions {
  grid-column: 1 / -1;
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.orc-current {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.orc-id {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.orc-message {
  flex-basis: 100%;
  word-break: break-all;
}

.queue-seq {
  margin-left: 4px;
  font-size: var(--da-font-2xs);
  color: var(--da-text-muted);
  font-variant-numeric: tabular-nums;
}

/*
 * 容量条：一条发丝线框 + 等距读数。
 * 原来是一块浅灰圆角底、8px 间距，数字与标签混排；
 * 这里把数字单独抬成墨色等宽，扫一眼先看到"还有几个 slot"。
 */
.capacity {
  display: flex;
  align-items: center;
  gap: var(--da-space-4);
  padding: 6px var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface-2);
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
  flex-wrap: wrap;
}

/* 读数之间用竖发丝线分隔：比空格更能表达"这是三个独立的读数" */
.capacity-item + .capacity-item {
  padding-left: var(--da-space-4);
  border-left: 1px solid var(--da-border);
}

.capacity-item .num {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-semibold);
}

.capacity-warn {
  margin-left: auto;
  padding: 1px 7px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-warning-soft);
  color: var(--da-warning);
  font-size: var(--da-font-2xs);
}

.active-hint {
  margin-bottom: 0;
}

.savepoint-text {
  margin-left: var(--da-space-2);
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
  word-break: break-all;
}

.resume-bar {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: 0;
}

.resume-bar :deep(.el-input) {
  flex: 1 1 auto;
  min-width: 0;
}

.mono {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
}

.hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

/* ── 运行表：外框 + 表头条 ─────────────────────────────────────── */
.table-head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  padding: 4px var(--da-space-3);
  border: 1px solid var(--da-border);
  border-bottom: none;
  border-radius: var(--da-radius) var(--da-radius) 0 0;
  background: var(--da-surface-2);
}

.table-head__title {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.table-head__hint {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

/* 表接在表头条下面，只给下半圈圆角（这样两者读起来是同一个面板） */
.runs-pane > .el-table.runs-table {
  border: 1px solid var(--da-border);
  border-radius: 0 0 var(--da-radius) var(--da-radius);
  overflow: hidden;
}

.status-cell {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
  color: var(--da-text);
}

.restart-tag {
  margin-left: var(--da-space-1);
}

.time-cell {
  color: var(--da-text-muted);
  font-variant-numeric: tabular-nums;
}

/*
 * 说明列：等宽 + 次级底，像日志摘录而不是一段散文。
 * 限 2 行是因为失败报错常是一大段 Flink 原文（实测 15 行 / 单行 281px），
 * 不夹住的话一个弹窗只放得下 1~2 条记录；完整原文仍在行的展开区里。
 */
.message {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.message.clamp-2 {
  display: -webkit-box;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
  line-clamp: 2;
  overflow: hidden;
  padding: 1px 6px;
  border-radius: var(--da-radius-xs);
  background: var(--da-surface-2);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  line-height: 1.4;
}

.run-message {
  padding: var(--da-space-2) var(--da-space-3);
  background: var(--da-surface-2);
  border-left: 2px solid var(--da-border-strong);
  border-radius: 0 var(--da-radius-xs) var(--da-radius-xs) 0;
}

.run-message-head {
  margin-bottom: var(--da-space-1);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.run-message-body {
  max-height: 220px;
  overflow: auto;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: var(--da-line);
  /* 报错原文允许任意断行与选中复制，不产生横向滚动 */
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  user-select: text;
}

/* ── 子面板（编排 / 保存点共用一套壳） ─────────────────────────── */
.subpanel {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  overflow: hidden;
}

.subpanel__head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  padding: 5px var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  background: var(--da-surface-2);
  flex-wrap: wrap;
}

.subpanel__title {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.subpanel__note {
  padding: 4px var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  background: var(--da-surface);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.subpanel__body {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3) var(--da-space-3);
}

.subpanel__hint {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

.subpanel__empty {
  margin: 0;
  color: var(--da-text-faint);
  font-size: var(--da-font-sm);
}

/* 子面板里的表格去掉自带外框，避免与壳形成双线 */
.subpanel__table.subpanel__table {
  border: none;
}
</style>
