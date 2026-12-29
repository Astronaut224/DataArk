<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getMigration } from '@/api/migration'
import { getFlinkSqlCapabilities } from '@/api/flinkSql'
import { confirmDanger, errorMessage, notifyError, notifyInfo, notifySuccess } from '@/utils/feedback'
import { isTimeoutError } from '@/api/errors'
import { deleteTask, cancelRun, listActiveRuns, listCheckpointAlerts, listTasks, stopRun, submitTask, validateStored } from '@/api/task'
import { listDataSources } from '@/api/datasources'
import TaskEditDialog from '@/components/TaskEditDialog.vue'
import TaskVersionsDialog from '@/components/TaskVersionsDialog.vue'
import TaskRunsDialog from '@/components/TaskRunsDialog.vue'
import BackfillDialog from '@/components/BackfillDialog.vue'
import ReconcileDialog from '@/components/ReconcileDialog.vue'
import EtlPublishDialog from '@/components/EtlPublishDialog.vue'
import TaskBrowseDialog from '@/components/TaskBrowseDialog.vue'
import FlinkSqlTasksPanel from '@/components/FlinkSqlTasksPanel.vue'
import LiveBadge from '@/components/LiveBadge.vue'
import { useAutoRefresh, type RefreshSource } from '@/composables/useAutoRefresh'
import type { MigrationDraft, TableRouteSpec, TaskPrefill } from '@/types/task'
import type { DataSource } from '@/types/datasource'
import { RUN_STATUS_LABEL, RUN_STATUS_TAG, type RunView, type SyncTask } from '@/types/task'

const tasks = ref<SyncTask[]>([])
/**
 * 有 checkpoint 异常的任务 id（V0.3.2 列表页红点）。
 *
 * 为什么单独拉一个轻量接口而不是塞进任务列表：列表一页几十个任务，
 * 每行再查一次 checkpoint 就是 N+1；这里一次请求拿全部 id。
 */
const checkpointAlerts = ref<Set<string>>(new Set())
const datasources = ref<DataSource[]>([])
const loading = ref(false)
const loadError = ref('')

const editVisible = ref(false)
/** B27：从迁移草稿预填的内容（打开新建弹窗时生效） */
const prefill = ref<TaskPrefill | null>(null)
const route = useRoute()
const router = useRouter()
const editing = ref<SyncTask | null>(null)
const versionsVisible = ref(false)
const versionsTask = ref<SyncTask | null>(null)
const runsVisible = ref(false)
const runsTask = ref<SyncTask | null>(null)
const backfillVisible = ref(false)
const backfillTask = ref<SyncTask | null>(null)
const reconcileVisible = ref(false)
const reconcileTask = ref<SyncTask | null>(null)
const publishVisible = ref(false)
const publishTask = ref<SyncTask | null>(null)
const browseVisible = ref(false)
const browseTask = ref<SyncTask | null>(null)
const activeRuns = ref<RunView[]>([])
const submittingId = ref<string | null>(null)
const taskMode = ref<'cdc' | 'flink-sql'>('cdc')
const flinkSqlEnabled = ref(false)

const canCreate = computed(
  () =>
    datasources.value.some((item) => item.type === 'MYSQL')
    && datasources.value.some((item) => item.type === 'DORIS'),
)

/**
 * 刷新（V0.4）。
 *
 * <p>`auto` 与 `manual` 的区别只有两件事：**要不要显示 loading**、**失败要不要抛给
 * 轮询器**。共同点是**都不清空已有数据**——列表每 15 秒闪一次空表（或闪一次错误条）
 * 比"数据晚 15 秒"难用得多。
 *
 * <p>数据源单独缓存在 `datasources`：它只在新建/编辑任务时用到，但自动刷新里也一起拉，
 * 因为「数据源被删掉了但列表还显示可新建」比多一次查询更误导人。
 */
async function load(mode: RefreshSource = 'manual') {
  if (mode === 'manual') loading.value = true
  try {
    const [taskList, dsList, active, alerts] = await Promise.all([
      listTasks(),
      listDataSources(),
      listActiveRuns().catch(() => [] as RunView[]),
      // 红点是"锦上添花"：接口失败不该让整个列表报错
      listCheckpointAlerts().catch(() => [] as string[]),
    ])
    // 顺序有讲究：先更新 activeRuns，再算签名——否则高亮会把"上一轮的运行状态"
    // 当作基准，一进页面就整表误报"刚刚变了"
    datasources.value = dsList
    activeRuns.value = active
    checkpointAlerts.value = new Set(alerts)
    applyTasks(taskList)
    loadError.value = ''
  } catch (error) {
    if (mode === 'auto') {
      // 交给 composable：退避 + 徽标显示"已降级"，页面保持旧数据
      throw error
    }
    loadError.value = errorMessage(error)
  } finally {
    if (mode === 'manual') loading.value = false
  }
}

