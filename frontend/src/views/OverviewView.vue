<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { getOverviewSummary } from '@/api/overview'
import { useAutoRefresh, type RefreshSource } from '@/composables/useAutoRefresh'
import LiveBadge from '@/components/LiveBadge.vue'
import type { OverviewSummary } from '@/types/overview'
import { errorMessage } from '@/utils/feedback'

/**
 * 运行总览（V0.3.0 默认首页）。
 *
 * 设计原则（与需求文档一致，也是这个页面唯一值得坚持的东西）：
 * 1. **只显示真实数据**：处理行数、CDC 延迟、吞吐趋势在平台元数据里根本没有采集，
 *    这里显示"未接入 + 原因"，绝不填 0 或估算值；
 * 2. **先给判断，再给明细**：第一屏回答"现在正常吗"，第二屏才是趋势与资源，第三屏是待办；
 * 3. **每个数字都可下钻**：卡片、异常项、运行项都能点到任务详情，不停在"看一眼"。
 */
const router = useRouter()

const loading = ref(false)
const error = ref('')
const summary = ref<OverviewSummary | null>(null)
const window = ref<'1h' | '24h' | '7d'>('24h')

const WINDOWS: { value: '1h' | '24h' | '7d'; label: string }[] = [
  { value: '1h', label: '近 1 小时' },
  { value: '24h', label: '近 24 小时' },
  { value: '7d', label: '近 7 天' },
]

/**
 * 刷新（V0.4）。
 *
 * - `manual`：点按钮或切换窗口 —— 按钮转圈，失败给错误条，但**不清空已有数据**
 *   （清空会让人以为"什么都没了"，比看到旧数据更糟）；
 * - `auto`：定时轮询 —— 不显示任何 loading，失败直接抛给 `useAutoRefresh` 记退避与降级，
 *   页面保持上一次的结果。每 10 秒闪一次骨架屏是绝对不能接受的。
 */
async function load(mode: RefreshSource = 'manual'): Promise<void> {
  if (mode === 'manual') loading.value = true
  try {
    summary.value = await getOverviewSummary(window.value)
    error.value = ''
  } catch (cause) {
    if (mode === 'auto') {
      // 交给 composable：它负责计数、退避与「实时已降级」提示
      throw cause
    }
    error.value = errorMessage(cause, '运行总览加载失败')
  } finally {
    if (mode === 'manual') loading.value = false
  }
}

/**
 * 刷新节奏（V0.4）。
 *
 * <p>为什么**不**用 5 秒：Flink 派生的一切数据（状态、指标、checkpoint）由后端 30 秒
 * 巡检一轮写入，比 30 秒更快的轮询有一半是白跑——代价却是每次请求要打两次 Flink REST。
 * 15 秒正好落在"人感觉是活的"与"不放大集群压力"之间：最多落后一个采集周期。
 *
 * <p>空闲时 30 秒：没有作业在跑时，"别人刚启动了一个任务"最多 30 秒可见，与数据地板一致。
 */
const hasLiveWork = computed(() => {
  const s = summary.value
  return Boolean(s && (s.tasks.running > 0 || s.tasks.queued > 0))
})

const refreshIntervalMs = computed(() => (hasLiveWork.value ? 15_000 : 30_000))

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
  enabled: true,
  run: (source) => load(source),
  storageKey: 'dataark.auto.overview',
})

/**
 * 「数据时间」与「刷新时间」是两件事（V0.4）。
 *
 * `collectedAt` 每 10 秒前进一次，而指标采样可能早就停了——只显示前者，
 * 一个采集坏掉的首页会一直看起来是活的。所以：有活跃作业、但最后一条采样
 * 超过 2 个采集周期（60 秒）时，明确告警。
 */
const dataStale = computed(() => {
  const s = summary.value
  if (!s?.dataAsOf || !hasLiveWork.value) return false
  return Date.now() - new Date(s.dataAsOf).getTime() > 2 * 60 * 1000
})

function formatTime(value?: string | null): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

function toTask(taskId: string): void {
  void router.push({ name: 'task-detail', params: { id: taskId } })
}

/** 异常表格整行可点：模板里写内联类型注解会编译失败，逻辑放脚本里 */
function onAbnormalRowClick(row: { taskId: string }): void {
  toTask(row.taskId)
}

