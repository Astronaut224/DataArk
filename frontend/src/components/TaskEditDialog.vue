<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { checkSchema, createTask, listServerIds, updateTask, validateDraft } from '@/api/task'
import { listTables, readTableSchema } from '@/api/metadata'
import type { DataSource } from '@/types/datasource'
import type {
  ColumnMapping,
  SchemaCheckReport,
  TableRouteSpec,
  ServerIdAssignment,
  SyncTask,
  TaskPayload,
  TaskPrefill,
} from '@/types/task'
import { SCHEMA_CHANGE_OPTIONS } from '@/types/task'
import { errorMessage, notifyError, notifySuccess, notifyWarning } from '@/utils/feedback'

const props = defineProps<{
  modelValue: boolean
  task: SyncTask | null
  datasources: DataSource[]
  /** B27：从 Kettle 迁移草稿预填（新建时生效；编辑时忽略） */
  prefill?: TaskPrefill | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: []
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const isEdit = computed(() => props.task !== null)
const mysqlSources = computed(() => props.datasources.filter((item) => item.type === 'MYSQL'))
const dorisSinks = computed(() => props.datasources.filter((item) => item.type === 'DORIS'))
const sinkData = computed(() => props.datasources.find((item) => item.id === form.sinkDatasourceId) ?? null)

const form = reactive({
  name: '',
  description: '',
  sourceDatasourceId: '',
  sinkDatasourceId: '',
  parallelism: 1,
  schemaChangeBehavior: 'lenient',
  // 行内 enabled 是**纯 UI 字段**（是否同步该列），提交前剥掉，不进 payload
  tables: [] as EditableRoute[],
  serverId: '',
  sequenceColumn: '',
  partialColumnUpdate: false,
  sharedTableWriteAcknowledged: false,
})

/** 可勾选的列映射：enabled=false 表示"这一列不同步"。 */
interface EditableColumn extends ColumnMapping {
  enabled: boolean
}

/** 编辑态的一行表映射（比 payload 多一个 enabled）。 */
interface EditableRoute {
  sourceTable: string
  sinkTable: string
  columns: EditableColumn[]
}

/** 目标表的 Key 模型（UNIQUE / DUPLICATE / AGGREGATE）；null 表示还没读到或读失败。 */
const sinkKeyModels = ref<Record<string, string | null>>({})

/** 某表已选列数 / 总列数。 */
function selectedCount(table: EditableRoute): number {
  return table.columns.filter((column) => column.enabled !== false).length
}

/**
 * 是否有表一列都没选。
 *
 * 「全不选」在协议上等价于"全列直通"，但那是反直觉的边界：
 * 用户把勾全去掉，心里想的多半是"先清空再挑"，如果因此变成同步全表，会静默扩大同步范围。
 * 所以界面上直接禁止保存，让人明确二选一：要么勾几列，要么用整体「全列直通」配置。
 */
const fullyUnselectedTables = computed(() =>
  form.tables.filter((table) => table.columns.length > 0 && selectedCount(table) === 0),
)

const hasEmptySelection = computed(() => fullyUnselectedTables.value.length > 0)

/** 是否存在"只同步部分列"的表（0 < 已选 < 总列数）。 */
const hasSubset = computed(() => form.tables.some((table) => {
  const total = table.columns.length
  const chosen = selectedCount(table)
  return total > 0 && chosen > 0 && chosen < total
}))

/** 子集表里不满足 UNIQUE KEY 的（Doris 只支持唯一键 merge-on-write 表做部分列更新）。 */
const blockedSinkModels = computed(() =>
  form.tables
    .filter((table) => {
      const total = table.columns.length
      const chosen = selectedCount(table)
      return total > 0 && chosen > 0 && chosen < total
    })
    .map((table) => ({
      table: table.sinkTable,
      model: sinkKeyModels.value[table.sinkTable] ?? null,
    }))
    .filter((item) => item.model !== 'UNIQUE'))

/** 多表任务无法用单一 columns 头表达，界面上直接禁用（否则用户开了也会被后端拒）。 */
const partialUpdateMultiTable = computed(() => form.tables.length > 1)

const partialUpdateDisabled = computed(
  () => blockedSinkModels.value.length > 0 || partialUpdateMultiTable.value,
)

const sourceTableOptions = ref<string[]>([])
const serverIdAssignments = ref<ServerIdAssignment[]>([])
const loadingTables = ref(false)
const loadingSchema = ref<string | null>(null)
const validating = ref(false)
const saving = ref(false)
const problems = ref<string[]>([])
/** 不阻断保存的风险提示（同表部分列写入重叠等），来自校验/保存响应 */
const warnings = ref<string[]>([])
/** 保存被"同表写入重叠"挡住时，把冲突清单留在界面上（勾选确认后可直接重试） */
const conflictHints = ref<string[]>([])
/** B27：迁移草稿带来的注意事项（预填时展示，提醒用户仍需核对） */
const prefillNotes = computed(() =>
  props.task ? [] : props.prefill?.notes ?? [],
)
const yamlPreview = ref('')
const validated = ref<boolean | null>(null)
/**
 * 初始化标记：编辑已有任务时 reset() 会写入 sourceDatasourceId，
 * 若不做标记，会被「数据源变更 → 清空已选表」的 watcher 误判成用户切换数据源，
 * 导致刚回填的表与字段映射被清空（真实 bug，已由浏览器实测发现）。
 */
const initializing = ref(false)

/** 编辑：用任务自身的表；新建：用迁移草稿预填的表（可能为空）。 */
function prefillTables(task: SyncTask | null): TableRouteSpec[] {
  if (task) {
    return task.tables ?? []
  }
  return props.prefill?.tables ?? []
}

function reset() {
  initializing.value = true
  const task = props.task
  const prefill = task ? null : props.prefill ?? null
  form.name = task?.name ?? prefill?.name ?? ''
  form.description = task?.description ?? ''
  form.sourceDatasourceId = task?.source?.id ?? prefill?.sourceDatasourceId ?? ''
  form.sinkDatasourceId = task?.sink?.id ?? prefill?.sinkDatasourceId ?? ''
  form.parallelism = task?.parallelism ?? 1
  form.schemaChangeBehavior = task?.schemaChangeBehavior ?? 'lenient'
  form.serverId = task?.serverId ?? ''
  form.sequenceColumn = task?.sequenceColumn ?? ''
  form.partialColumnUpdate = task?.partialColumnUpdate ?? false
  form.sharedTableWriteAcknowledged = task?.sharedTableWriteAcknowledged ?? false
  sinkKeyModels.value = {}
  form.tables = (prefillTables(task))
    .map((table) => ({
    sourceTable: table.sourceTable,
    sinkTable: table.sinkTable,
    columns: (table.columns ?? []).map((column) => ({
      sourceColumn: column.sourceColumn,
      sinkColumn: column.sinkColumn,
      enabled: true,
    })),
  }))
  void loadSinkKeyModels()
  problems.value = []
  warnings.value = []
  conflictHints.value = []
  yamlPreview.value = ''
  validated.value = null
  sourceTableOptions.value = form.tables.map((table) => table.sourceTable)
  void nextTick(() => {
    initializing.value = false
  })
}

watch(visible, (open) => {
  if (open) {
    reset()
    if (form.sourceDatasourceId) {
      void loadTableOptions()
    }
    void loadServerIds()
  }
})

/** 源数据源变化：清空已选表，重新拉表清单（库名由后端从数据源配置取，前端不传库）。 */
watch(
  () => form.sinkDatasourceId,
  async (id, previous) => {
    if (initializing.value || !visible.value || id === previous) {
      return
    }
    sinkKeyModels.value = {}
    await loadSinkKeyModels()
  },
)

watch(
  () => form.sourceDatasourceId,
  async (id, previous) => {
    if (initializing.value || !visible.value || id === previous) {
      return
    }
    form.tables = []
    problems.value = []
    yamlPreview.value = ''
    validated.value = null
    if (id) {
      await loadTableOptions()
    } else {
      sourceTableOptions.value = []
    }
  },
)

async function loadServerIds() {
  try {
    serverIdAssignments.value = await listServerIds()
  } catch {
    serverIdAssignments.value = []
  }
}

async function loadTableOptions() {
  loadingTables.value = true
  try {
    const tables = await listTables(form.sourceDatasourceId)
    sourceTableOptions.value = tables.map((table) => qualify(form.sourceDatasourceId, table.name))
  } catch (error) {
    sourceTableOptions.value = []
    notifyError(errorMessage(error))
  } finally {
    loadingTables.value = false
  }
}

function qualify(datasourceId: string, tableName: string): string {
  const database = props.datasources.find((item) => item.id === datasourceId)?.database
  return database ? `${database}.${tableName}` : tableName
}

function tableNameOf(qualified: string): string {
  return qualified.includes('.') ? qualified.slice(qualified.indexOf('.') + 1) : qualified
}

/** 选中表变化：为新表按真实结构预填字段映射（默认同名），保证“看到的就是真实列”。 */
async function onTablesChange(selected: string[]) {
  const existing = new Map(form.tables.map((table) => [table.sourceTable, table]))
  const next: EditableRoute[] = []
  for (const sourceTable of selected) {
    const kept = existing.get(sourceTable)
    if (kept) {
      next.push(kept)
      continue
    }
    const sinkDatabase = sinkData.value?.database
    const route: EditableRoute = {
      sourceTable,
      sinkTable: sinkDatabase ? `${sinkDatabase}.${tableNameOf(sourceTable)}` : tableNameOf(sourceTable),
      columns: [],
    }
    next.push(route)
    await loadColumns(route)
  }
  form.tables = next
  // 选表后才有目标表可读：Key 模型决定"部分列更新"开关是否可用
  await loadSinkKeyModels()
}

async function loadColumns(route: EditableRoute) {
  loadingSchema.value = route.sourceTable
  try {
    const schema = await readTableSchema(form.sourceDatasourceId, tableNameOf(route.sourceTable))
    route.columns = schema.columns.map((column) => ({
      sourceColumn: column.name,
      sinkColumn: column.name,
      enabled: true,
    }))
  } catch (error) {
    notifyError(`${route.sourceTable} 读取结构失败：${errorMessage(error)}`)
  } finally {
    loadingSchema.value = null
  }
}

/** 读目标表 Key 模型：决定"只同步部分列"是否可行（仅 UNIQUE KEY 支持部分列更新）。 */
async function loadSinkKeyModels(): Promise<void> {
  for (const table of form.tables) {
    if (sinkKeyModels.value[table.sinkTable] !== undefined) {
      continue
    }
    try {
      const schema = await readTableSchema(form.sinkDatasourceId, tableNameOf(table.sinkTable))
      sinkKeyModels.value = {
        ...sinkKeyModels.value,
        [table.sinkTable]: schema.keyModel?.type ?? null,
      }
    } catch {
      // 读不到目标结构时保持 unknown：界面会提示"无法确认"，提交时后端还会再判一次
      sinkKeyModels.value = { ...sinkKeyModels.value, [table.sinkTable]: null }
    }
  }
}

function selectAllColumns(table: EditableRoute, enabled: boolean): void {
  for (const column of table.columns) {
    column.enabled = enabled
  }
}

/** 保存前的界面级校验：全不选直接挡住，不把歧义提交给后端。 */
function guardEmptySelection(): boolean {
  if (!hasEmptySelection.value) {
    return true
  }
  notifyError(
    `${fullyUnselectedTables.value.map((table) => table.sourceTable).join('、')} 没有勾选任何列；`
      + '请勾选要同步的列（一列都不勾会等于同步全部列）',
  )
  return false
}

function buildPayload(): TaskPayload {
  const sinkDatabase = sinkData.value?.database
  return {
    name: form.name.trim(),
    description: form.description.trim() || undefined,
    sourceDatasourceId: form.sourceDatasourceId,
    sinkDatasourceId: form.sinkDatasourceId,
    parallelism: form.parallelism,
    schemaChangeBehavior: form.schemaChangeBehavior,
    serverId: form.serverId.trim() || undefined,
    sequenceColumn: form.sequenceColumn.trim() || undefined,
    tables: form.tables.map((table) => ({
      sourceTable: table.sourceTable,
      sinkTable: sinkDatabase
        ? `${sinkDatabase}.${tableNameOf(table.sinkTable)}`
        : table.sinkTable,
      // 只提交勾选的列。一列都没勾的情况已被 guardEmptySelection 挡住，
      // 所以这里不会再产生"空列数组 = 全列直通"的歧义。
      columns: table.columns
        .filter((column) => column.enabled !== false)
        .map((column) => ({ sourceColumn: column.sourceColumn, sinkColumn: column.sinkColumn })),
    })),
    partialColumnUpdate: hasSubset.value ? form.partialColumnUpdate : false,
    sharedTableWriteAcknowledged: form.sharedTableWriteAcknowledged,
  }
}

// ---------------------------------------------------------------- 结构体检（源表 ↔ 目标表）

const schemaReports = ref<SchemaCheckReport[]>([])
const schemaChecking = ref(false)

const schemaIssues = computed(() =>
  schemaReports.value.flatMap((report) =>
    report.issues.map((issue) => ({ ...issue, table: report.sourceTable })),
  ),
)
const schemaErrorCount = computed(
  () => schemaIssues.value.filter((issue) => issue.severity === 'ERROR').length,
)
const schemaWarnCount = computed(
  () => schemaIssues.value.filter((issue) => issue.severity === 'WARN').length,
)

/**
 * 结构体检：把「目标表少列/窄列/不是 UNIQUE KEY/Key 列对不上/源表无主键」提前到建任务时暴露。
 *
 * <p>目标表是人工预建的，这类问题不检查就会变成"提交后作业报错"或更糟的"静默丢数"。
 */
async function onCheckSchema(): Promise<void> {
  if (!form.sourceDatasourceId || !form.sinkDatasourceId) {
    notifyError('请先选择源与目标数据源')
    return
  }
  if (form.tables.length === 0) {
    notifyError('请先选择要同步的表')
    return
  }
  schemaChecking.value = true
  try {
    schemaReports.value = await checkSchema({
      sourceDatasourceId: form.sourceDatasourceId,
      sinkDatasourceId: form.sinkDatasourceId,
      tables: form.tables.map((table) => ({
        sourceTable: table.sourceTable,
        sinkTable: sinkData.value?.database
          ? `${sinkData.value.database}.${tableNameOf(table.sinkTable)}`
          : table.sinkTable,
        columns: table.columns
          .filter((column) => column.enabled !== false)
          .map((column) => ({ sourceColumn: column.sourceColumn, sinkColumn: column.sinkColumn })),
      })),
    })
    if (schemaErrorCount.value > 0) {
      notifyError(`发现 ${schemaErrorCount.value} 个会阻断同步的结构问题`)
    } else if (schemaWarnCount.value > 0) {
      notifyWarning(`结构可用，但有 ${schemaWarnCount.value} 条提醒`)
    } else {
      notifySuccess('源表与目标表结构兼容')
    }
  } catch (error) {
    notifyError(errorMessage(error, '结构体检失败'))
  } finally {
    schemaChecking.value = false
  }
}

async function onValidate() {
  if (!guardEmptySelection()) {
    return
  }
  validating.value = true
  problems.value = []
  warnings.value = []
  conflictHints.value = []
  yamlPreview.value = ''
  validated.value = null
  try {
    const result = await validateDraft(buildPayload())
    validated.value = result.valid
    problems.value = result.problems ?? []
    warnings.value = result.warnings ?? []
    conflictHints.value = (result.problems ?? []).filter((item) => item.includes('同表写入重叠'))
    yamlPreview.value = result.yamlPreview ?? ''
  } catch (error) {
    validated.value = false
    problems.value = [errorMessage(error)]
  } finally {
    validating.value = false
  }
}

async function onSave() {
  if (!form.name.trim()) {
    notifyError('请填写任务名称')
    return
  }
  if (!form.sourceDatasourceId || !form.sinkDatasourceId) {
    notifyError('请选择源与目标数据源')
    return
  }
  if (form.tables.length === 0) {
    notifyError('请至少选择一张表')
    return
  }
  if (!guardEmptySelection()) {
    return
  }
  saving.value = true
  try {
    const payload = buildPayload()
    const saved = isEdit.value && props.task
      ? await updateTask(props.task.id, payload)
      : await createTask(payload)
    const conflictWarnings = saved.warnings ?? []
    if (conflictWarnings.length > 0) {
      // 不用"成功"盖掉风险：先提示成功的动作，再把冲突逐条说清楚
      notifyWarning(`任务已保存，但有 ${conflictWarnings.length} 条写入冲突提示：`
        + conflictWarnings.join('；'))
    } else if (isEdit.value && props.task) {
      notifySuccess('已保存新版本')
    } else {
      notifySuccess('任务已创建')
    }
    emit('saved')
    visible.value = false
  } catch (error) {
    const text = errorMessage(error)
    // 保存被重叠检测挡住时，把冲突留在面板上（用户勾选确认后可直接重试，不用再试校验一次）
    conflictHints.value = text.includes('同表写入重叠') ? [text] : []
    notifyError(text)
  } finally {
    saving.value = false
  }
}

const columnCount = computed(() =>
  form.tables.reduce((total, table) => total + (table.columns?.length ?? 0), 0),
)
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="isEdit ? `编辑任务 · ${task?.name}` : '新建同步任务'"
    width="min(900px, 94vw)"
    top="6vh"
    data-test="task-dialog"
    destroy-on-close
  >
    <el-alert
      v-if="prefillNotes.length"
      class="prefill-notes"
      type="info"
      :closable="false"
      show-icon
      data-test="task-prefill-notes"
      title="这是从 Kettle 迁移草稿预填的：请核对数据源与表映射后再保存"
    >
      <ul class="prefill-list">
        <li v-for="(note, index) in prefillNotes" :key="index">{{ note }}</li>
      </ul>
    </el-alert>

    <el-form label-width="110px" class="task-form">
      <el-form-item label="任务名称" required>
        <el-input v-model="form.name" maxlength="100" placeholder="例如：订单表同步" data-test="task-name" />
      </el-form-item>
      <el-form-item label="描述">
        <el-input v-model="form.description" maxlength="500" placeholder="可选" />
      </el-form-item>
      <el-form-item label="源数据源" required>
        <el-select v-model="form.sourceDatasourceId" placeholder="选择 MySQL 数据源" data-test="task-source">
          <el-option v-for="item in mysqlSources" :key="item.id" :label="`${item.name}（${item.database ?? '未配置库'}）`" :value="item.id" />
        </el-select>
        <span class="hint">只列出 MYSQL 类型；库名取数据源配置，任务里不能再改库</span>
      </el-form-item>
      <el-form-item label="目标数据源" required>
        <el-select v-model="form.sinkDatasourceId" placeholder="选择 Doris 数据源" data-test="task-sink">
          <el-option v-for="item in dorisSinks" :key="item.id" :label="`${item.name}（${item.database ?? '未配置库'}）`" :value="item.id" />
        </el-select>
        <span class="hint">只列出 DORIS 类型</span>
      </el-form-item>
      <el-form-item label="同步表" required>
        <el-select
          :model-value="form.tables.map((table) => table.sourceTable)"
          multiple
          filterable
          :loading="loadingTables"
          :disabled="!form.sourceDatasourceId"
          placeholder="选择要同步的表"
          data-test="task-tables"
          @update:model-value="onTablesChange"
        >
          <el-option v-for="table in sourceTableOptions" :key="table" :label="table" :value="table" />
        </el-select>
        <span class="hint">已选 {{ form.tables.length }} 张表、{{ columnCount }} 个字段</span>
      </el-form-item>
      <el-form-item label="并行度">
        <el-input-number v-model="form.parallelism" :min="1" :max="128" />
      </el-form-item>
      <el-form-item label="server-id">
        <el-input
          v-model="form.serverId"
          placeholder="留空自动分配，例如 5400-5404"
          style="width: 260px"
          data-test="task-server-id"
        />
        <span class="hint">
          <!--
            `?.` 不是防御性冗余：组件卸载后仍可能有一次排队的重渲染，此时 setupState 已被销毁，
            直接读 `serverIdAssignments.length` 会抛 TypeError（前端全量用例里 99 条 unhandled rejection 的源头）。
            这里退化成 0，既不隐藏正常值，也不让拆除阶段报错。
          -->
          同一 MySQL 实例内必须唯一；已占用 {{ serverIdAssignments?.length ?? 0 }} 个区间
          <template v-if="isEdit && task?.serverId">，当前 {{ task.serverId }}</template>
        </span>
      </el-form-item>
      <el-form-item label="sequence 列">
        <el-input
          v-model="form.sequenceColumn"
          placeholder="可选，例如 updated_at（必须在上面的目标字段里）"
          style="width: 320px"
          data-test="task-sequence-column"
        />
        <span class="hint">
          不填 = 按到达顺序覆盖：实测迟到的旧值会覆盖新值；填了则 Doris 按该列比较，旧值不覆盖
        </span>
      </el-form-item>
      <el-form-item label="结构变更">
        <el-select v-model="form.schemaChangeBehavior">
          <el-option v-for="option in SCHEMA_CHANGE_OPTIONS" :key="option.value" :label="option.label" :value="option.value" />
        </el-select>
        <span class="hint">{{ SCHEMA_CHANGE_OPTIONS.find((item) => item.value === form.schemaChangeBehavior)?.hint }}</span>
      </el-form-item>
    </el-form>

    <div v-if="form.tables.length" class="mapping" data-test="task-mapping">
      <div class="mapping-title">
        字段映射（勾选要同步的列；至少要勾一列）
      </div>
      <el-collapse>
        <el-collapse-item v-for="table in form.tables" :key="table.sourceTable" :name="table.sourceTable">
          <template #title>
            <span class="mapping-table">{{ table.sourceTable }}</span>
            <span class="mapping-arrow">→</span>
            <span class="mapping-table">{{ table.sinkTable }}</span>
            <span class="mapping-count">{{ table.columns.length }} 列</span>
            <span v-if="loadingSchema === table.sourceTable" class="mapping-loading">读取结构中…</span>
          </template>
          <div class="mapping-toolbar">
            <span class="mapping-selected" data-test="mapping-selected">
              已选 {{ selectedCount(table) }} / {{ table.columns.length }} 列
              <template v-if="selectedCount(table) === 0">
                <span class="empty-selection" data-test="mapping-empty-hint">（不能一列都不勾）</span>
              </template>
            </span>
            <el-button link size="small" :data-test="`mapping-all-${table.sourceTable}`" @click="selectAllColumns(table, true)">
              全选
            </el-button>
            <el-button link size="small" :data-test="`mapping-none-${table.sourceTable}`" @click="selectAllColumns(table, false)">
              全不选
            </el-button>
            <el-tag
              v-if="selectedCount(table) > 0 && selectedCount(table) < table.columns.length"
              type="warning"
              size="small"
            >
              只同步部分列
            </el-tag>
          </div>
          <el-table :data="table.columns" size="small" max-height="240">
            <el-table-column width="56" align="center">
              <template #default="{ row }">
                <el-checkbox v-model="row.enabled" :data-test="`mapping-check-${table.sourceTable}-${row.sourceColumn}`" />
              </template>
            </el-table-column>
            <el-table-column prop="sourceColumn" label="源字段" width="200" />
            <el-table-column label="目标字段" width="240">
              <template #default="{ row }">
                <el-input v-model="row.sinkColumn" size="small" :placeholder="row.sourceColumn" />
              </template>
            </el-table-column>
            <el-table-column label="说明" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.enabled === false" type="info" size="small">跳过</el-tag>
                <el-tag v-else-if="row.sinkColumn && row.sinkColumn !== row.sourceColumn" type="warning" size="small">改名</el-tag>
                <el-tag v-else type="info" size="small">同名</el-tag>
              </template>
            </el-table-column>
          </el-table>
        </el-collapse-item>
      </el-collapse>

      <div v-if="conflictHints.length" class="conflict-ack" data-test="conflict-ack-block">
        <el-checkbox v-model="form.sharedTableWriteAcknowledged" data-test="conflict-ack-checkbox">
          我确认接受同表重叠写入
        </el-checkbox>
        <div class="partial-update-hint">
          勾选后可以保存，但两个任务仍会互相覆盖这些列（后到者赢）；该确认会记入审计，
          便于后续追溯是谁放行的。
        </div>
      </div>

      <div v-if="hasSubset" class="partial-update" data-test="partial-update-block">
        <el-switch v-model="form.partialColumnUpdate" :disabled="partialUpdateDisabled" data-test="partial-update-switch" />
        <span class="partial-update-label">允许部分列更新（sink.properties.partial_columns）</span>
        <div class="partial-update-hint">
          只同步部分列时<strong>必须开启</strong>：否则 Doris 会把未同步的列覆盖成默认值/NULL。
          仅 <code>UNIQUE KEY</code>（merge-on-write）目标表支持。
        </div>
        <div v-if="partialUpdateMultiTable" class="partial-update-blocked" data-test="partial-update-multi">
          当前任务同步 {{ form.tables.length }} 张表：部分列更新只支持单表任务
          （Stream Load 的 columns 头是作业级单一值）。请拆成多个任务。
        </div>
        <div v-if="blockedSinkModels.length" class="partial-update-blocked" data-test="partial-update-blocked">
          以下目标表不是 UNIQUE KEY，无法开启：
          <span v-for="item in blockedSinkModels" :key="item.table" class="blocked-item">
            {{ item.table }}（{{ item.model ?? '未识别 Key 模型' }}）
          </span>
        </div>
      </div>
    </div>

    <div v-if="validated !== null" class="validate-result" data-test="task-validate-result">
      <el-alert
        :type="validated ? 'success' : 'error'"
        :title="validated ? '试校验通过：配置可以生成合法 pipeline' : '试校验未通过'"
        :closable="false"
        show-icon
      />
      <ul v-if="problems.length" class="problems" data-test="task-problems">
        <li v-for="problem in problems" :key="problem">{{ problem }}</li>
      </ul>
      <el-alert
        v-for="warning in warnings"
        :key="warning"
        type="warning"
        :title="warning"
        show-icon
        :closable="false"
        class="conflict-warning"
        data-test="task-warning"
      />
      <pre v-if="yamlPreview" class="yaml" data-test="task-yaml">{{ yamlPreview }}</pre>
    </div>

    <div v-if="schemaReports.length" class="validate-result" data-test="schema-check-result">
      <el-alert
        :type="schemaErrorCount ? 'error' : (schemaWarnCount ? 'warning' : 'success')"
        :title="schemaErrorCount
          ? `结构体检未通过：${schemaErrorCount} 个问题会阻断同步`
          : (schemaWarnCount ? `结构可用，但有 ${schemaWarnCount} 条提醒` : '源表与目标表结构兼容')"
        :closable="false"
        show-icon
      />
      <ul v-if="schemaIssues.length" class="problems" data-test="schema-issues">
        <li v-for="(issue, index) in schemaIssues" :key="`${issue.table}-${issue.column}-${index}`">
          <strong>{{ issue.table }}</strong>
          <span v-if="issue.column"> · {{ issue.column }}</span>：{{ issue.message }}
        </li>
      </ul>
    </div>

    <template #footer>
      <el-button :loading="schemaChecking" data-test="task-schema-check" @click="onCheckSchema">检查表结构</el-button>
      <el-button :loading="validating" data-test="task-validate" @click="onValidate">试校验</el-button>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" data-test="task-save" @click="onSave">
        {{ isEdit ? '保存新版本' : '创建任务' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.mapping-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 6px;
}

.mapping-selected {
  font-size: 12px;
  color: var(--da-text-muted);
}

.conflict-ack {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed var(--el-color-warning-light-5);
}

.conflict-warning {
  margin-top: 8px;
}

.empty-selection {
  color: var(--el-color-danger);
}

.partial-update {
  margin-top: 10px;
  padding: 10px;
  border: 1px solid var(--el-color-warning-light-8);
  background: var(--el-color-warning-light-9);
  border-radius: 6px;
}

.partial-update-label {
  margin-left: 8px;
  font-size: 13px;
  font-weight: 600;
}

.partial-update-hint {
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-color-warning-dark-2);
  line-height: 1.6;
}

.partial-update-blocked {
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-color-danger);
}

.blocked-item {
  margin-left: 6px;
}

.task-form :deep(.el-select) {
  width: 320px;
}
.hint {
  margin-left: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.mapping {
  margin-top: 8px;
}
.mapping-title {
  margin-bottom: 8px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.mapping-table {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 13px;
}
.mapping-arrow {
  margin: 0 8px;
  color: var(--el-text-color-secondary);
}
.mapping-count,
.mapping-loading {
  margin-left: 12px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.validate-result {
  margin-top: 12px;
}
.problems {
  margin: 8px 0 0;
  padding-left: 20px;
  color: var(--el-color-danger);
  font-size: 13px;
}
.yaml {
  max-height: 220px;
  overflow: auto;
  padding: 12px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-size: 12px;
  line-height: 1.5;
}
</style>