/**
 * 行级"刚刚变了"高亮（V0.4）。
 *
 * <p>自动刷新最大的副作用是「数据悄悄换了，人没察觉」。这里只在**运行状态**确实
 * 变化时给该行打 2 秒标记，让用户看到"这一行刚变"，而不是盯着一个会自己跳的表格。
 *
 * <p>为什么用 Set + 定时清除而不是 CSS animation：动画只在挂载时播一次，
 * 行被复用的情况下不会重播；用 class 才是可靠的。
 */
const HIGHLIGHT_MS = 2000
const changedIds = ref<Set<string>>(new Set())
const highlightTimers = new Map<string, ReturnType<typeof setTimeout>>()
let statusSignature = new Map<string, string>()

function signatureOf(task: SyncTask): string {
  const run = activeRunOf(task)
  return run ? `${run.id}:${run.status}` : 'IDLE'
}

/** 用新数据替换列表，并标出状态发生变化的那几行。 */
function applyTasks(next: SyncTask[]): void {
  const signatures = new Map<string, string>()
  const changed: string[] = []
  for (const task of next) {
    const signature = signatureOf(task)
    signatures.set(task.id, signature)
    const previous = statusSignature.get(task.id)
    // 首次加载（previous 为 undefined）不算"变化"，否则一进页面整表都在闪
    if (previous !== undefined && previous !== signature) {
      changed.push(task.id)
    }
  }
  statusSignature = signatures
  tasks.value = next
  for (const id of changed) {
    markChanged(id)
  }
}

function markChanged(taskId: string): void {
  changedIds.value = new Set(changedIds.value).add(taskId)
  const existing = highlightTimers.get(taskId)
  if (existing) clearTimeout(existing)
  highlightTimers.set(taskId, setTimeout(() => {
    const next = new Set(changedIds.value)
    next.delete(taskId)
    changedIds.value = next
    highlightTimers.delete(taskId)
  }, HIGHLIGHT_MS))
}

function rowClassName({ row }: { row: SyncTask }): string {
  return changedIds.value.has(row.id) ? 'row-changed' : ''
}

onUnmounted(() => {
  for (const timer of highlightTimers.values()) clearTimeout(timer)
  highlightTimers.clear()
})

function openCreate() {
  editing.value = null
  // 手动点「新建」时不带迁移草稿，避免上一次的预填残留
  prefill.value = null
  editVisible.value = true
}

/**
 * B27：消费 `/tasks?draftFrom=<migrationId>` —— 把迁移草稿转成建任务预填。
 *
 * <p>只填「能确定的部分」：源数据源按草稿里的 host 提示匹配，表名按草稿里的库名补全；
 * 匹配不到就留空并写进 notes，让用户自己选（不猜数据源）。
 */
async function consumeDraftFromQuery() {
  const migrationId = route.query.draftFrom
  if (typeof migrationId !== 'string' || !migrationId) {
    return
  }
  // 立即清掉 query，避免刷新或再次进入时重复预填
  void router.replace({ path: '/tasks' })

  try {
    const record = await getMigration(migrationId)
    const draft = record.draft ?? record.report?.draft
    const notes: string[] = []
    const tables: TableRouteSpec[] = []

    for (const table of draft?.tables ?? []) {
      if (!table.sourceTable || !table.sinkTable) {
        notes.push('草稿里有一张表的源表或目标表无法确定，需要手工填写')
        continue
      }
      const sinkDatabase = datasources.value.find((item) => item.id === matchedSinkId(draft))?.database
      const sourceDatabase = draft?.sourceDatabaseHint ?? ''
      tables.push({
        sourceTable: table.sourceTable.includes('.') || !sourceDatabase
          ? table.sourceTable
          : `${sourceDatabase}.${table.sourceTable}`,
        sinkTable: table.sinkTable.includes('.') || !sinkDatabase
          ? table.sinkTable
          : `${sinkDatabase}.${table.sinkTable}`,
        columns: (table.columns ?? []).map((column) => ({
          sourceColumn: column.sourceColumn,
          sinkColumn: column.sinkColumn,
        })),
      })
    }

    const sourceId = matchedSourceId(draft)
    if (!sourceId) {
      notes.push(
        `没能按主机提示（${draft?.sourceHostHint ?? '无'}）匹配到 MySQL 数据源，请手动选择`,
      )
    }
    notes.push(...(draft?.notes ?? []))

    prefill.value = {
      name: draft?.suggestedName ? `${draft.suggestedName}-迁移` : undefined,
      sourceDatasourceId: sourceId,
      sinkDatasourceId: matchedSinkId(draft),
      tables,
      notes,
    }
    editing.value = null
    editVisible.value = true
  } catch (error) {
    notifyError(`读取迁移草稿失败：${errorMessage(error)}`)
  }
}