const health = computed(() => {
  const s = summary.value
  if (!s) return null
  if (s.abnormalTaskCount > 0) {
    return { level: 'bad' as const, text: `有 ${s.abnormalTaskCount} 个任务需要处理`, hint: '最近一次运行失败' }
  }
  if (s.tasks.running === 0 && s.tasks.queued === 0) {
    return { level: 'idle' as const, text: '当前没有运行中的任务', hint: '配置或启动任务后这里会显示同步态势' }
  }
  return { level: 'ok' as const, text: '任务运行正常，无失败记录', hint: `${s.tasks.running} 个运行中` }
})

/** KPI 卡片统一结构：数值可能为空（未接入），state 决定文案与颜色。 */
const kpis = computed(() => {
  const s = summary.value
  if (!s) return []
  // 后端配置了 non_null 序列化：null 字段在 JSON 里会整个消失，
  // 前端拿到的是 undefined。不归一化就会渲染成 "undefined 行"（实测踩到）。
  const rows = s.metrics.processedRows.value ?? null
  const lag = s.metrics.cdcLagSeconds.value ?? null
  const reconcile = s.reconciliation
  const reconcileValue = reconcile.state === 'OK' && reconcile.checked !== null
    ? `${reconcile.passed ?? 0} / ${reconcile.checked}`
    : null
  return [
    {
      key: 'tasks',
      label: '同步任务',
      value: String(s.tasks.total),
      unit: '个',
      sub: `${s.tasks.running} 运行中 · ${s.tasks.queued} 排队 · ${s.tasks.failed} 失败`,
      state: 'OK' as const,
      to: { name: 'tasks' },
    },
    {
      key: 'abnormal',
      label: '异常任务',
      value: String(s.abnormalTaskCount),
      unit: '个',
      sub: s.abnormalTaskCount > 0 ? '点击查看失败任务' : '没有失败记录',
      state: 'OK' as const,
      to: { name: 'tasks' },
      alarm: s.abnormalTaskCount > 0,
    },
    {
      key: 'datasources',
      label: '数据源',
      value: String(s.datasources.total),
      unit: '个',
      sub: `MySQL ${s.datasources.mysql} · Doris ${s.datasources.doris} · 可用 ${s.datasources.up}`,
      state: 'OK' as const,
      to: { name: 'datasources' },
    },
    {
      key: 'rows',
      label: '处理记录量',
      value: rows === null ? null : String(rows),
      unit: '行',
      // 口径必须写在卡片上：这不是"新增目标行数"，也不是"Doris 落库成功行数"
      sub: rows === null
        ? (s.metrics.processedRows.reason ?? '平台未采集该指标')
        : '窗口内 Source 读取增量（非落库行数）',
      state: s.metrics.processedRows.state,
      to: null,
    },
    {
      key: 'lag',
      label: '增量延迟',
      value: lag === null ? null : String(lag),
      unit: '秒',
      sub: s.metrics.cdcLagSeconds.reason ?? '平台未采集该指标',
      state: s.metrics.cdcLagSeconds.state,
      to: null,
    },
    {
      key: 'reconcile',
      label: '一致性核对',
      value: reconcileValue,
      unit: '通过 / 已核对',
      sub: reconcile.state !== 'OK'
        ? '核对数据暂不可用'
        : reconcile.checked
          ? `最近核对 ${formatTime(reconcile.lastFinishedAt)}`
          : '窗口内没有已完成的核对',
      state: reconcile.state,
      to: null,
    },
  ]
})

const capacity = computed(() => summary.value?.capacity ?? null)

/**
 * 吞吐趋势点（真实采样，按小时聚合）。
 *
 * 用内联 SVG 折线而不是引图表库：这里只需要一条 24 点以内的折线，
 * 引一个 echarts/chart.js 会让首屏包体涨几十 KB，而信息量几乎不增加。
 */
const trendPoints = computed(() => summary.value?.metrics.throughputTrend.points ?? [])

/**
 * 后端配置了 non_null：`value=null` 的字段会被整个省略，前端拿到的是 undefined。
 * 这里统一归一化，模板只判 null 即可（否则会渲染出 "undefined ms"）。
 */
