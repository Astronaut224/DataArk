<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useAutoRefresh } from '@/composables/useAutoRefresh'
import {
  createReconcile,
  getReconcile,
  listReconcileDiffs,
  listReconciliations,
  startReconcile,
  retryReconcile,
  listReconcileSchemaDiffs,
} from '@/api/reconcile'
import { createBackfillFromReconcile } from '@/api/backfill'
import ExtraKeyRepairDialog from './ExtraKeyRepairDialog.vue'
import { fetchTableBounds } from '@/api/datasources'
import { errorMessage, notifyError, notifyInfo, notifySuccess, notifyWarning } from '@/utils/feedback'
import { csvTimestamp, downloadCsv, toCsv } from '@/utils/csv'
import {
  RECONCILE_KIND_LABEL,
  RECONCILE_STATUS_LABEL,
  RECONCILE_STATUS_TAG,
  type ReconcileDiff,
  type ReconcileJob,
  type ReconcileKind,
  type ReconcilePayload,
  type SyncTask,
  type ReconcileSchemaDiff,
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

const form = ref<ReconcilePayload>({
  tableName: '',
  keyColumns: ['id'],
  comparedColumns: undefined,
  rangeMode: 'KEY',
  rangeColumn: '',
  rangeStart: '',
  rangeEnd: '',
  maxKeys: 50000,
  sampleLimit: 100,
  shards: 1,
})

const keyColumnsText = ref('id')
/** 分片 > 1 时必须给范围列：后端会 400，这里提前提示，避免用户白点一次 */
const shardsNeedsRange = computed(
  () => (form.value.shards ?? 1) > 1 && !(form.value.rangeColumn ?? '').trim(),
)
const jobs = ref<ReconcileJob[]>([])
const current = ref<ReconcileJob | null>(null)
const diffs = ref<ReconcileDiff[]>([])
/** B22：表结构差异。与数据差异分开存/展示——结构错和数据错要改的地方完全不同 */
const schemaDiffs = ref<ReconcileSchemaDiff[]>([])
const activeKind = ref<ReconcileKind | ''>('')
const loading = ref(false)
const busy = ref(false)
/** B20：补数联动结果说明（「覆盖了多少键、哪些补不了」必须显示出来） */
const linkNote = ref('')

/** 只有存在「缺失键/字段差异」时才可能补数：多余键补数修不了。 */
const canBackfill = computed(() => {
  const job = current.value
  return !!job && job.status === 'DIFF_FOUND' && !job.truncated
    && (job.missingKeys > 0 || job.fieldDiffs > 0)
})

/**
 * B29：能否发起「修复多余键」（删除目标端多出的行）。
 *
 * 三个条件缺一不可：核对已完成、没被截断、确实有多余键。
 * 截断的核对只知道一部分多余键，此时删除等于「修一部分、假装修完」。
 */
const canRepairExtraKeys = computed(() => {
  const job = current.value
  return !!job && (job.status === 'DIFF_FOUND' || job.status === 'SUCCEEDED')
    && !job.truncated && job.extraKeys > 0
})

/** 修复弹窗：需要把依据的核对作业传下去 */
const repairVisible = ref(false)

function openRepair() {
  if (!canRepairExtraKeys.value) {
    return
  }
  repairVisible.value = true
}

/** 修复执行后重新拉一次结果，让多余键计数跟着变 */
async function onRepairDone() {
  await onRefresh()
  emit('changed')
}

const tableOptions = computed(() =>
  (props.task?.tables ?? []).map((table) => ({
    label: table.sourceTable,
    value: table.sourceTable.includes('.') ? table.sourceTable.split('.').pop()! : table.sourceTable,
    sinkColumns: table.columns.map((column) => column.sinkColumn),
  })),
)

const currentSinkColumns = computed(() => {
  const matched = tableOptions.value.find((item) => item.value === form.value.tableName)
  return matched?.sinkColumns ?? []
})

/** 差异汇总：四类分开显示，数量一致时也要能看出「内容是否一致」。 */
const diffSummary = computed(() => {
  const job = current.value
  if (!job) {
    return null
  }
  return {
    rows: `源端 ${job.sourceRows} 行 / 目标端 ${job.sinkRows} 行`,
    keys: `源端 ${job.sourceKeys} 键 / 目标端 ${job.sinkKeys} 键`,
    total: job.missingKeys + job.extraKeys + job.fieldDiffs,
  }
})

watch(visible, async (open) => {
  if (!open || !props.task) {
    return
  }
  if (!form.value.tableName && tableOptions.value.length) {
    form.value.tableName = tableOptions.value[0].value
  }
  current.value = null
  diffs.value = []
  activeKind.value = ''
  await load()
})

async function load() {
  if (!props.task) {
    return
  }
  loading.value = true
  try {
    const list = await listReconciliations(props.task.id)
    jobs.value = Array.isArray(list) ? list : []
    if (!current.value && jobs.value.length) {
      current.value = jobs.value[0]
      // 自动选中首个作业时两个都要加载：只加载数据差异会让 schema 告警静默消失
      await Promise.all([loadDiffs(), loadSchemaDiffs()])
    }
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    loading.value = false
  }
}

async function loadSchemaDiffs() {
  if (!current.value) {
    return
  }
  try {
    const list = await listReconcileSchemaDiffs(current.value.id)
    schemaDiffs.value = Array.isArray(list) ? list : []
  } catch {
    // schema 差异读失败不该挡住数据差异展示（两者独立）
    schemaDiffs.value = []
  }
}

async function loadDiffs() {
  if (!current.value) {
    return
  }
  try {
    const list = await listReconcileDiffs(
      current.value.id,
      activeKind.value || undefined,
      100,
    )
    diffs.value = Array.isArray(list) ? list : []
  } catch (error) {
    diffs.value = []
    notifyError(errorMessage(error))
  }
}

function payloadOf(): ReconcilePayload {
  const keys = keyColumnsText.value
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean)
  return {
    ...form.value,
    keyColumns: keys,
    rangeColumn: form.value.rangeColumn?.trim() || undefined,
    rangeStart: form.value.rangeStart?.trim() || undefined,
    rangeEnd: form.value.rangeEnd?.trim() || undefined,
  }
}