/** 按 host 提示匹配源数据源；匹配不到返回空串（由用户选）。 */
function matchedSourceId(draft: MigrationDraft | undefined): string {
  const host = draft?.sourceHostHint
  const candidates = datasources.value.filter((item) => item.type === 'MYSQL')
  if (!host) {
    return ''
  }
  return candidates.find((item) => item.host === host)?.id ?? ''
}

/** 目标端无法从草稿推断：只有一个 DORIS 数据源时直接选它，否则留给用户。 */
function matchedSinkId(draft: MigrationDraft | undefined): string {
  const sinks = datasources.value.filter((item) => item.type === 'DORIS')
  if (sinks.length === 1) {
    return sinks[0].id
  }
  const database = draft?.sourceDatabaseHint
  return sinks.find((item) => item.database === database)?.id ?? ''
}

function openEdit(task: SyncTask) {
  editing.value = task
  editVisible.value = true
}

function activeRunOf(task: SyncTask): RunView | null {
  return activeRuns.value.find((run) => run.taskId === task.id) ?? null
}

/** 页头计数：把「有几个任务在跑」这种一眼要看的信息放到标题行，不靠用户逐行扫状态列。 */
const runningCount = computed(() => tasks.value.filter((task) => activeRunOf(task) !== null).length)

/**
 * 「更多」菜单只允许同时展开一行。
 * 用 id 而不是布尔：表格是多行复用的，布尔会让所有行一起展开。
 */
const moreOpenId = ref<string | null>(null)

/**
 * 当前展开「更多」的任务。
 *
 * <p>菜单渲染在表格之外（见模板里的注释），因此需要一个对象而不是在行内用 `row`。
 * 打开期间自动刷新是暂停的（见 refreshEnabled），所以这里不会因为数据刷新突然变 null；
 * 即便任务被删，`v-if` 也会让菜单自然消失。
 */
const moreOpenTask = computed(() => tasks.value.find((task) => task.id === moreOpenId.value) ?? null)

/** 有活跃运行时 15 秒一轮（后端巡检 30 秒一轮，再快就是白跑），空闲 30 秒。 */
const refreshIntervalMs = computed(() => (activeRuns.value.length > 0 ? 15_000 : 30_000))

/**
 * 任一弹窗或行内菜单打开时暂停自动刷新。
 *
 * <p>理由不是性能，是**不要在人操作到一半时换掉数据**：行内菜单开着时表格重建会
 * 让菜单突然消失；编辑弹窗开着时替换 `tasks` 会让"我正在改的这条"看起来变了。
 * 声明顺序上这个 computed 必须排在 `moreOpenId` 之后（setup 期间会被立即求值）。
 */
const refreshEnabled = computed(
  () => !editVisible.value
    && !versionsVisible.value
    && !runsVisible.value
    && !backfillVisible.value
    && !reconcileVisible.value
    && !browseVisible.value
    && moreOpenId.value === null,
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
  storageKey: 'dataark.auto.tasks',
})

/**
 * 菜单的视口坐标。
 *
 * 为什么需要这个：菜单最初是 `position: absolute` 落在单元格里，
 * 而 el-table 的固定列/表格体都有 `overflow: hidden`，菜单在边缘行会被**直接裁掉**
 * （实测右侧固定列里只露出半截，必须滚动才看得全）。
 *
 * 改成 `position: fixed` 并按触发按钮实测坐标定位：`fixed` 不受祖先 `overflow` 裁切
 * （祖先没有 transform 时）。注意 `fixed` 还不够——菜单原本还挂在单元格里，
 * 而单元格自带 `position/z-index` 形成层叠上下文，会被后面行盖住，
 * 所以菜单的 DOM 也移到了表格之外（见模板注释）。
 */
const menuPosition = ref<{ top: number; left: number } | null>(null)
const MENU_WIDTH = 148
const MENU_HEIGHT = 292