const checkpointMs = computed(() => summary.value?.metrics.checkpointDuration?.value ?? null)
const backpressureMs = computed(() => summary.value?.metrics.backpressure?.value ?? null)

const trendGeometry = computed(() => {
  const points = trendPoints.value
  if (points.length === 0) {
    return null
  }
  const width = 640
  const height = 120
  const pad = 6
  // scaleMax 只用于坐标刻度（全 0 时避免除零）；展示的峰值必须是真实最大值
  const scaleMax = Math.max(...points.map((point) => point.rows), 1)
  const peak = Math.max(...points.map((point) => point.rows))
  // 单点时无法按 x 均分，直接画在中间
  const stepX = points.length > 1 ? (width - pad * 2) / (points.length - 1) : 0
  const coords = points.map((point, index) => {
    const x = points.length > 1 ? pad + index * stepX : width / 2
    const y = height - pad - (point.rows / scaleMax) * (height - pad * 2)
    return { x: Math.round(x * 10) / 10, y: Math.round(y * 10) / 10, rows: point.rows, at: point.at }
  })
  return { width, height, coords, peak, path: coords.map((c) => `${c.x},${c.y}`).join(' ') }
})

const trendTotal = computed(() => trendPoints.value.reduce((sum, point) => sum + point.rows, 0))

function formatHour(value: string): string {
  const date = new Date(value)
  return `${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')} ${String(date.getHours()).padStart(2, '0')}:00`
}

onMounted(() => {
  void load('manual')
})
</script>