const boundsChecking = ref(false)
const exporting = ref(false)

/**
 * 导出「多余键」为 CSV。
 *
 * <p>为什么单独再拉一次而不是导出当前表格：表格只是**样本**（默认 100 条），
 * 而删多余键需要完整清单；这里按后端上限（1000）尽量取全，并在达到上限时明确提示。
 */
async function onExportExtraCsv() {
  if (!current.value) {
    notifyError('请先执行一次核对')
    return
  }
  exporting.value = true
  try {
    const rows = await listReconcileDiffs(current.value.id, 'EXTRA', 1000)
    if (!Array.isArray(rows) || rows.length === 0) {
      notifyInfo('这次核对没有多余键，无需导出')
      return
    }
    const csv = toCsv(
      ['键', '列', '源端', '目标端'],
      rows.map((row) => [row.keyValue, row.columnName ?? '', row.sourceValue ?? '', row.sinkValue ?? '']),
    )
    const table = (current.value.tableName || 'table').replace(/[^\w.-]+/g, '_')
    downloadCsv(`reconcile-${table}-extra-${csvTimestamp()}.csv`, csv)
    if (rows.length >= 1000) {
      notifyWarning(`已导出 1000 行（后端单次上限）；清单可能不全，建议按范围/分片缩小核对后分批导出`)
    } else {
      notifySuccess(`已导出 ${rows.length} 个多余键`)
    }
  } catch (error) {
    notifyError(errorMessage(error, '导出失败'))
  } finally {
    exporting.value = false
  }
}

/**
 * 探测范围边界：后端跑 `SELECT MIN(col), MAX(col)`，回填左闭右开区间。
 *
 * <p>用于「按月/日核对」场景，省掉去数据库查 max(create_date) 这一步。
 */