function toggleMore(task: SyncTask, event?: MouseEvent): void {
  if (moreOpenId.value === task.id) {
    moreOpenId.value = null
    return
  }
  const trigger = event?.currentTarget as HTMLElement | undefined
  const rect = trigger?.getBoundingClientRect()
  if (rect) {
    const viewportH = window.innerHeight || 800
    const viewportW = window.innerWidth || 1200
    // 下方空间不足就向上翻，避免贴底行时菜单跑到视口外
    const openUp = rect.bottom + MENU_HEIGHT > viewportH - 8
    const top = openUp ? Math.max(8, rect.top - MENU_HEIGHT - 4) : rect.bottom + 4
    // 右侧空间不足就贴右边，避免横向溢出
    const left = Math.min(rect.right - MENU_WIDTH, viewportW - MENU_WIDTH - 8)
    menuPosition.value = { top, left: Math.max(8, left) }
  } else {
    menuPosition.value = null
  }
  moreOpenId.value = task.id
}

function closeMore(): void {
  moreOpenId.value = null
  menuPosition.value = null
}

/** 菜单动作表：模板里只写「调哪个 handler」，避免 8 个按钮各写一遍关闭逻辑。 */
const moreAction = {
  openRuns,
  openBackfill,
  openReconcile,
  openPublish,
  openBrowse,
  openEdit,
  openVersions,
  onValidate,
  onDelete,
}

/** 执行菜单动作并顺手收起菜单（不收起会挡住下一行） */
function run(action: (task: SyncTask) => void | Promise<void>, task: SyncTask): void {
  closeMore()
  void action(task)
}

function toDetail(task: SyncTask): void {
  void router.push({ name: 'task-detail', params: { id: task.id } })
}

/** 停止：沿用原有的二次确认 + 权限/状态判定，只是入口从"平铺"移到主操作位 */
async function onStop(task: SyncTask): Promise<void> {
  const run0 = activeRunOf(task)
  if (!run0) {
    return
  }
  const ok = await confirmDanger('停止这次运行？', `任务 ${task.name} 的运行将被停止，已写入的数据不会回滚。`)
  if (!ok) {
    return
  }
  try {
    await stopRun(run0.id)
    notifySuccess('已发出停止请求')
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '停止失败'))
  }
}

/**
 * 强制取消：STOPPING 卡住时的唯一出口。
 *
 * <p>为什么需要：点「停止」后平台进入 STOPPING，若作业在 Flink 侧崩溃重启，
 * 保存点永远拿不到，平台要等 10 分钟超时才收敛。取消走 Flink 的 cancel（不生成保存点），
 * 能立刻把作业停掉——以前只能登录服务器 curl Flink。
 */
async function onForceCancel(task: SyncTask): Promise<void> {
  const run0 = activeRunOf(task)
  if (!run0) {
    return
  }
  const ok = await confirmDanger(
    '强制取消这次运行？',
    `任务 ${task.name} 的 Flink 作业会立即被取消（不生成保存点），已写入的数据不会回滚；下次启动会重新做全量快照。`,
  )
  if (!ok) {
    return
  }
  try {
    await cancelRun(run0.id)
    notifySuccess('已请求强制取消（不生成保存点）')
    await load()
  } catch (cause) {
    notifyError(errorMessage(cause, '强制取消失败'))
  }
}

/** Esc 与点击空白处关闭菜单：只挂一个 document 监听，比每个单元格各挂一份干净 */
function onDocumentClick(): void {
  closeMore()
}

/**
 * 滚动时收起菜单。
 *
 * <p>菜单是 `position: fixed`、坐标在打开时按按钮实测算好；页面（`.app-main`）一滚，
 * 按钮移走了而菜单不动，就会停在半空、和那一行脱开——比"被盖住"更难理解。
 * 用 capture 阶段监听，才能捕获 `.app-main` 这类内部滚动容器（scroll 不冒泡）。
 */
function onDocumentScroll(): void {
  if (moreOpenId.value !== null) {
    closeMore()
  }
}

function onDocumentKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape') {
    closeMore()
  }
}

/**
 * 时间统一成本地 `YYYY/MM/DD HH:mm:ss`。
 *
 * 原来直接渲染后端 ISO 串（`2026-11-30T08:58:18Z`，24 字符），在 150px 列里必然折行；
 * 格式化后 19 字符且是用户时区，既能一行放下也更好读。原始值留在 title 里备查。
 */
function formatTime(value?: string): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

function openBrowse(task: SyncTask): void {
  browseTask.value = task
  browseVisible.value = true
}

function openReconcile(task: SyncTask) {
  reconcileTask.value = task
  reconcileVisible.value = true
}

/** GL7：规则变更发布向导（默认"暂不发布"，高风险需显式勾选）。 */
function openPublish(task: SyncTask) {
  publishTask.value = task
  publishVisible.value = true
}

function openBackfill(task: SyncTask) {
  backfillTask.value = task
  backfillVisible.value = true
}

