<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { checkSchema, createTask, listServerIds, updateTask, validateDraft } from '@/api/task'
import { listTables, readTableSchema } from '@/api/metadata'
import type { DataSource } from '@/types/datasource'
import type {
  ColumnMapping,
  ExecutionMode,
  SchemaCheckReport,
  TableRouteSpec,
  ServerIdAssignment,
  SyncTask,
  TaskPayload,
  TaskPrefill,
} from '@/types/task'
import { SCHEMA_CHANGE_OPTIONS } from '@/types/task'
import { errorMessage, notifyError, notifySuccess, notifyWarning } from '@/utils/feedback'
import EtlConfigPanel from './EtlConfigPanel.vue'
import { convertEtl, getEtlCapabilities, isEtlDisabled } from '@/api/etl'
import type { EtlCapabilities, EtlConvertResult, EtlTableConfig } from '@/types/etl'
import { etlPayloadOf } from '@/utils/etlPayload'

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
  /**
   * 执行模式（S1 方案 A）。默认 SHARED：旧任务回显不到该字段时行为完全不变；
   * 选 DEDICATED 还需要平台开启 `dataark.engine.dedicated.enabled`，否则提交会被明确拒绝（409）。
   */
  executionMode: 'SHARED' as ExecutionMode,
  schemaChangeBehavior: 'lenient',
  // 行内 enabled 是**纯 UI 字段**（是否同步该列），提交前剥掉，不进 payload
  tables: [] as EditableRoute[],
  serverId: '',
  sequenceColumn: '',
  partialColumnUpdate: false,
  sharedTableWriteAcknowledged: false,
  etlEnabled: false,
})

/** 可勾选的列映射：enabled=false 表示"这一列不同步"。 */
interface EditableColumn extends ColumnMapping {
  enabled: boolean
}

/**
 * 编辑态的一行表映射（比 payload 多一个 enabled）。
 *
 * <p>目标表名只存**裸表名**：库名固定取目标数据源配置（任务里不允许跨库），
 * 这样用户改表名时不可能把库名写错，也不会因为切换目标数据源留下过期的库前缀。
 */
interface EditableRoute {
  sourceTable: string
  sinkTableName: string
  columns: EditableColumn[]
  /** 该表的 ETL 配置（计算列 + 过滤）；undefined = 不做 ETL。 */
  etl?: EtlTableConfig
}

/**
 * ETL 能力清单：来自服务端，`null` 表示**本环境未启用 ETL**（或读取失败）。
 *
 * <p>用能力清单而不是一个布尔开关，是为了让界面上的函数白名单与限制
 * 直接来自引擎能力定义——两边不各写一套规则。
 */
const etlCapabilities = ref<EtlCapabilities | null>(null)
/** ETL 关闭但当前任务已启用 ETL：禁止保存，避免静默提交“去 ETL”的新版本。 */
const etlLocked = ref(false)
const ETL_LOCKED_MESSAGE = 'ETL 当前关闭，已启用 ETL 的任务暂不可编辑，请管理员在功能开关开启后重试'

/** 上一版本的过滤条件（只有编辑已有任务时才有）：用于提示"改过滤不会清理残留"。 */
const previousFilters = ref<Record<string, string>>({})

/** 读取能力清单；未启用时隐藏入口而不是报错。 */
async function loadEtlCapabilities() {
  try {
    etlCapabilities.value = await getEtlCapabilities()
  } catch (error) {
    if (isEtlDisabled(error)) {
      etlCapabilities.value = null
      if (props.task?.etlEnabled) {
        etlLocked.value = true
      } else {
        etlLocked.value = false
        form.etlEnabled = false
      }
      return
    }
    // 其它失败（网络/500）也不该阻断任务编辑：退化为"不显示 ETL 区"
    etlCapabilities.value = null
    etlLocked.value = false
  }
}

/** 取某张表的 ETL 配置（没有就给空壳，交给面板新增）。 */
function etlOf(table: EditableRoute): EtlTableConfig {
  return table.etl ?? { computedColumns: [] }
}

/** 面板更新：空配置就清掉，避免把"空 ETL"写进快照产生无意义 diff。 */
function patchEtl(table: EditableRoute, next: EtlTableConfig) {
  const empty = next.inputMode !== 'SQL'
    && (!next.computedColumns || next.computedColumns.length === 0)
    && !next.filter
  table.etl = empty ? undefined : next
}

function isSqlRoute(table: EditableRoute): boolean {
  return table.etl?.inputMode === 'SQL'
}