async function onProbeBounds() {
  const sourceId = props.task?.source?.id
  const table = form.value.tableName.trim()
  const column = (form.value.rangeColumn ?? '').trim()
  if (!sourceId || !table || !column) {
    notifyError('请先选择表并填写范围列')
    return
  }
  boundsChecking.value = true
  try {
    const bounds = await fetchTableBounds(sourceId, table, column)
    if (!bounds.suggestedStart || !bounds.suggestedEnd) {
      notifyError(
        `已取到 min=${bounds.min ?? '空'} max=${bounds.max ?? '空'}，但该列无法自动给出建议区间（${bounds.kind}），请手动填写`,
      )
      return
    }
    form.value.rangeStart = bounds.suggestedStart
    form.value.rangeEnd = bounds.suggestedEnd
    // 探测结果本身就是按列类型算的：整数列给整数、时间列给 ISO。
    // 顺手把「分片方式」切到匹配的模式，避免"填了 id 却按时间校验"这类来回试错。
    if (bounds.kind === 'NUMBER') {
      form.value.rangeMode = 'KEY'
    } else if (bounds.kind === 'TIME') {
      form.value.rangeMode = 'TIME'
    }
    notifySuccess(`已填充范围：${bounds.suggestedStart} → ${bounds.suggestedEnd}（不含）`)
  } catch (error) {
    notifyError(errorMessage(error, '探测边界失败'))
  } finally {
    boundsChecking.value = false
  }
}

async function onCreateAndRun() {
  if (!props.task) {
    return
  }
  if (!form.value.tableName) {
    notifyError('请选择核对表')
    return
  }
  const payload = payloadOf()
  if (!payload.keyColumns.length) {
    notifyError('组合键不能为空')
    return
  }
  // 按「分片方式」做前置校验：让用户在点之前就知道缺什么，而不是等后端 400
  const mode = form.value.rangeMode ?? 'KEY'
  const shards = form.value.shards ?? 1
  const rangeColumn = (form.value.rangeColumn ?? '').trim()
  const start = (form.value.rangeStart ?? '').trim()
  const end = (form.value.rangeEnd ?? '').trim()
  if (shards > 1 && !rangeColumn) {
    notifyError('多分片核对必须填写范围列（如 id）：平台要用它把表切成互不重叠的区间；'
      + '只想整表比对就把分片数改成 1')
    return
  }
  if (mode === 'TIME' && rangeColumn && (!start || !end)) {
    notifyError('时间区间分片必须同时填写起止，且用 ISO 格式（如 2026-01-01T00:00:00）')
    return
  }
  if (mode === 'KEY' && !!start !== !!end) {
    notifyError('主键区间要么起止都填，要么都留空（留空时平台按两侧极值自动推导）；只填一个会被忽略')
    return
  }
  busy.value = true
  try {
    const created = await createReconcile(props.task.id, payload)
    current.value = created
    const started = await startReconcile(created.id)
    current.value = started
    await loadDiffs()
    await load()
    emit('changed')
    if (started.status === 'SUCCEEDED') {
      notifySuccess(started.truncated ? '核对完成，但已达扫描上限（未完整核对）' : '核对完成：未发现差异')
    } else if (started.status === 'DIFF_FOUND') {
      notifyError(`发现差异：缺失 ${started.missingKeys}，多余 ${started.extraKeys}，字段 ${started.fieldDiffs}`)
    } else if (started.status === 'PENDING' || started.status === 'RUNNING') {
      // 中间态用中性提示：这里弹红色会让用户以为失败了（现场反馈 2026-12-04）
      notifyInfo(started.message ?? '核对已开始执行，完成后结果会自动刷新')
    } else {
      notifyError(started.message ?? '核对未通过')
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
    current.value = await getReconcile(current.value.id)
    await loadDiffs()
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busy.value = false
  }
}

/**
 * 核对进度自动刷新（V0.4）。
 *
 * <p>与补数同理：核对在平台进程内执行，进度与差异数在服务端立即可知。
 * 只在弹窗可见且作业非终态（PENDING/RUNNING）时轮询；终态立即停，
 * 避免"结果一直在变"的错觉——核对结果是一份证据快照。
 *
 * <p>刷新期间不置 busy：用户必须还能点「取消」。
 */
const reconcileActive = computed(
  () => current.value?.status === 'PENDING' || current.value?.status === 'RUNNING',
)

async function pollProgress(): Promise<void> {
  if (!current.value) return
  const job = await getReconcile(current.value.id)
  current.value = job
  // 浮层里的差异数是核对过程中最有用的读数：只刷列表、不刷差异会让人以为"还没差异"
  await Promise.all([loadDiffs(), loadSchemaDiffs()])
  if (!reconcileActive.value) {
    emit('changed')
  }
}

const { lastRunAt: progressUpdatedAt } = useAutoRefresh({
  intervalMs: 3000,
  enabled: computed(() => visible.value && reconcileActive.value),
  run: () => pollProgress(),
  storageKey: 'dataark.auto.reconcile',
})

async function onSelect(job: ReconcileJob) {
  current.value = job
  activeKind.value = ''
  await Promise.all([loadDiffs(), loadSchemaDiffs()])
}

/**
 * B21 断点续跑：只重跑没成功的分片。
 *
 * <p>和大表核对配合使用：500 万行切成 10 片跑到第 9 片失败时，
 * 不需要从第一片重来 —— 已查过的片连同差异样本都保留。
 */
async function onRetry() {
  if (!current.value) {
    return
  }
  busy.value = true
  try {
    const job = await retryReconcile(current.value.id)
    notifySuccess('已开始续跑未完成的分片')
    await load()
    await onSelect(job)
  } catch (error) {
    notifyError(errorMessage(error, '续跑失败'))
  } finally {
    busy.value = false
  }
}

/**
 * B20：按差异键发起补数。
 *
 * <p>刻意不做「悄悄地补」：结果 message 原样展示，让用户看到覆盖范围与未修复项。
 */
async function onBackfillDiffs() {
  if (!props.task || !current.value) {
    return
  }
  busy.value = true
  linkNote.value = ''
  try {
    const job = await createBackfillFromReconcile(props.task.id, current.value.id)
    // 说明在 notes（不被执行状态覆盖）；message 可能只是「全部成功：1 片」
    linkNote.value = job.notes || job.message || '已发起补数'
    if (job.status === 'SUCCEEDED') {
      notifySuccess('已按差异键完成补数，请重新核对确认')
    } else {
      notifyError(`补数未全部成功（${job.status}），请查看补数记录`)
    }
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error))
  } finally {
    busy.value = false
  }
}