function openRuns(task: SyncTask) {
  runsTask.value = task
  runsVisible.value = true
}

async function onStart(task: SyncTask) {
  submittingId.value = task.id
  try {
    const run = await submitTask(task.id)
    if (run.status === 'FAILED') {
      notifyError(`提交失败：${run.message ?? '未知原因'}`)
    } else {
      notifySuccess(`已提交，job ${run.jobId?.slice(0, 12) ?? '(等待)'}`)
    }
    await load()
  } catch (error) {
    if (isTimeoutError(error)) {
      // 超时 ≠ 失败：后端可能已提交成功，只是没在超时时间内返回（现场 2026-12-04）
      notifyInfo('启动请求超时：后端可能仍在提交，请稍后刷新查看运行记录（通常 1 分钟内会出现）')
      await load()
    } else {
      notifyError(errorMessage(error))
    }
  } finally {
    submittingId.value = null
  }
}

function openVersions(task: SyncTask) {
  versionsTask.value = task
  versionsVisible.value = true
}

async function onValidate(task: SyncTask) {
  try {
    const result = await validateStored(task.id)
    if (result.valid) {
      notifySuccess('校验通过：当前版本可以生成合法 pipeline')
    } else {
      notifyError(`校验未通过：${(result.problems ?? []).slice(0, 3).join('；')}`)
    }
  } catch (error) {
    notifyError(errorMessage(error))
  }
}

async function onDelete(task: SyncTask) {
  const confirmed = await confirmDanger(
    `确认删除任务「${task.name}」？历史版本会一并删除（版本本身不可修改）。`,
    '删除任务',
  )
  if (!confirmed) {
    return
  }
  try {
    await deleteTask(task.id)
    notifySuccess('已删除')
    await load()
  } catch (error) {
    notifyError(errorMessage(error))
  }
}

function tableSummary(task: SyncTask): string {
  const count = task.tables?.length ?? 0
  if (count === 0) {
    return '未配置'
  }
  const fields = task.tables.reduce((total, table) => total + (table.columns?.length ?? 0), 0)
  return `${count} 表 / ${fields} 字段`
}

onUnmounted(() => {
  document.removeEventListener('click', onDocumentClick)
  document.removeEventListener('keydown', onDocumentKeydown)
  document.removeEventListener('scroll', onDocumentScroll, true)
})

/**
 * 探测 Flink SQL 功能开关：能力清单可用才显示任务类型页签，关闭时入口完全隐藏。
 * 探测失败按“未启用”处理，不影响既有 CDC 任务列表。
 */
async function loadFlinkSqlAvailability() {
  try {
    await getFlinkSqlCapabilities()
    flinkSqlEnabled.value = true
  } catch {
    flinkSqlEnabled.value = false
  }
}

onMounted(async () => {
  document.addEventListener('click', onDocumentClick)
  document.addEventListener('keydown', onDocumentKeydown)
  document.addEventListener('scroll', onDocumentScroll, true)
  void loadFlinkSqlAvailability()
  await load()
  await consumeDraftFromQuery()
})
</script>