/** T07：把当前表的映射与 ETL 配置交给服务端生成候选，不在前端拼规范 SQL。 */
function convertTableMode(table: EditableRoute, target: 'BUILDER' | 'SQL'): Promise<EtlConvertResult> {
  return convertEtl({
    sourceDatasourceId: form.sourceDatasourceId,
    sinkDatasourceId: form.sinkDatasourceId,
    sourceTable: table.sourceTable,
    sinkTable: qualifiedSink(table),
    targetMode: target,
    columns: table.columns
      .filter((column) => column.enabled !== false)
      .map((column) => ({ sourceColumn: column.sourceColumn, sinkColumn: column.sinkColumn })),
    etl: table.etl ?? { computedColumns: [] },
  })
}

function converterFor(table: EditableRoute) {
  return (target: 'BUILDER' | 'SQL') => convertTableMode(table, target)
}

/** 用户确认转换后才更新本地路由；SQL→构建器同时用服务端派生映射重建勾选行。 */
function applyConvertedMode(table: EditableRoute, result: EtlConvertResult): void {
  if (!result.route?.etl) return
  if (result.route.etl.inputMode === 'BUILDER') {
    table.columns = result.route.columns.map((column) => ({
      sourceColumn: column.sourceColumn,
      sinkColumn: column.sinkColumn,
      enabled: true,
    }))
  }
  table.etl = result.route.etl
}

/** 上一版本里该表的过滤条件文本（同一 AST 的 toString，用于变化检测提示）。 */
function previousEtlFilter(sourceTable: string): string | undefined {
  return previousFilters.value[sourceTable]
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
  form.tables.filter((table) =>
    !isSqlRoute(table) && table.columns.length > 0 && selectedCount(table) === 0),
)

const hasEmptySelection = computed(() => fullyUnselectedTables.value.length > 0)

/** 是否存在"只同步部分列"的表（0 < 已选 < 总列数）。 */
const hasSubset = computed(() => form.tables.some((table) => {
  if (isSqlRoute(table)) return false
  const total = table.columns.length
  const chosen = selectedCount(table)
  return total > 0 && chosen > 0 && chosen < total
}))

/** 子集表里不满足 UNIQUE KEY 的（Doris 只支持唯一键 merge-on-write 表做部分列更新）。 */
const blockedSinkModels = computed(() =>
  form.tables
    .filter((table) => {
      if (isSqlRoute(table)) return false
      const total = table.columns.length
      const chosen = selectedCount(table)
      return total > 0 && chosen > 0 && chosen < total
    })
    .map((table) => ({
      table: qualifiedSink(table),
      model: sinkKeyModels.value[qualifiedSink(table)] ?? null,
    }))
    .filter((item) => item.model !== 'UNIQUE'))

/** 多表任务无法用单一 columns 头表达，界面上直接禁用（否则用户开了也会被后端拒）。 */
const partialUpdateMultiTable = computed(() => form.tables.length > 1)

const partialUpdateDisabled = computed(
  () => blockedSinkModels.value.length > 0 || partialUpdateMultiTable.value,
)