<template>
  <section class="overview da-fill">
    <header class="da-page-head">
      <div>
        <div class="title-row">
          <h2>运行总览</h2>
          <LiveBadge
            v-if="summary"
            :last-updated-at="lastUpdatedAt"
            :interval-ms="refreshIntervalMs"
            :paused="refreshPaused"
            :degraded="refreshDegraded"
            :suspended="refreshSuspended"
            @toggle="togglePause"
          />
          <span v-if="summary" class="da-count" data-test="overview-data-time">
            数据 {{ formatTime(summary.dataAsOf) }}
          </span>
        </div>
        <p class="da-page-sub">平台运行态势：任务、异常、核对、资源。数值均来自后端实时聚合，未接入的指标会明确标注。</p>
      </div>
      <div class="da-page-actions">
        <el-radio-group v-model="window" size="small" data-test="overview-window" @change="() => load('manual')">
          <el-radio-button v-for="w in WINDOWS" :key="w.value" :value="w.value">{{ w.label }}</el-radio-button>
        </el-radio-group>
        <el-button :loading="manualRefreshing" data-test="overview-refresh" @click="refreshNow">刷新</el-button>
      </div>
    </header>

    <el-alert
      v-if="error"
      type="error"
      show-icon
      :closable="false"
      :title="error"
      data-test="overview-error"
    />

    <el-skeleton v-if="loading && !summary" :rows="6" animated />

    <template v-else-if="summary">
      <!-- 一句话结论：进页面先知道"要不要动手" -->
      <div v-if="health" class="health-line" :class="health.level" data-test="overview-health">
        <strong>{{ health.text }}</strong>
        <span class="hint">{{ health.hint }}</span>
      </div>

      <!-- 采集异常：指标停更比"没有指标"更危险——用户会以为最后那个数字还是当前的 -->
      <el-alert
        v-if="summary.metricsCollection.state === 'DEGRADED'"
        type="warning"
        show-icon
        :closable="false"
        data-test="overview-collection-degraded"
        :title="`指标采集已连续失败 ${summary.metricsCollection.consecutiveFailures} 轮，页面数字可能不是最新的`"
        :description="summary.metricsCollection.lastError || '引擎 REST 无响应，请检查 Flink 集群与网络'"
      />

      <!--
        自动刷新会让"刷新时间"一直前进，所以必须额外用「数据时间」证明数字是新的。
        采集坏了但页面还在自动刷新，是比"页面明显是旧的"更危险的失败模式。
      -->
      <el-alert
        v-if="dataStale"
        type="warning"
        show-icon
        :closable="false"
        data-test="overview-data-stale"
        :title="`指标数据停在 ${formatTime(summary.dataAsOf)}，已超过 2 个采集周期（60 秒）`"
        description="有任务在运行，但没有新的指标采样：巡检可能未生效或引擎 REST 不可达。页面上的延迟与处理量可能已过时。"
      />

      <!-- 第一屏：6 个 KPI -->
      <div class="kpi-grid" data-test="overview-kpis">
        <component
          :is="kpi.to ? 'button' : 'div'"
          v-for="kpi in kpis"
          :key="kpi.key"
          class="kpi"
          :class="{ clickable: !!kpi.to, alarm: kpi.alarm, empty: kpi.value === null }"
          :type="kpi.to ? 'button' : undefined"
          :data-test="`kpi-${kpi.key}`"
          @click="kpi.to ? router.push(kpi.to) : undefined"
        >
          <div class="kpi-label">{{ kpi.label }}</div>
          <div class="kpi-value">
            <template v-if="kpi.value !== null">
              {{ kpi.value }}<span class="kpi-unit">{{ kpi.unit }}</span>
            </template>
            <span v-else class="kpi-na">未接入</span>
          </div>
          <div class="kpi-sub" :title="kpi.sub">{{ kpi.sub }}</div>
        </component>
      </div>

      <!-- 第二屏：趋势 + 资源 -->
      <div class="mid-grid">
        <el-card shadow="never" class="trend-card">
          <template #header>
            <div class="card-header">
              <span class="card-title">同步吞吐趋势</span>
              <el-tag v-if="summary.metrics.throughputTrend.state !== 'OK'" size="small" type="info" effect="plain">
                未接入
              </el-tag>
            </div>
          </template>
          <div v-if="trendGeometry" class="trend" data-test="overview-trend">
            <svg
              class="trend-svg"
              :viewBox="`0 0 ${trendGeometry.width} ${trendGeometry.height}`"
              role="img"
              :aria-label="`近 ${window === '1h' ? '1 小时' : window === '7d' ? '7 天' : '24 小时'}吞吐趋势，合计 ${trendTotal} 行`"
            >
              <polyline class="trend-area" :points="`0,${trendGeometry.height} ${trendGeometry.path} ${trendGeometry.width},${trendGeometry.height}`" />
              <polyline class="trend-line" :points="trendGeometry.path" />
              <circle v-for="(c, i) in trendGeometry.coords" :key="i" :cx="c.x" :cy="c.y" r="2.4" class="trend-dot">
                <title>{{ formatHour(c.at) }}：{{ c.rows }} 行</title>
              </circle>
            </svg>
            <div class="trend-meta">
              <span>合计 <b class="da-num">{{ trendTotal }}</b> 行</span>
              <span class="hint">峰值 {{ trendGeometry.peak }} 行/小时 · {{ summary.metrics.throughputTrend.reason }}</span>
              <span class="hint">
                {{ formatHour(trendPoints[0].at) }} → {{ formatHour(trendPoints[trendPoints.length - 1].at) }}
              </span>
            </div>
          </div>
          <div v-else class="empty-block" data-test="overview-trend-empty">
            <p class="empty-title">暂无吞吐采样</p>
            <p class="hint">{{ summary.metrics.throughputTrend.reason }}</p>
            <p class="hint">作业运行时每 30 秒采样一次，至少两次采样后这里会显示按小时聚合的曲线。</p>
          </div>
        </el-card>

        <el-card shadow="never" class="resource-card">
          <template #header>
            <div class="card-header">
              <span class="card-title">集群资源</span>
              <el-tag
                v-if="summary.capacityState !== 'OK'"
                size="small"
                type="info"
                effect="plain"
                data-test="overview-capacity-state"
              >
                {{ summary.capacityState === 'NOT_CONFIGURED' ? '引擎未配置' : '不可用' }}
              </el-tag>
            </div>
          </template>
          <div v-if="capacity && summary.capacityState === 'OK'" class="capacity" data-test="overview-capacity">
            <div class="cap-item">
              <span class="cap-label">slot 可用 / 总数</span>
              <span class="cap-value da-num">{{ capacity.slotsAvailable }} / {{ capacity.slotsTotal }}</span>
            </div>
            <div class="cap-item">
              <span class="cap-label">平台已占用</span>
              <span class="cap-value da-num">{{ capacity.slotsInUse }}</span>
            </div>
            <div class="cap-item">
              <span class="cap-label">排队中</span>
              <span class="cap-value da-num">{{ capacity.queuedRuns }}</span>
            </div>
            <div class="cap-item">
              <span class="cap-label">集群未分配内存</span>
              <span class="cap-value da-num">
                {{ capacity.memoryKnown ? `${Math.round(capacity.freeMemoryMb / 1024)} GB` : '未评估' }}
              </span>
            </div>
            <div class="cap-item">
              <span class="cap-label">最近 checkpoint</span>
              <span class="cap-value da-num" data-test="overview-checkpoint">
                {{ checkpointMs === null ? '尚无数据' : `${checkpointMs} ms` }}
              </span>
            </div>
            <div class="cap-item">
              <span class="cap-label">源算子背压</span>
              <span class="cap-value da-num" data-test="overview-backpressure">
                {{ backpressureMs === null ? '未接入' : `${backpressureMs} ms` }}
              </span>
            </div>
            <p class="hint cap-hint">
              这是 Flink 集群真实容量；「平台准入上限」只是提交闸门，调大它不会增加 slot。
            </p>
          </div>
          <div v-else class="empty-block">
            <p class="empty-title">
              {{ summary.capacityState === 'NOT_CONFIGURED' ? '引擎未配置' : '容量信息不可用' }}
            </p>
            <p class="hint">配置 Flink CDC 引擎后可在这里看到 slot 与内存余量。</p>
          </div>
        </el-card>
      </div>

      <!-- 第三屏：异常与待办（最高优先级） -->
      <el-card shadow="never" class="table-card">
        <template #header>
          <div class="card-header">
            <span class="card-title">异常任务</span>
            <span v-if="summary.abnormalTaskCount > 0" class="hint">
              最近一次运行失败的任务，点击进入详情定位原因
            </span>
          </div>
        </template>
        <el-table
          v-if="summary.abnormalTasks.length"
          :data="summary.abnormalTasks"
          size="small"
          data-test="overview-abnormal"
          @row-click="onAbnormalRowClick"
        >
          <el-table-column label="任务" min-width="180">
            <template #default="{ row }">
              <el-button link type="primary" @click.stop="toTask(row.taskId)">{{ row.taskName }}</el-button>
            </template>
          </el-table-column>
          <el-table-column label="最近运行" width="120">
            <template #default="{ row }">
              <el-tag size="small" type="danger" effect="plain">{{ row.lastRunStatus }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="时间" width="160">
            <template #default="{ row }"><span class="da-num">{{ formatTime(row.lastRunAt) }}</span></template>
          </el-table-column>
          <el-table-column label="失败原因" min-width="280">
            <template #default="{ row }"><span class="reason">{{ row.message || '（无错误信息）' }}</span></template>
          </el-table-column>
        </el-table>
        <div v-else class="empty-block" data-test="overview-abnormal-empty">
          <p class="empty-title">没有异常任务</p>
          <p class="hint">最近一次运行均未失败；有失败时会出现在这里并可一键进入详情。</p>
        </div>
      </el-card>

      <div class="bottom-grid">
        <el-card shadow="never" class="table-card">
          <template #header><span class="card-title">最近运行</span></template>
          <el-table v-if="summary.recentRuns.length" :data="summary.recentRuns" size="small" data-test="overview-runs">
            <el-table-column label="任务" min-width="150">
              <template #default="{ row }">
                <el-button link type="primary" @click.stop="toTask(row.taskId)">{{ row.taskName }}</el-button>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="96">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'FAILED' ? 'danger' : row.status === 'RUNNING' ? 'success' : 'info'">
                  {{ row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="时间" width="150">
              <template #default="{ row }"><span class="da-num">{{ formatTime(row.createdAt) }}</span></template>
            </el-table-column>
          </el-table>
          <div v-else class="empty-block"><p class="empty-title">暂无运行记录</p></div>
        </el-card>

        <el-card shadow="never" class="table-card">
          <template #header>
            <div class="card-header">
              <span class="card-title">最近核对</span>
              <span class="hint" data-test="overview-reconcile-summary">
                窗口内已核对 {{ summary.reconciliation.checked ?? '—' }} · 通过 {{ summary.reconciliation.passed ?? '—' }}
              </span>
            </div>
          </template>
          <el-table v-if="summary.recentReconciliations.length" :data="summary.recentReconciliations" size="small">
            <el-table-column label="任务" min-width="150">
              <template #default="{ row }">
                <el-button link type="primary" @click.stop="toTask(row.taskId)">{{ row.taskName }}</el-button>
              </template>
            </el-table-column>
            <el-table-column label="结果" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'SUCCEEDED' ? 'success' : row.status === 'DIFF_FOUND' ? 'warning' : 'info'">
                  {{ row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="完成时间" width="150">
              <template #default="{ row }"><span class="da-num">{{ formatTime(row.finishedAt) }}</span></template>
            </el-table-column>
          </el-table>
          <div v-else class="empty-block">
            <p class="empty-title">暂无核对记录</p>
            <p class="hint">在任务详情里发起数据核对后，结果会汇总到这里。</p>
          </div>
        </el-card>
      </div>
    </template>
  </section>
</template>

<style scoped>
.overview {
  padding: 0;
}

.title-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.health-line {
  display: flex;
  flex: none;
  align-items: center;
  gap: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3);
  border-radius: 8px;
  border: 1px solid var(--da-border);
  background: var(--el-fill-color-lighter);
  font-size: var(--da-font-base);
}

.health-line.ok {
  border-color: var(--el-color-success-light-7);
  background: var(--el-color-success-light-9);
}

.health-line.bad {
  border-color: var(--el-color-danger-light-7);
  background: var(--el-color-danger-light-9);
}

.health-line.idle {
  border-color: var(--el-color-info-light-7);
  background: var(--el-color-info-light-9);
}

.health-line .hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

/* 6 个 KPI：1280 下 3 列，1680+ 6 列；不为了塞满而缩字号 */
.kpi-grid {
  display: grid;
  flex: none;
  grid-template-columns: repeat(auto-fit, minmax(168px, 1fr));
  gap: var(--da-space-2);
}

.kpi {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: 8px;
  background: var(--da-surface);
  text-align: left;
  font: inherit;
  color: inherit;
}

.kpi.clickable {
  cursor: pointer;
}

.kpi.clickable:hover {
  border-color: var(--el-color-primary);
}

.kpi.alarm {
  border-color: var(--el-color-danger-light-7);
}

.kpi-label {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.kpi-value {
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
  color: var(--da-text-strong);
}

.kpi-unit {
  margin-left: 2px;
  font-size: var(--da-font-sm);
  font-weight: 400;
  color: var(--da-text-muted);
}

.kpi-na {
  font-size: 15px;
  font-weight: 500;
  color: var(--da-text-muted);
}

.kpi-sub {
  overflow: hidden;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.4;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.mid-grid,
.bottom-grid {
  display: grid;
  /* minmax(0, 1fr)：不加 0，卡片里的表格会把整行顶宽 */
  grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr);
  gap: var(--da-space-2);
  min-height: 0;
}

.bottom-grid {
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
}

.card-title {
  font-weight: 600;
}

.table-card,
.trend-card,
.resource-card {
  min-width: 0;
}

.empty-block {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  min-height: 120px;
  padding: var(--da-space-3);
  text-align: center;
}

.empty-title {
  margin: 0;
  font-size: var(--da-font-base);
  font-weight: 600;
  color: var(--da-text);
}

.hint {
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.5;
}

.trend {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.trend-svg {
  width: 100%;
  height: 132px;
  overflow: visible;
}

.trend-line {
  fill: none;
  stroke: var(--el-color-primary);
  stroke-width: 2;
  stroke-linejoin: round;
  stroke-linecap: round;
}

.trend-area {
  fill: var(--el-color-primary-light-9);
  stroke: none;
}

.trend-dot {
  fill: var(--el-color-primary);
}

.trend-meta {
  display: flex;
  flex-wrap: wrap;
  gap: var(--da-space-2) var(--da-space-3);
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.trend-meta b {
  color: var(--da-text-strong);
}

.capacity {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  gap: var(--da-space-2) var(--da-space-3);
}

.cap-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.cap-label {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.cap-value {
  font-size: 17px;
  font-weight: 600;
  color: var(--da-text-strong);
}

.cap-hint {
  grid-column: 1 / -1;
}

.reason {
  display: block;
  overflow-wrap: anywhere;
  line-height: 1.45;
}

@media (max-width: 1080px) {
  .mid-grid,
  .bottom-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