<template>
  <section class="task-page da-fill">
    <div v-if="flinkSqlEnabled" class="task-kind-tabs" role="tablist" aria-label="任务类型">
      <button
        type="button"
        role="tab"
        class="task-kind-tab"
        :class="{ 'is-active': taskMode === 'cdc' }"
        :aria-selected="taskMode === 'cdc'"
        data-test="task-kind-tab-cdc"
        @click="taskMode = 'cdc'"
      >
        CDC 同步
      </button>
      <button
        type="button"
        role="tab"
        class="task-kind-tab"
        :class="{ 'is-active': taskMode === 'flink-sql' }"
        :aria-selected="taskMode === 'flink-sql'"
        data-test="task-kind-tab-flink-sql"
        @click="taskMode = 'flink-sql'"
      >
        Flink SQL 流式
      </button>
    </div>

    <template v-if="taskMode === 'cdc'">
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">同步任务 · Sync Tasks</p>
        <div class="title-row">
          <h2>同步任务</h2>
          <span class="da-count" data-test="task-total">共 {{ tasks.length }} 个</span>
          <span v-if="runningCount > 0" class="da-count running">
            <i class="da-dot da-dot--live" aria-hidden="true" />运行中 {{ runningCount }}
          </span>
          <LiveBadge
            :last-updated-at="lastUpdatedAt"
            :interval-ms="refreshIntervalMs"
            :paused="refreshPaused"
            :degraded="refreshDegraded"
            :suspended="refreshSuspended"
            @toggle="togglePause"
          />
        </div>
        <p class="da-page-sub">
          任务配置以版本形式保存：每次修改都会生成新版本，历史版本只读；保存前可先「试校验」查看将要提交的 pipeline。
        </p>
      </div>
      <div class="da-page-actions">
        <el-button :loading="manualRefreshing" data-test="task-refresh" @click="refreshNow">刷新</el-button>
        <el-button type="primary" :disabled="!canCreate" data-test="task-create" @click="openCreate">
          新建任务
        </el-button>
      </div>
    </header>

    <el-alert
      v-if="!canCreate && !loading"
      class="notice"
      type="warning"
      :closable="false"
      show-icon
      title="至少需要一个 MySQL 数据源和一个 Doris 数据源，才能创建同步任务"
    />

    <el-alert
      v-if="loadError"
      class="notice"
      type="error"
      :closable="false"
      show-icon
      :title="`加载失败：${loadError}`"
      data-test="task-error"
    />

    <el-table
      v-loading="loading"
      size="small"
      :data="tasks"
      row-key="id"
      :row-class-name="rowClassName"
      data-test="task-table"
      empty-text="还没有任务，先创建第一个同步任务"
    >
      <el-table-column prop="name" label="任务名称" min-width="200">
        <template #default="{ row }">
          <div class="task-name">
            <!-- V0.3.2：checkpoint 异常红点。用 title 说明原因，不占用列宽 -->
            <el-tooltip
              v-if="checkpointAlerts.has(row.id)"
              content="Checkpoint 持续失败：目标端可能积压，详情页可见失败次数"
              placement="top"
            >
              <span class="ck-alert-dot" :data-test="`task-ck-alert-${row.id}`" aria-label="checkpoint 异常" />
            </el-tooltip>
            {{ row.name }}
          </div>
          <!-- 描述是可选备注：单行省略 + title 兜底，不让它把每行都撑成两行（实测 61px → 42px） -->
          <div v-if="row.description" class="task-desc" :title="row.description">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="源 → 目标" min-width="210">
        <template #default="{ row }">
          <span class="chain">
            {{ row.source?.name ?? '（数据源已删除）' }}
            <span class="chain-arrow">→</span>
            {{ row.sink?.name ?? '（数据源已删除）' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="表 / 字段" width="120">
        <template #default="{ row }">{{ tableSummary(row) }}</template>
      </el-table-column>
      <el-table-column label="版本" width="76">
        <template #default="{ row }">v{{ row.currentVersion }}</template>
      </el-table-column>
      <el-table-column label="运行状态" width="112">
        <template #default="{ row }">
          <!--
            状态用「点 + 文字」而不是实心标签：
            一屏几十行都挂彩色标签时，真正的异常行反而看不出差异。
            点的颜色只表达状态类别，文字仍是正文色（对比度由 base.css 保证）。
          -->
          <span
            v-if="activeRunOf(row)"
            class="run-state"
            :data-test="`task-run-status-${row.id}`"
          >
            <i
              class="da-dot"
              :class="activeRunOf(row)!.flinkState === 'RESTARTING' ? 'da-dot--warn' : 'da-dot--live'"
              aria-hidden="true"
            />
            <el-tag :type="RUN_STATUS_TAG[activeRunOf(row)!.status]" size="small" effect="plain">
              {{ RUN_STATUS_LABEL[activeRunOf(row)!.status] }}
            </el-tag>
          </span>
          <span v-else class="idle" :data-test="`task-run-status-${row.id}`">未运行</span>
        </template>
      </el-table-column>
      <el-table-column label="更新时间" width="150">
        <template #default="{ row }">
          <span class="num" :title="row.updatedAt">{{ formatTime(row.updatedAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="300" fixed="right">
        <template #default="{ row }">
          <!--
            主次分离：默认只留「详情 / 启动或停止 / 更多」。
            9 个动作平铺时，用户分不清「看」和「改」，误点删除的风险也高。
            菜单不用 el-dropdown：dropdown 的内容 teleport 到 body，键盘焦点顺序会跳出表格行，
            且组件测试里必须先触发 popper 才能拿到元素。这里用自己的面板（渲染在表格外，见下方注释）。
          -->
          <div class="actions">
            <el-button link type="primary" :data-test="`task-detail-${row.id}`" @click="toDetail(row)">详情</el-button>
            <el-button
              v-if="!activeRunOf(row)"
              link
              type="success"
              :loading="submittingId === row.id"
              :data-test="`task-start-${row.id}`"
              @click="onStart(row)"
            >启动</el-button>
            <el-button
              v-else-if="activeRunOf(row)!.status === 'STOPPING' || activeRunOf(row)!.flinkState === 'RESTARTING'"
              link
              type="danger"
              :data-test="`task-force-cancel-${row.id}`"
              @click="onForceCancel(row)"
            >强制取消</el-button>
            <el-button
              v-else
              link
              type="warning"
              :data-test="`task-stop-${row.id}`"
              @click="onStop(row)"
            >停止</el-button>
            <el-button
              link
              :data-test="`task-more-${row.id}`"
              :aria-expanded="moreOpenId === row.id"
              aria-haspopup="menu"
              @click.stop="toggleMore(row, $event)"
            >更多</el-button>
          </div>

        </template>
      </el-table-column>
    </el-table>

    <!--
      「更多」菜单渲染在表格之外（仍在组件内）：
      el-table 给每个 .el-table__cell 都设了 position:relative + z-index，
      单元格自身就是一个层叠上下文；菜单放在单元格里时，即使 position:fixed + z-index:3000，
      也会被**后面行**的同级单元格按 DOM 顺序盖住（2026-12-04 现场截图：第 2 行的按钮压在菜单上）。
      移到表格外后不再受表格内部层叠上下文影响；坐标仍由 toggleMore() 按按钮实测计算。
    -->
    <div
      v-if="moreOpenTask"
      class="more-menu"
      role="menu"
      :data-test="`task-menu-${moreOpenTask.id}`"
      :style="menuPosition ? { top: `${menuPosition.top}px`, left: `${menuPosition.left}px` } : undefined"
    >
      <button type="button" role="menuitem" class="more-item" :data-test="`task-runs-${moreOpenTask.id}`" @click.stop="run(moreAction.openRuns, moreOpenTask)">
        运行记录
      </button>
      <button type="button" role="menuitem" class="more-item" :data-test="`task-backfill-${moreOpenTask.id}`" @click.stop="run(moreAction.openBackfill, moreOpenTask)">
        历史补数
      </button>
      <button type="button" role="menuitem" class="more-item" :data-test="`task-reconcile-${moreOpenTask.id}`" @click.stop="run(moreAction.openReconcile, moreOpenTask)">
        数据核对
      </button>
      <button type="button" role="menuitem" class="more-item" :data-test="`task-browse-${moreOpenTask.id}`" @click.stop="run(moreAction.openBrowse, moreOpenTask)">
        数据浏览
      </button>
      <div class="more-sep" role="separator" />
      <button type="button" role="menuitem" class="more-item" :data-test="`task-edit-${moreOpenTask.id}`" @click.stop="run(moreAction.openEdit, moreOpenTask)">
        编辑配置
      </button>
      <button type="button" role="menuitem" class="more-item" :data-test="`task-versions-${moreOpenTask.id}`" @click.stop="run(moreAction.openVersions, moreOpenTask)">
        配置版本
      </button>
      <button type="button" role="menuitem" class="more-item" :data-test="`task-validate-${moreOpenTask.id}`" @click.stop="run(moreAction.onValidate, moreOpenTask)">
        校验配置
      </button>
      <!-- GL7：只在启用 ETL 的任务上出现（没有 ETL 规则就没有"存量口径"问题） -->
      <button
        v-if="moreOpenTask.etlEnabled"
        type="button"
        role="menuitem"
        class="more-item"
        :data-test="`task-publish-${moreOpenTask.id}`"
        @click.stop="run(moreAction.openPublish, moreOpenTask)"
      >
        发布规则变更
      </button>
      <div class="more-sep" role="separator" />
      <button type="button" role="menuitem" class="more-item danger" :data-test="`task-delete-${moreOpenTask.id}`" @click.stop="run(moreAction.onDelete, moreOpenTask)">
        删除任务
      </button>
    </div>

    <TaskEditDialog
      v-model="editVisible"
      :task="editing"
      :datasources="datasources"
      :prefill="prefill"
      @saved="load"
    />
    <TaskVersionsDialog v-model="versionsVisible" :task="versionsTask" />
    <TaskRunsDialog v-model="runsVisible" :task="runsTask" @changed="load" />
    <BackfillDialog v-model="backfillVisible" :task="backfillTask" @changed="load" />
    <ReconcileDialog v-model="reconcileVisible" :task="reconcileTask" @changed="load" />
    <EtlPublishDialog
      v-model="publishVisible"
      :task-id="publishTask?.id ?? ''"
      @published="load"
    />
    <TaskBrowseDialog v-model="browseVisible" :task="browseTask" :datasources="datasources" />
    </template>
    <FlinkSqlTasksPanel v-else :datasources="datasources" />
  </section>
</template>

<style scoped>
.task-page {
  /* 内边距交给外壳统一负责：原来 app-main 24 + task-page 24 = 48px 双层留白 */
  padding: 0;
}

.task-kind-tabs {
  display: inline-flex;
  gap: var(--da-space-1);
  margin-bottom: var(--da-space-3);
  padding: var(--da-space-1);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-bg-sunken);
}

.task-kind-tab {
  padding: 6px 14px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-bg-sunken);
  color: var(--da-text-muted);
  font: inherit;
  font-size: var(--da-font-base);
  cursor: pointer;
}

.task-kind-tab:hover,
.task-kind-tab:focus-visible {
  color: var(--da-text-strong);
  outline: 2px solid var(--da-accent-ink);
  outline-offset: 1px;
}

.task-kind-tab.is-active {
  border-color: var(--da-border-strong);
  background: var(--da-surface);
  color: var(--da-accent-ink);
  font-weight: 600;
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

/* 运行中的计数胶囊：琥珀点 + 中性文字。它只是"有几个在跑"，不是成功态 */
.da-count.running {
  border-color: var(--da-accent-line);
  background: var(--da-accent-soft);
  color: var(--da-text);
}

.da-count.running .da-dot {
  margin-right: 1px;
}

.notice {
  flex: none;
  margin: 0;
}

.task-name {
  font-weight: 600;
  line-height: 1.4;
}

/* 运行状态：点 + 标签，标签用 plain 变体（实心色块会让整行显得"都在报警"） */
.run-state {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

/* checkpoint 异常红点：放在任务名前面，和"运行状态"列区分开
   （运行状态说的是 Flink 作业在不在跑，红点说的是状态后端健不健康） */
.ck-alert-dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  margin-right: 6px;
  border-radius: 50%;
  background: var(--el-color-danger);
  vertical-align: middle;
}

.task-desc {
  margin-top: 1px;
  overflow: hidden;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.35;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.chain {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.chain-arrow {
  color: var(--da-text-faint);
  font-family: var(--da-font-mono);
}

.idle {
  color: var(--el-text-color-placeholder);
  font-size: var(--da-font-sm);
}

/*
 * 自动刷新时的「这一行刚变了」提示。
 * 用 class + 脚本定时移除，而不是 CSS animation：行被复用后动画不会重播。
 * 之所以要这个提示：表格自己换数是无声的，用户很容易看着旧印象做判断。
 */

.actions {
  display: flex;
  align-items: center;
  gap: 0;
}

/*
 * EP 给相邻按钮固定 12px 左边距；改成 0 并用内边距控制。
 * 高度锁 32px：链接按钮默认只有约 22px，密集表格里点起来太窄（可点击性不因密度下降）。
 */
.actions :deep(.el-button.is-link) {
  display: inline-flex;
  align-items: center;
  height: var(--da-control-h);
  margin-left: 0;
  padding: 0 6px;
  font-size: var(--da-font-base);
}

.act-sep {
  width: 1px;
  height: 14px;
  margin: 0 2px;
  background: var(--da-border);
}

/*
 * 「更多」菜单：渲染在表格之外、用 fixed 定位（坐标由 toggleMore 计算）。
 * 不能放回单元格：el-table 给每个 .el-table__cell 都设了 position:relative + z-index，
 * 单元格自身就是层叠上下文，菜单的 z-index 再大也只在这个上下文里比，
 * 后面行的同级单元格会按 DOM 顺序把它盖住（2026-12-04 现场截图）。
 */
.more-menu {
  /*
   * fixed 而不是 absolute：absolute 会被 el-table 的 overflow 裁切（实测右侧固定列半截不可见）。
   * 坐标由 JS 按触发按钮的 getBoundingClientRect() 计算，见 toggleMore()。
   */
  position: fixed;
  z-index: 3000;
  display: flex;
  flex-direction: column;
  /* 与脚本里的 MENU_WIDTH 保持一致：估算宽度比实际小会导致贴右边缘时仍溢出 */
  width: 148px;
  padding: 4px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-md);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-md);
}

.more-item {
  display: block;
  width: 100%;
  padding: 6px 10px;
  border: 0;
  border-radius: var(--da-radius-sm);
  background: transparent;
  color: var(--da-text);
  font: inherit;
  font-size: var(--da-font-base);
  text-align: left;
  cursor: pointer;
}

.more-item:hover,
.more-item:focus-visible {
  background: var(--da-surface-2);
  color: var(--da-text-strong);
}

.more-item.danger {
  color: var(--da-danger);
}

.more-item.danger:hover {
  background: var(--da-danger-soft);
}

.more-sep {
  height: 1px;
  margin: 4px 2px;
  background: var(--da-border);
}
</style>