const sourceTableOptions = ref<string[]>([])
/** 目标库（Doris）的真实表清单：目标表从这里选，不再手输。 */
const sinkTableOptions = ref<string[]>([])
/** 读不到目标库表清单的原因；此时临时允许手输（Doris 抖动不该让人完全没法配任务）。 */
const sinkTablesError = ref<string | null>(null)
const loadingSinkTables = ref(false)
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
  form.executionMode = (task?.executionMode ?? 'SHARED') as ExecutionMode
  form.schemaChangeBehavior = task?.schemaChangeBehavior ?? 'lenient'
  form.serverId = task?.serverId ?? ''
  form.sequenceColumn = task?.sequenceColumn ?? ''
  form.partialColumnUpdate = task?.partialColumnUpdate ?? false
  form.sharedTableWriteAcknowledged = task?.sharedTableWriteAcknowledged ?? false
  form.etlEnabled = task?.etlEnabled ?? false
  etlLocked.value = false
  // 记录上一版每张表的过滤条件（只用于"改过滤有残留风险"的提示，不参与提交）
  const previous: Record<string, string> = {}
  for (const table of task?.tables ?? []) {
    if (table.etl?.filter?.expression) {
      previous[table.sourceTable] = JSON.stringify(table.etl.filter.expression)
    }
  }
  previousFilters.value = previous
  sinkKeyModels.value = {}
  form.tables = (prefillTables(task))
    .map((table) => ({
    sourceTable: table.sourceTable,
    sinkTableName: tableNameOf(table.sinkTable),
    columns: (table.columns ?? []).map((column) => ({
      sourceColumn: column.sourceColumn,
      sinkColumn: column.sinkColumn,
      enabled: true,
    })),
    etl: table.etl,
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
    void loadEtlCapabilities()
    if (form.sourceDatasourceId) {
      void loadTableOptions()
    }
    if (form.sinkDatasourceId) {
      void loadSinkTableOptions()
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
    sinkTableOptions.value = []
    sinkTablesError.value = null
    await loadSinkTableOptions()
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

/**
 * 读目标库（Doris）的真实表清单。
 *
 * <p>为什么改成下拉：目标表是**人工预建**的，手输最容易输错一个不存在的名字——
 * 这种错在保存时不会被拦（平台不建表、也不在保存时连库），要等提交或补数才炸。
 * 从真实清单里选，等于把"目标表是否存在"提前变成可选项的有无。
 *
 * <p>读不到清单（Doris 不可达）时**不阻断配置**：退回允许手输，并明确告知原因——
 * 元数据抖动不该让人连任务都存不了（与提交时"读不到结构降级放行"同一取舍）。
 */
async function loadSinkTableOptions(): Promise<void> {
  if (!form.sinkDatasourceId) {
    sinkTableOptions.value = []
    sinkTablesError.value = null
    return
  }
  loadingSinkTables.value = true
  try {
    const tables = await listTables(form.sinkDatasourceId)
    // 视图不能当同步目标（Doris 不允许写视图），从选项里去掉
    sinkTableOptions.value = tables
      .filter((table) => (table.type ?? '').toUpperCase() !== 'VIEW')
      .map((table) => table.name)
    sinkTablesError.value = null
  } catch (error) {
    sinkTableOptions.value = []
    sinkTablesError.value = errorMessage(error)
  } finally {
    loadingSinkTables.value = false
  }
}

/** 下拉不可用（读不到清单）时，才允许手输。 */
const sinkTableOptionsFailed = computed(() => sinkTablesError.value !== null)

/**
 * 某张表的目标表选项：保证**当前值一定在选项里**。
 *
 * <p>编辑历史任务时，它的目标表可能已经在 Doris 里被删掉/改名——如果直接不渲染，
 * 下拉会显示成空值，用户随手一保存就把配置改成了别的表。补进选项并单独打标更安全。
 */
function sinkOptionsFor(table: EditableRoute): string[] {
  const current = table.sinkTableName.trim()
  if (!current || sinkTableOptions.value.includes(current)) {
    return sinkTableOptions.value
  }
  return [current, ...sinkTableOptions.value]
}

/** 当前目标表不在 Doris 表清单里（改名后最常见：目标表还没建）。 */
function sinkTableMissing(table: EditableRoute): boolean {
  const current = table.sinkTableName.trim()
  if (!current || sinkTableOptionsFailed.value || loadingSinkTables.value) {
    return false
  }
  return !sinkTableOptions.value.includes(current)
}

function qualify(datasourceId: string, tableName: string): string {
  const database = props.datasources.find((item) => item.id === datasourceId)?.database
  return database ? `${database}.${tableName}` : tableName
}

function tableNameOf(qualified: string): string {
  return qualified.includes('.') ? qualified.slice(qualified.indexOf('.') + 1) : qualified
}

/** 目标库名（取自目标数据源；任务里不允许跨库）。 */
const sinkDatabase = computed(() => sinkData.value?.database ?? '')

/** 界面上展示的库前缀：`ods.`；未配置库名时为空串。 */
const sinkDbPrefix = computed(() => (sinkDatabase.value ? `${sinkDatabase.value}.` : ''))

/** 裸表名 → `库.表`，payload / 体检 / Key 模型读取都用它，保证三者永远同一个名字。 */
function qualifiedSink(table: EditableRoute): string {
  const name = table.sinkTableName.trim()
  return sinkDatabase.value ? `${sinkDatabase.value}.${name}` : name
}

/** 目标表名与源表名不同 = 表级改名（同名是默认值，改名的行单独打标）。 */
function sinkRenamed(table: EditableRoute): boolean {
  return table.sinkTableName.trim() !== tableNameOf(table.sourceTable)
}

/** 与后端 SqlIdentifiers / TaskSpecValidator 同一规则：两者都会对表名做白名单校验。 */
const SINK_TABLE_NAME = /^[A-Za-z0-9_$]{1,64}$/

/** 目标表名不合法（空值 / 非法字符 / 超长）：后端会 400，界面先拦一道。 */
const badSinkTables = computed(() =>
  form.tables.filter((table) => !SINK_TABLE_NAME.test(table.sinkTableName.trim())),
)

/**
 * 同一任务里两张源表指向同一张目标表。
 *
 * <p>这不是"界面限制得太严"：引擎校验 `route.sink-table 重复` 会直接拒绝，
 * 因为两张源表写同一张表会互相覆盖（多源合并成一张表属于 ETL，不在本平台范围内）。
 */
const duplicateSinkTables = computed(() => {
  const counts = new Map<string, number>()
  for (const table of form.tables) {
    const key = qualifiedSink(table)
    counts.set(key, (counts.get(key) ?? 0) + 1)
  }
  return [...counts.entries()].filter(([, count]) => count > 1).map(([key]) => key)
})

/** 目标表名/重复的保存前守卫（与"全不选禁止保存"同一套做法）。 */
function guardSinkTables(): boolean {
  if (badSinkTables.value.length > 0) {
    const names = badSinkTables.value
      .map((table) => table.sinkTableName.trim() || '(空)')
      .join('、')
    notifyError(`目标表名不合法：${names}；只允许字母、数字、下划线、$，长度 1-64`)
    return false
  }
  if (duplicateSinkTables.value.length > 0) {
    notifyError(
      `目标表重复：${duplicateSinkTables.value.join('、')}。`
        + '同一任务里两张源表写同一张目标表会互相覆盖；请改成不同目标表，或拆成多个任务',
    )
    return false
  }
  return true
}

/**
 * 目标表名提交（blur / 回车）后重读 Key 模型。
 *
 * <p>用 `@change` 而不是 `@input`：每敲一个字就查一次元数据没有意义，
 * 而且 `partial_columns` 的可用性取决于**最终表名**的 Key 模型。
 * 改名同时作废旧的结构体检与试校验结论——它们是对旧表算出来的。
 */
function onSinkTableNameChange(table: EditableRoute): void {
  table.sinkTableName = table.sinkTableName.trim()
  schemaReports.value = []
  validated.value = null
  yamlPreview.value = ''
  void loadSinkKeyModels()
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
    const route: EditableRoute = {
      sourceTable,
      // 默认与源表同名；用户可以在「目标表」输入框里改成别的表名（表级映射）
      sinkTableName: tableNameOf(sourceTable),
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
    const key = qualifiedSink(table)
    if (sinkKeyModels.value[key] !== undefined) {
      continue
    }
    try {
      const schema = await readTableSchema(form.sinkDatasourceId, table.sinkTableName.trim())
      sinkKeyModels.value = {
        ...sinkKeyModels.value,
        [key]: schema.keyModel?.type ?? null,
      }
    } catch {
      // 读不到目标结构时保持 unknown：界面会提示"无法确认"，提交时后端还会再判一次
      sinkKeyModels.value = { ...sinkKeyModels.value, [key]: null }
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
  return {
    name: form.name.trim(),
    description: form.description.trim() || undefined,
    sourceDatasourceId: form.sourceDatasourceId,
    sinkDatasourceId: form.sinkDatasourceId,
    parallelism: form.parallelism,
    executionMode: form.executionMode,
    schemaChangeBehavior: form.schemaChangeBehavior,
    serverId: form.serverId.trim() || undefined,
    sequenceColumn: form.sequenceColumn.trim() || undefined,
    // ETL 关闭时不带任何 ETL 字段：旧任务/旧客户端行为与 P2 之前完全一致
    ...etlPayloadOf(form.etlEnabled, undefined),
    tables: form.tables.map((table) => ({
      sourceTable: table.sourceTable,
      // 表级映射：目标表名可以是别的名字（库名固定取目标数据源）
      sinkTable: qualifiedSink(table),
      // 只提交勾选的列。一列都没勾的情况已被 guardEmptySelection 挡住，
      // 所以这里不会再产生"空列数组 = 全列直通"的歧义。
      columns: isSqlRoute(table)
        ? []
        : table.columns
            .filter((column) => column.enabled !== false)
            .map((column) => ({ sourceColumn: column.sourceColumn, sinkColumn: column.sinkColumn })),
      // 只有启用 ETL 且该表确实配了内容才提交，保证"没开 ETL 的任务"快照不变
      ...etlPayloadOf(form.etlEnabled, table.etl),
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
        sinkTable: qualifiedSink(table),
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
  if (!guardSinkTables()) {
    return
  }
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
  if (etlLocked.value) {
    notifyError(ETL_LOCKED_MESSAGE)
    return
  }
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
  if (!guardSinkTables()) {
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
      <!--
        表单分组：原来 10 个 form-item 一路竖排，用户看不出"哪些是一类"，
        改一个 sequence 列要在一整屏里找。四段之间用 .da-rule 发丝线分节，
        段标题只做导航、不承担校验（所有校验仍在 script 里）。
      -->
      <section class="form-section">
        <div class="section-head">
          <span class="section-title">基本信息</span>
          <span class="section-hint">任务名与一句话用途</span>
        </div>
        <div class="form-grid form-grid--two">
          <el-form-item label="任务名称" required>
            <el-input v-model="form.name" maxlength="100" placeholder="例如：订单表同步" data-test="task-name" />
          </el-form-item>
          <el-form-item label="描述">
            <el-input v-model="form.description" maxlength="500" placeholder="可选" />
          </el-form-item>
        </div>
      </section>

      <hr class="da-rule" />

      <section class="form-section">
        <div class="section-head">
          <span class="section-title">源与目标</span>
          <span class="section-hint">库名取自数据源配置，任务里不能再改库</span>
        </div>
        <div class="form-grid form-grid--two">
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
        </div>
      </section>

      <hr class="da-rule" />

      <section class="form-section">
        <div class="section-head">
          <span class="section-title">表与字段映射</span>
          <span class="section-hint">目标表名可改（默认同名）；勾选要同步的列</span>
        </div>

        <!--
          ETL 开关：只有服务端开启了能力（capabilities 可读）才显示。
          关闭时隐藏且不进 payload —— 这样旧任务保存出来的 YAML 与原来逐字节一致。
        -->
        <el-form-item v-if="etlCapabilities" label="数据转换（ETL）">
          <el-switch v-model="form.etlEnabled" data-test="etl-enabled-switch" />
          <span class="hint">
            开启后可对每张表配置计算列与行过滤；默认关闭，旧任务不受影响
          </span>
          <el-alert
            v-if="form.etlEnabled"
            class="etl-risk"
            type="warning"
            :closable="false"
            show-icon
            data-test="etl-risk-alert"
            title="修改过滤条件不会清理目标表已有数据"
            description="按旧规则写入、新规则已不匹配的行会留在 Doris 里；平台不会自动清空目标表，目标表非空时服务端会拒绝保存过滤变更。"
          />
        </el-form-item>
        <el-alert
          v-if="etlLocked"
          class="etl-risk"
          type="warning"
          :closable="false"
          show-icon
          data-test="etl-locked-alert"
          title="ETL 当前关闭，已启用 ETL 的任务暂不可编辑"
          description="请管理员在「运维中心 → 功能开关」开启 ETL 后重试；当前版本不会被修改或移除 ETL。"
        />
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

        <el-alert
          v-if="sinkTablesError"
          class="sink-tables-error"
          type="warning"
          :closable="false"
          show-icon
          data-test="sink-tables-error"
          :title="`未能读取目标库的表清单：${sinkTablesError}（已临时允许手输表名）`"
        >
          <el-button link size="small" data-test="sink-tables-retry" @click="loadSinkTableOptions">
            重新读取
          </el-button>
        </el-alert>

        <div v-if="form.tables.length" class="mapping" data-test="task-mapping">
          <div class="mapping-title">
            字段映射（勾选要同步的列；至少要勾一列）
          </div>
          <el-collapse>
            <el-collapse-item v-for="table in form.tables" :key="table.sourceTable" :name="table.sourceTable">
              <template #title>
                <span class="mapping-table" :title="table.sourceTable">{{ table.sourceTable }}</span>
                <span class="mapping-arrow">→</span>
                <span class="mapping-table" :title="qualifiedSink(table)">{{ qualifiedSink(table) }}</span>
                <span class="mapping-count">{{ isSqlRoute(table) ? 'SQL 模式' : `${table.columns.length} 列` }}</span>
                <span v-if="loadingSchema === table.sourceTable" class="mapping-loading">读取结构中…</span>
              </template>

              <!--
                表级映射：源表 t_busiform 可以写到目标库的 t_order_master。
                库名固定取目标数据源（任务里不允许跨库），所以这里只让改表名——
                把库名做成可编辑的，只会多出一种"填了但后端必拒"的错。
              -->
              <div class="sink-row">
                <span class="sink-row__label">目标表</span>
                <span v-if="sinkDbPrefix" class="sink-row__db da-mono">{{ sinkDbPrefix }}</span>
                <el-select
                  v-model="table.sinkTableName"
                  size="small"
                  filterable
                  :loading="loadingSinkTables"
                  :allow-create="sinkTableOptionsFailed"
                  class="sink-row__select"
                  placeholder="从目标库选择表（默认同名）"
                  :data-test="`sink-table-name-${table.sourceTable}`"
                  @change="onSinkTableNameChange(table)"
                >
                  <el-option
                    v-for="name in sinkOptionsFor(table)"
                    :key="name"
                    :label="name"
                    :value="name"
                  />
                </el-select>
                <el-tag
                  v-if="sinkTableMissing(table)"
                  type="danger"
                  size="small"
                  data-test="sink-table-missing"
                >
                  不在目标库
                </el-tag>
                <el-tag
                  v-if="sinkRenamed(table)"
                  type="warning"
                  size="small"
                  data-test="sink-table-renamed"
                >
                  改名
                </el-tag>
                <el-tag v-else type="info" size="small">同名</el-tag>
              </div>
              <div
                v-if="sinkRenamed(table) && sinkKeyModels[qualifiedSink(table)] === null"
                class="sink-row__hint"
                data-test="sink-table-unreadable"
              >
                未读取到 {{ qualifiedSink(table) }} 的结构：请确认目标表已建好、账号可读
                （平台不会自动建表）
              </div>

              <div v-if="!isSqlRoute(table)" class="mapping-toolbar">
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

              <!--
                列映射从 4 列表格改成「勾选 + 源列 → 目标列 + 判定」的紧凑行。
                原来一行要在 56/200/240/120 四个定宽列之间横向读，而且目标列的输入框
                与"同类/改名/跳过"被分到两个屏宽的角落；现在一行就是一句话：A → B。
                行高 30px 与表格行一致，密度不降。
              -->
              <div v-if="!isSqlRoute(table)" class="col-list">
                <div
                  v-for="row in table.columns"
                  :key="row.sourceColumn"
                  class="col-row"
                  :class="{ 'is-off': row.enabled === false }"
                >
                  <el-checkbox
                    v-model="row.enabled"
                    class="col-check"
                    :data-test="`mapping-check-${table.sourceTable}-${row.sourceColumn}`"
                  />
                  <span class="col-src" :title="row.sourceColumn">{{ row.sourceColumn }}</span>
                  <span class="col-arrow">→</span>
                  <el-input v-model="row.sinkColumn" size="small" class="col-sink" :placeholder="row.sourceColumn" />
                  <el-tag v-if="row.enabled === false" type="info" size="small">跳过</el-tag>
                  <el-tag v-else-if="row.sinkColumn && row.sinkColumn !== row.sourceColumn" type="warning" size="small">改名</el-tag>
                  <el-tag v-else type="info" size="small">同名</el-tag>
                </div>
              </div>

              <!--
                P2：数据转换（计算列 + 行过滤）。
                默认收起：ETL 是增量能力，旧任务/旧习惯不该被它打扰；
                开关关闭时这里的任何内容都不会进 payload。
              -->
              <div v-if="form.etlEnabled" class="etl-block" :data-test="`etl-panel-${table.sourceTable}`">
                <div class="etl-block__head">
                  <span class="etl-block__title">数据转换</span>
                  <span class="etl-block__hint">
                    仅在本环境启用 ETL 时可用；表达式保存为 AST，文本仅预览
                  </span>
                </div>
                <EtlConfigPanel
                  :model-value="etlOf(table)"
                  :source-datasource-id="form.sourceDatasourceId"
                  :sink-datasource-id="form.sinkDatasourceId"
                  :source-table="table.sourceTable"
                  :sink-table="qualifiedSink(table)"
                  :columns="table.columns.map((column) => column.sourceColumn)"
                  :capabilities="etlCapabilities"
                  :has-previous-filter="Boolean(previousEtlFilter(table.sourceTable))"
                  :task-id="task?.id"
                  :convert="converterFor(table)"
                  @update:model-value="patchEtl(table, $event)"
                  @converted="applyConvertedMode(table, $event)"
                />
              </div>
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
      </section>

      <hr class="da-rule" />

      <section class="form-section">
        <div class="section-head">
          <span class="section-title">高级</span>
          <span class="section-hint">执行模式、并行度、server-id、乱序保护与结构变更策略</span>
        </div>
        <div class="form-grid form-grid--two">
          <el-form-item label="执行模式">
            <el-select v-model="form.executionMode" data-test="task-execution-mode">
              <el-option label="共享集群（默认）" value="SHARED" />
              <el-option label="专属集群（每作业独立 JM+TM）" value="DEDICATED" />
            </el-select>
            <span class="hint">
              共享集群省资源，但作业之间的类加载器残留会累积（S1）；专属集群每作业一套 JM+TM，
              停作业即回收，代价是每套约 1.6 GiB 配置内存。若平台未开启专属集群，提交会被明确拒绝。
            </span>
          </el-form-item>
          <el-form-item label="并行度">
            <el-input-number v-model="form.parallelism" :min="1" :max="128" />
            <span class="hint">同时消费的分片数，越大越吃集群 slot</span>
            <!--
              2026-12-13：并行度 > 1 的静默丢增量根因已修复（作业级 checkpoint 未开启，
              CDC 的快照分配器在并行度 > 1 时必须等一次完成的 checkpoint 才放行 binlog split）。
              已真机验证 1~4，因此默认上限变成 4；超过上限仍会被服务端拒绝。
              文案改为"提示代价"，不再说"只能为 1"——否则用户会以为功能没有放开。
            -->
            <span v-if="form.parallelism > 1" class="hint warn" data-test="parallelism-warning">
              已真机验证的并行度范围是 1~4：并行度大于 1 时"快照写完 → 增量可见"会多一个
              checkpoint 周期（默认 30 秒，实测 17~32 秒），这是 CDC 保证不丢数据的交接机制。
              超过 4 会被服务端拒绝（slot 占用也没必要）。
            </span>
          </el-form-item>
          <el-form-item label="结构变更">
            <el-select v-model="form.schemaChangeBehavior">
              <el-option v-for="option in SCHEMA_CHANGE_OPTIONS" :key="option.value" :label="option.label" :value="option.value" />
            </el-select>
            <span class="hint">{{ SCHEMA_CHANGE_OPTIONS.find((item) => item.value === form.schemaChangeBehavior)?.hint }}</span>
          </el-form-item>
          <el-form-item label="server-id">
            <el-input
              v-model="form.serverId"
              placeholder="留空自动分配，例如 5400-5404"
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
              data-test="task-sequence-column"
            />
            <span class="hint">
              不填 = 按到达顺序覆盖：实测迟到的旧值会覆盖新值；填了则 Doris 按该列比较，旧值不覆盖
            </span>
          </el-form-item>
        </div>
      </section>
    </el-form>

    <div v-if="validated !== null" class="validate-result" data-test="task-validate-result">
      <div class="subpanel">
        <div class="subpanel__head">
          <span class="subpanel__title">试校验</span>
          <span class="da-grow" />
          <span class="subpanel__hint">只生成 pipeline 预览，不写库</span>
        </div>
        <div class="subpanel__body">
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
      </div>
    </div>

    <div v-if="schemaReports.length" class="validate-result" data-test="schema-check-result">
      <div class="subpanel">
        <div class="subpanel__head">
          <span class="subpanel__title">表结构体检</span>
          <span class="da-grow" />
          <span class="subpanel__hint">源表 ↔ 目标表的列、类型与 Key 模型</span>
        </div>
        <div class="subpanel__body">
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
      </div>
    </div>

    <template #footer>
      <el-button :loading="schemaChecking" data-test="task-schema-check" @click="onCheckSchema">检查表结构</el-button>
      <el-button :loading="validating" data-test="task-validate" @click="onValidate">试校验</el-button>
      <el-button @click="visible = false">取消</el-button>
      <el-button
        type="primary"
        :loading="saving"
        :disabled="etlLocked"
        data-test="task-save"
        @click="onSave"
      >
        {{ isEdit ? '保存新版本' : '创建任务' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
/* ── 分节 ──────────────────────────────────────────────────────── */
.form-section {
  display: flex;
  flex-direction: column;
}

/*
 * 段标题用「小号全大写式眉标 + 一道极短线」，配合 .da-rule 把表单切成四段。
 * 不用 el-divider：它带 12px 上下的固定 margin，四段叠起来会白吃掉一百多像素高度。
 */
.section-head {
  display: flex;
  align-items: baseline;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
}

.section-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-wide);
  color: var(--da-text-strong);
}

/* 标题前的一小段琥珀刻度：全站"章节"统一的记号，用量控制在一屏 2% 以内 */
/* ── ETL 块（数据转换） ─────────────────────────────────────── */
.etl-block {
  margin-top: var(--da-space-3);
  padding-top: var(--da-space-3);
  border-top: 1px dashed var(--da-border);
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.etl-block__head {
  display: flex;
  align-items: baseline;
  gap: var(--da-space-2);
}

.etl-block__title {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.etl-block__hint {
  font-size: var(--da-font-xs);
  color: var(--da-text-muted);
}

.etl-risk {
  margin-top: var(--da-space-2);
}

.section-title::before {
  content: '';
  width: 2px;
  height: 11px;
  border-radius: 1px;
  background: var(--da-accent);
}

.section-hint {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

/*
 * 两列网格：短控件并排（原来是每个占一整行，右半边永远空着）。
 * auto-fit + minmax 让窄屏自动退成一列——弹窗宽度是 min(900px, 94vw)，小屏上不能写死两列。
 */
.form-grid {
  display: grid;
  gap: 0 var(--da-space-4);
}

.form-grid--two {
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
}

.task-form :deep(.el-form-item) {
  margin-bottom: var(--da-space-3);
}

.task-form :deep(.el-select),
.task-form :deep(.el-input) {
  width: 100%;
}

/* 提示一律另起一行放控件下方，不再用 margin-left 跟在同一行（长中文提示会被挤成竖排单字） */
.hint {
  flex-basis: 100%;
  margin-top: 3px;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

/* 警示型提示：用 token，不写死颜色（深色主题下自动跟着变） */
.hint.warn {
  color: var(--da-warning);
}

.prefill-notes {
  margin-bottom: var(--da-space-3);
}

.prefill-list {
  margin: 4px 0 0;
  padding-left: 18px;
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

/* ── 字段映射 ─────────────────────────────────────────────────── */
.mapping {
  margin-top: var(--da-space-1);
  padding: var(--da-space-2) var(--da-space-3) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface-2);
}

.mapping-title {
  margin-bottom: var(--da-space-2);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.mapping-table {
  /* 改名后目标表名可能比源表名长，两个都必须是可收缩的：
     否则长表名会把折叠标题行撑出横向溢出（1280 宽下实测溢出 35px）。 */
  flex: 0 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  color: var(--da-text-strong);
}

.mapping-arrow {
  flex: none;
  margin: 0 var(--da-space-2);
  color: var(--da-text-faint);
}

.mapping-count,
.mapping-loading {
  flex: none;
  margin-left: var(--da-space-3);
  font-size: var(--da-font-2xs);
  color: var(--da-text-muted);
}

/*
 * 表级映射行：库名只读 + 表名可编辑。
 * 库名单独成一个灰字前缀（而不是并进输入框），是为了让人一眼看出"库改不了、只能改表名"，
 * 也避免把 `ods.` 当成可删的文本、最后拼出 `ods..t_order` 这类非法名。
 */
.sink-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-2);
}

.sink-row__label {
  flex: none;
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.sink-row__db {
  flex: none;
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

.sink-row__select {
  flex: 1 1 auto;
  min-width: 0;
}

/* 与 .col-sink 同理：small 尺寸的固定宽度会把弹性行撑破 */
.sink-row__select :deep(.el-select__wrapper) {
  width: 100%;
}

.sink-tables-error {
  margin-bottom: var(--da-space-2);
}

.sink-row__hint {
  margin: 0 0 var(--da-space-2);
  font-size: var(--da-font-2xs);
  color: var(--da-text-muted);
  line-height: var(--da-line-relaxed);
}

.mapping-toolbar {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin-bottom: var(--da-space-1);
  padding-bottom: var(--da-space-1);
  border-bottom: 1px solid var(--da-border);
}

.mapping-selected {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
  font-variant-numeric: tabular-nums;
}

/* 列映射列表：自带滚动上限，列很多时只在块内滚，不把弹窗撑长 */
.col-list {
  max-height: 240px;
  overflow: auto;
  background: var(--da-surface);
  border-radius: var(--da-radius-sm);
}

.col-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  /* 与数据表行高一致（30px 基准），密度不因为"改成自绘行"而下降 */
  min-height: 30px;
  padding: 1px var(--da-space-2);
  border-bottom: 1px solid var(--da-border);
}

.col-row:last-child {
  border-bottom: none;
}

.col-row:hover {
  background: var(--da-surface-2);
}

/* 取消勾选的列整行变淡：一眼能看出"这列不同步"，不必去读右边的标签 */
.col-row.is-off {
  opacity: 0.55;
}

.col-check {
  flex: none;
  margin-right: 0;
}

.col-src {
  flex: 0 1 38%;
  min-width: 0;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  color: var(--da-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.col-arrow {
  flex: none;
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

.col-sink {
  flex: 1 1 38%;
  min-width: 0;
}

/* el-input 在弹性行里必须自己收窄，否则 small 尺寸的固定宽度会把行撑破 */
.col-sink :deep(.el-input__wrapper) {
  width: 100%;
}

.empty-selection {
  color: var(--da-danger);
}

.conflict-ack {
  margin-top: var(--da-space-2);
  padding-top: var(--da-space-2);
  /* 虚线而不是实线：它表示"这里需要你再做一次确认"，与实线的分节区分开 */
  border-top: 1px dashed var(--da-border-strong);
}

.conflict-warning {
  margin-top: var(--da-space-2);
}

/* 部分列更新：琥珀说明块（它是"必须开启否则丢列"的强提醒，不是危险操作） */
.partial-update {
  margin-top: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-left: 3px solid var(--da-warning);
  border-radius: var(--da-radius);
  background: var(--da-warning-soft);
}

.partial-update-label {
  margin-left: var(--da-space-2);
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.partial-update-hint {
  margin-top: 4px;
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
  line-height: var(--da-line-relaxed);
}

.partial-update-hint code {
  padding: 1px 5px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-xs);
  background: var(--da-surface);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
}

.partial-update-blocked {
  margin-top: var(--da-space-1);
  padding-left: var(--da-space-2);
  border-left: 2px solid var(--da-danger);
  font-size: var(--da-font-sm);
  color: var(--da-danger);
  line-height: var(--da-line-relaxed);
}

.blocked-item {
  margin-left: var(--da-space-1);
  font-family: var(--da-font-mono);
}

/* ── 校验 / 体检结果 ──────────────────────────────────────────── */
.validate-result {
  margin-top: var(--da-space-3);
}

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
}

.subpanel__title {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.subpanel__hint {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

.subpanel__body {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  padding: var(--da-space-3);
}

.problems {
  margin: 0;
  padding-left: 18px;
  color: var(--da-danger);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.yaml {
  max-height: 220px;
  overflow: auto;
  margin: 0;
  padding: var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-surface-2);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  line-height: var(--da-line);
}
</style>