async function onKindChange(kind: ReconcileKind | '') {
  activeKind.value = kind
  await loadDiffs()
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`数据核对 · ${task?.name ?? ''}`"
    width="min(1000px, 94vw)"
    top="6vh"
    data-test="reconcile-dialog"
  >
    <el-form label-width="96px" class="reconcile-form">
      <!--
        参数区分成三组网格：表/键（各需要一个宽控件）→ 范围（三个输入 + 探测按钮）→ 切分参数。
        原来 6 个 form-item 一路竖排，右半边永远空着，结果区被推到需要滚动的位置。
      -->
      <div class="form-grid form-grid--two">
        <el-form-item label="核对表" required>
          <el-select v-model="form.tableName" data-test="reconcile-table">
            <el-option v-for="item in tableOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <span class="hint">目标列：{{ currentSinkColumns.join('、') || '-' }}</span>
        </el-form-item>
        <el-form-item label="组合键" required>
          <el-input
            v-model="keyColumnsText"
            placeholder="目标列名，多个用逗号分隔，如 id 或 tenant_id,id"
            data-test="reconcile-keys"
          />
          <span class="hint">必须是目标列名，且在下面的比对列里</span>
        </el-form-item>
      </div>

      <el-form-item label="范围（可选）">
        <div class="range-row">
          <el-input
            v-model="form.rangeColumn"
            :placeholder="(form.rangeMode ?? 'KEY') === 'KEY' ? '整数列，如 id' : '时间列，如 create_date'"
            data-test="reconcile-range-column"
          />
          <el-input
            v-model="form.rangeStart"
            :placeholder="(form.rangeMode ?? 'KEY') === 'KEY' ? '起（含），整数' : '起（含），如 2026-01-01T00:00:00'"
            data-test="reconcile-range-start"
          />
          <el-input
            v-model="form.rangeEnd"
            :placeholder="(form.rangeMode ?? 'KEY') === 'KEY' ? '止（不含），整数' : '止（不含），如 2026-02-01T00:00:00'"
            data-test="reconcile-range-end"
          />
          <el-button
            size="small"
            :loading="boundsChecking"
            data-test="reconcile-probe"
            @click="onProbeBounds"
          >探测边界</el-button>
        </div>
        <span class="hint">
          {{ (form.rangeMode ?? 'KEY') === 'KEY'
            ? '整数列，左闭右开；起止都留空时平台按两侧极值自动推导'
            : '时间列用 ISO 格式，左闭右开；时间区间必须显式填起止' }}
        </span>
      </el-form-item>

      <div class="form-grid form-grid--three">
        <el-form-item label="分片方式">
          <el-radio-group v-model="form.rangeMode" data-test="reconcile-range-mode">
            <el-radio-button label="KEY">主键区间</el-radio-button>
            <el-radio-button label="TIME">时间区间</el-radio-button>
          </el-radio-group>
          <span class="hint">多分片时决定按什么切表；单片核对不需要范围</span>
        </el-form-item>
        <el-form-item label="扫描上限">
          <el-input-number v-model="form.maxKeys" :min="1" :max="500000" :step="10000" data-test="reconcile-max-keys" />
          <span class="hint">超过上限会标记「未完整核对」，不会假装通过</span>
        </el-form-item>
        <el-form-item label="分片数">
          <el-input-number v-model="form.shards" :min="1" :max="64" data-test="reconcile-shards" />
          <span class="hint">
            大表按范围列切成 N 片执行，容量 = 分片数 × 扫描上限；片间可续跑。
            <strong v-if="shardsNeedsRange">分片 &gt; 1 时必须填上面的「范围列」。</strong>
          </span>
        </el-form-item>
      </div>
    </el-form>

    <div class="actions">
      <el-button type="primary" :loading="busy" data-test="reconcile-create" @click="onCreateAndRun">
        创建并核对
      </el-button>
      <el-button :loading="loading" data-test="reconcile-refresh" @click="load">刷新列表</el-button>
      <span v-if="jobs.length" class="hint inline">历史核对记录 {{ jobs.length }} 次</span>
    </div>

    <div v-if="current" class="result" data-test="reconcile-result">
      <div class="result-head">
        <el-tag :type="RECONCILE_STATUS_TAG[current.status]" size="small" data-test="reconcile-status">
          {{ RECONCILE_STATUS_LABEL[current.status] }}
        </el-tag>
        <span class="result-text">{{ diffSummary?.rows }} · {{ diffSummary?.keys }}</span>
        <el-tag v-if="current.truncated" type="warning" size="small" data-test="reconcile-truncated">
          未完整核对（已达扫描上限）
        </el-tag>
        <el-tag v-if="current.shardCount > 1" type="info" size="small" data-test="reconcile-shards-tag">
          分片 {{ current.shardCount }} 片
        </el-tag>
        <!-- P4：结论依据的口径。etlEnabled 才显示规则版本；改过配置就必须说清"这是旧口径的结论" -->
        <el-tag
          v-if="current.etlEnabled"
          type="info"
          size="small"
          effect="plain"
          data-test="reconcile-etl-rules"
        >
          ETL 规则 v{{ current.etlRulesVersion }}
        </el-tag>
        <el-tag
          v-if="current.rulesChanged"
          type="warning"
          size="small"
          effect="plain"
          data-test="reconcile-rules-changed"
        >
          口径已变更（本结论依据旧版本）
        </el-tag>
        <!-- B21：分片核对失败后可以续跑，只补做没成功的片 -->
        <el-button
          v-if="current.status === 'FAILED' && current.shardCount > 1"
          type="primary"
          size="small"
          :loading="busy"
          data-test="reconcile-retry"
          @click="onRetry"
        >
          续跑失败分片
        </el-button>
        <el-button link type="primary" :loading="busy" data-test="reconcile-result-refresh" @click="onRefresh">
          刷新结果
        </el-button>
        <!-- 进行中时自动跟随；明确写出来，用户才不会反复点「刷新结果」 -->
        <span
          v-if="reconcileActive && progressUpdatedAt"
          class="auto-hint"
          data-test="reconcile-auto-hint"
        >自动刷新中</span>
        <el-tooltip
          :disabled="canBackfill"
          content="只有「缺失键/字段差异」能靠补数修复；多余键请用「修复多余键」，截断的核对也不允许补数"
        >
          <span class="backfill-wrap">
            <el-button
              type="warning"
              size="small"
              :disabled="!canBackfill"
              :loading="busy"
              data-test="reconcile-backfill"
              @click="onBackfillDiffs"
            >
              按差异键补数
            </el-button>
          </span>
        </el-tooltip>
        <!-- B29：多余键只能删，所以单独一个入口，并标明是删除操作 -->
        <el-tooltip
          :disabled="canRepairExtraKeys"
          content="只有「已完成、未截断、且确实有多余键」的核对可以发起修复；删除不可自动回滚"
        >
          <span class="backfill-wrap">
            <el-button
              type="danger"
              size="small"
              plain
              :disabled="!canRepairExtraKeys"
              :loading="busy"
              data-test="reconcile-repair"
              @click="openRepair"
            >
              修复多余键（删除）
            </el-button>
          </span>
        </el-tooltip>
      </div>

      <el-alert
        v-if="current.message"
        class="result-message"
        :type="current.status === 'SUCCEEDED' && !current.truncated ? 'success' : 'warning'"
        :closable="false"
        :title="current.message"
        data-test="reconcile-message"
      />

      <!--
        四类差异做成同高的计数卡：缺失键 / 多余键 / 字段差异 / 合计。
        之前是三块只有数字的浅色块，合计值（摘要里的 total）算了却没显示，
        用户得自己把三数加起来才知道这次核对严不严重。
      -->
      <div class="counts">
        <div class="diff-card" :class="{ 'is-bad': current.missingKeys > 0 }">
          <span class="diff-card__label">缺失键</span>
          <span class="diff-card__value" data-test="count-missing">{{ current.missingKeys }}</span>
        </div>
        <div class="diff-card" :class="{ 'is-bad': current.extraKeys > 0 }">
          <span class="diff-card__label">多余键</span>
          <span class="diff-card__value" data-test="count-extra">{{ current.extraKeys }}</span>
        </div>
        <div class="diff-card" :class="{ 'is-bad': current.fieldDiffs > 0 }">
          <span class="diff-card__label">字段差异</span>
          <span class="diff-card__value" data-test="count-field">{{ current.fieldDiffs }}</span>
        </div>
        <div class="diff-card diff-card--total">
          <span class="diff-card__label">合计</span>
          <span class="diff-card__value">{{ diffSummary?.total ?? 0 }}</span>
        </div>
      </div>

      <el-alert
        v-if="linkNote"
        class="link-note"
        type="info"
        :closable="false"
        show-icon
        :title="linkNote"
        data-test="reconcile-link-note"
      />

      <!-- B22：表结构差异。单独一块，因为「结构不对」和「数据不对」要改的地方完全不同 -->
      <div v-if="!current.schemaChecked" class="schema-block" data-test="reconcile-schema-unchecked">
        <el-alert
          type="info"
          :closable="false"
          show-icon
          title="未做表结构检查"
          description="读不到源或目标的表结构（权限/网络/表不存在），本次结论只覆盖数据；列类型与精度差异未验证。"
        />
      </div>
      <div v-else-if="schemaDiffs.length" class="schema-block" data-test="reconcile-schema-diffs">
        <div class="subpanel">
          <div class="subpanel__head">
            <span class="subpanel__title">表结构差异</span>
            <span class="da-count">{{ schemaDiffs.length }}</span>
            <el-tag v-if="current.schemaErrors" type="danger" size="small" effect="plain">
              {{ current.schemaErrors }} 项不兼容
            </el-tag>
            <el-tag v-if="current.schemaWarnings" type="warning" size="small" effect="plain">
              {{ current.schemaWarnings }} 项容量收窄
            </el-tag>
            <span class="da-grow" />
            <span class="subpanel__hint">结构问题与数据差异要改的地方不同，分开展示</span>
          </div>
          <el-table :data="schemaDiffs" size="small" max-height="200" class="subpanel__table" data-test="reconcile-schema-table">
            <el-table-column label="级别" width="90">
              <template #default="{ row }">
                <el-tag :type="row.severity === 'ERROR' ? 'danger' : 'warning'" size="small" effect="plain">
                  {{ row.severity === 'ERROR' ? '不兼容' : '收窄' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="columnName" label="列" width="140" />
            <el-table-column label="源类型" min-width="130">
              <template #default="{ row }"><span class="mono">{{ row.sourceType || '—' }}</span></template>
            </el-table-column>
            <el-table-column label="目标类型" min-width="130">
              <template #default="{ row }"><span class="mono">{{ row.sinkType || '—' }}</span></template>
            </el-table-column>
            <el-table-column prop="message" label="说明" min-width="260" show-overflow-tooltip />
          </el-table>
        </div>
      </div>

      <!-- 差异明细：筛选、导出与计数都在同一个表头里，避免"筛选器在上面、表在下面"两处找 -->
      <div class="subpanel diff-panel">
        <div class="subpanel__head">
          <span class="subpanel__title">差异样本</span>
          <span class="da-count">{{ diffs.length }}</span>
          <el-radio-group
            :model-value="activeKind"
            class="kind-filter"
            data-test="reconcile-kind"
            @update:model-value="onKindChange"
          >
            <el-radio-button label="">全部</el-radio-button>
            <el-radio-button label="MISSING">缺失键</el-radio-button>
            <el-radio-button label="EXTRA">多余键</el-radio-button>
            <el-radio-button label="FIELD">字段差异</el-radio-button>
          </el-radio-group>
          <span class="subpanel__hint">样本最多 {{ current.sampleLimit }} 条；计数是完整统计</span>
          <span class="da-grow" />
          <el-button
            size="small"
            :loading="exporting"
            data-test="reconcile-export-extra"
            @click="onExportExtraCsv"
          >导出多余键 CSV</el-button>
        </div>

        <el-table :data="diffs" size="small" max-height="260" class="subpanel__table" data-test="reconcile-diffs">
          <el-table-column label="类型" width="200">
            <template #default="{ row }">
              {{ RECONCILE_KIND_LABEL[row.kind as keyof typeof RECONCILE_KIND_LABEL] }}
            </template>
          </el-table-column>
          <el-table-column label="键" width="200">
            <template #default="{ row }"><span class="mono">{{ row.keyValue }}</span></template>
          </el-table-column>
          <el-table-column label="列" width="130">
            <template #default="{ row }">{{ row.columnName || '-' }}</template>
          </el-table-column>
          <el-table-column label="源端" min-width="140">
            <template #default="{ row }"><span class="mono">{{ row.sourceValue ?? '-' }}</span></template>
          </el-table-column>
          <el-table-column label="目标端" min-width="140">
            <template #default="{ row }"><span class="mono">{{ row.sinkValue ?? '-' }}</span></template>
          </el-table-column>
        </el-table>
      </div>

      <!-- 历史核对：同一张表可能核过很多次，按时间倒序保留证据 -->
      <div class="subpanel history">
        <div class="subpanel__head">
          <span class="subpanel__title">历史核对</span>
          <span class="da-count">{{ jobs.length }}</span>
          <span class="da-grow" />
          <span class="subpanel__hint">点「查看」切回那一次的结果快照</span>
        </div>
        <el-table :data="jobs" size="small" max-height="160" class="subpanel__table" data-test="reconcile-history">
          <el-table-column label="时间" width="180">
            <template #default="{ row }">
              <span class="mono">{{ new Date(row.createdAt).toLocaleString() }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }">{{ RECONCILE_STATUS_LABEL[row.status as keyof typeof RECONCILE_STATUS_LABEL] }}</template>
          </el-table-column>
          <el-table-column label="缺失/多余/字段" width="160">
            <template #default="{ row }">
              <span class="da-num">{{ row.missingKeys }} / {{ row.extraKeys }} / {{ row.fieldDiffs }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="onSelect(row)">查看</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>

    <!-- B29：修复弹窗（appends to body，因此放在 el-dialog 内部也只在触发时渲染） -->
    <ExtraKeyRepairDialog
      v-if="current"
      v-model="repairVisible"
      :task-id="current.taskId"
      :reconcile-job-id="current.id"
      :extra-keys="current.extraKeys"
      @done="onRepairDone"
    />
  </el-dialog>
</template>

<style scoped>
/*
 * 参数网格：短控件按列排（比竖排省一半高度），宽控件跨满整行。
 * 用 auto-fit + minmax 让窄屏自动降列，不必再写媒体查询。
 */
.form-grid {
  display: grid;
  gap: 0 var(--da-space-4);
}

.form-grid--two {
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
}

.form-grid--three {
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
}

.reconcile-form :deep(.el-form-item) {
  margin-bottom: var(--da-space-3);
}

.reconcile-form :deep(.el-select),
.reconcile-form :deep(.el-input) {
  width: 100%;
}

/*
 * 提示统一另起一行放在控件下方。
 * 之前是 `margin-left: 12px` 跟在同一行：三个输入 + 一个按钮的那行里，
 * 提示被挤到换行后仍然带着左缩进，看起来像从属上一个控件的一半句子。
 */
.hint {
  flex-basis: 100%;
  margin-top: 3px;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.hint.inline {
  flex-basis: auto;
  margin-top: 0;
}

.range-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  width: 100%;
  flex-wrap: wrap;
}

.range-row :deep(.el-input) {
  flex: 1 1 160px;
  min-width: 0;
}

.actions {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin: 0 0 var(--da-space-3);
}

.result-head {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
  flex-wrap: wrap;
}

.result-text {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
  font-variant-numeric: tabular-nums;
}

.result-message {
  margin-bottom: var(--da-space-2);
}

/*
 * 计数卡：四格等宽，左侧一条语义色刻度（有差异才点亮）。
 * 原来是三块浅灰底 + 20px 数字，读数没问题但没有"哪个是坏的"这一层信息，
 * 也看不到合计——用户得自己把三个数加起来。
 */
.counts {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
}

.diff-card {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--da-space-2) var(--da-space-3) var(--da-space-2) 15px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface);
  overflow: hidden;
}

.diff-card::before {
  content: '';
  position: absolute;
  left: 0;
  top: 8px;
  bottom: 8px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--da-border-strong);
}

/* 只有真出现差异的那一格才点危险色刻度：四格全红等于没重点 */
.diff-card.is-bad {
  border-color: var(--da-border-strong);
}

.diff-card.is-bad::before {
  background: var(--da-danger);
}

.diff-card--total {
  background: var(--da-surface-2);
}

.diff-card__label {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.diff-card__value {
  font-size: var(--da-font-xl);
  font-weight: var(--da-weight-semibold);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
  color: var(--da-text-strong);
}

.diff-card.is-bad .diff-card__value {
  color: var(--da-danger);
}

.link-note {
  margin-bottom: var(--da-space-2);
}

.backfill-wrap {
  display: inline-flex;
}

.schema-block {
  margin: var(--da-space-2) 0;
}

/* ── 子面板（结构差异 / 差异样本 / 历史核对共用一套壳） ───────────── */
.subpanel {
  margin-top: var(--da-space-2);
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
  white-space: nowrap;
}

.subpanel__hint {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

/* 子面板里的表格不再自带外框，否则边框会叠成双线 */
.subpanel__table.subpanel__table {
  border: none;
}

/*
 * 分段控件放在 surface-2 的表头上会糊成一片（两者同色）：
 * 把控件自身的底提到 surface，边框才看得见"这是一组可点的过滤"。
 */
.kind-filter.kind-filter {
  margin-bottom: 0;
  background: var(--da-surface);
}

/* 差异样本紧跟结构差异（或统计卡），上间距由前一块自己给，避免一屏两段 8px 叠成 16px */
.diff-panel {
  margin-top: var(--da-space-2);
}

/* 历史核对是"另一件事"（往回看），比上面两个面板多留一档间距 */
.history {
  margin-top: var(--da-space-3);
}

.mono {
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
}
</style>
