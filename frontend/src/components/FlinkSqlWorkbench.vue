<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  createFlinkSqlTask,
  getFlinkSqlCapabilities,
  isFlinkSqlDisabled,
  updateFlinkSqlTask,
  validateFlinkSql,
} from '@/api/flinkSql'
import { listTables, readTableSchema } from '@/api/metadata'
import SqlEditor from '@/components/SqlEditor.vue'
import { errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import type { DataSource } from '@/types/datasource'
import type { TableInfo } from '@/types/metadata'
import type {
  FlinkSqlCapabilities,
  FlinkSqlSaveTaskPayload,
  FlinkSqlStage,
  FlinkSqlStatus,
  FlinkSqlTask,
  FlinkSqlValidateResult,
} from '@/types/flinkSql'

const props = defineProps<{
  /** 全部数据源；组件内部按 MYSQL / DORIS 过滤。 */
  datasources: DataSource[]
  /** 传入时为编辑当前任务（PUT 生成新版本）；不传为新建。 */
  task?: FlinkSqlTask | null
  /** 从历史版本重开时，仅用于提示来源版本；保存仍生成新版本。 */
  sourceVersion?: number | null
  /** 嵌入弹窗时隐藏页面级标题，避免在对话框中重复页面头。 */
  embedded?: boolean
}>()

const emit = defineEmits<{
  saved: [task: FlinkSqlTask]
}>()

const SQL_SKELETON = `SELECT l.<源列> AS <目标列>, r.<源列> AS <目标列>
FROM <左表> l
INNER JOIN <右表> r ON l.<连接列> = r.<右表主键或唯一键>
`

const SQL_PLACEHOLDER = 'SELECT l.col AS target_col, r.col AS other_col FROM left_table l INNER JOIN right_table r ON l.join_col = r.id'

const capabilities = ref<FlinkSqlCapabilities | null>(null)
const loadingCapabilities = ref(false)
const capabilitiesError = ref('')

const initialSpec = props.task?.spec
const name = ref(props.task?.name ?? '')
const description = ref(props.task?.description ?? '')
const sourceDatasourceId = ref(initialSpec?.sourceDatasourceId ?? '')
const leftTable = ref(initialSpec?.leftTable ?? '')
const rightTable = ref(initialSpec?.rightTable ?? '')
const sinkDatasourceId = ref(initialSpec?.sinkDatasourceId ?? '')
const sinkTable = ref(initialSpec?.sinkTable ?? '')
const sqlText = ref(initialSpec?.sqlText ?? '')

const sourceTables = ref<TableInfo[]>([])
const sinkTables = ref<TableInfo[]>([])
const loadingSourceTables = ref(false)
const loadingSinkTables = ref(false)
const tableError = ref('')
const columnsByTable = ref<Record<string, string[]>>({})

const validating = ref(false)
const result = ref<FlinkSqlValidateResult | null>(null)
const error = ref('')
const saving = ref(false)
const saveError = ref('')

const mysqlSources = computed(() => props.datasources.filter((source) => source.type === 'MYSQL'))
const dorisSources = computed(() => props.datasources.filter((source) => source.type === 'DORIS'))
const editorTables = computed(() => {
  const names = new Set<string>()
  if (leftTable.value) names.add(leftTable.value)
  if (rightTable.value) names.add(rightTable.value)
  for (const name of Object.keys(columnsByTable.value)) names.add(name)
  return [...names]
})
const canValidate = computed(
  () =>
    capabilities.value !== null &&
    sourceDatasourceId.value !== '' &&
    leftTable.value !== '' &&
    rightTable.value !== '' &&
    sinkDatasourceId.value !== '' &&
    sinkTable.value !== '' &&
    sqlText.value.trim() !== '' &&
    !validating.value,
)
const verificationWarning = computed(() => {
  if (result.value?.status === 'L4_UNAVAILABLE') {
    return 'L4 离线编译不可用：当前结果未验证，不能保存或启动。'
  }
  if (result.value?.status === 'UNVERIFIED') {
    return '必需元数据或校验输入不可用：当前结果未验证，不能保存或启动。'
  }
  return ''
})
const canSave = computed(
  () =>
    result.value?.status === 'PASSED' &&
    name.value.trim() !== '' &&
    !saving.value &&
    !validating.value,
)
const expressionScopeText = computed(() => {
  const caps = capabilities.value
  if (!caps) return ''
  if (caps.expressionsSupported && caps.whereSupported) {
    return '表达式与 WHERE 已开放；函数白名单与完整范围以服务端能力清单为准。'
  }
  if (caps.expressionsSupported) return '表达式已开放；WHERE 当前未开放。'
  if (caps.whereSupported) return 'WHERE 已开放；表达式当前未开放。'
  return '表达式与 WHERE 当前未开放，仅支持裸列与列别名。'
})
const sqlHintText = computed(() => {
  const caps = capabilities.value
  const suffix = '列引用必须用表别名限定，不支持 * / t.*。Ctrl/⌘ + Enter 也可校验。'
  if (!caps) return `受控 SELECT 以服务端能力清单为准；${suffix}`
  if (caps.expressionsSupported && caps.whereSupported) {
    return `受控 SELECT 支持直通列/列别名、受限投影表达式与可选 WHERE；${suffix}函数白名单见能力清单。`
  }
  if (caps.expressionsSupported) return `受控 SELECT 支持受限投影表达式；${suffix}`
  return `受控 SELECT 当前只支持直通列/列别名；${suffix}`
})

async function loadCapabilities() {
  loadingCapabilities.value = true
  capabilitiesError.value = ''
  try {
    capabilities.value = await getFlinkSqlCapabilities()
  } catch (e) {
    capabilities.value = null
    capabilitiesError.value = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `读取能力清单失败：${errorMessage(e)}`
  } finally {
    loadingCapabilities.value = false
  }
}

async function loadSourceColumns(table: string) {
  const datasourceId = sourceDatasourceId.value
  if (!datasourceId || !table) return
  try {
    const schema = await readTableSchema(datasourceId, table)
    if (sourceDatasourceId.value === datasourceId && (leftTable.value === table || rightTable.value === table)) {
      columnsByTable.value = {
        ...columnsByTable.value,
        [table]: schema.columns.map((column) => column.name),
      }
    }
  } catch {
    // 列补全是可选增强；失败不影响校验，由校验 API 返回权威诊断。
  }
}

async function loadSourceTables(id: string) {
  loadingSourceTables.value = true
  try {
    const tables = await listTables(id)
    if (sourceDatasourceId.value === id) sourceTables.value = tables
  } catch (e) {
    if (sourceDatasourceId.value === id) {
      sourceTables.value = []
      tableError.value = `读取源表列表失败：${errorMessage(e)}`
    }
  } finally {
    if (sourceDatasourceId.value === id) loadingSourceTables.value = false
  }
}

async function loadSinkTables(id: string) {
  loadingSinkTables.value = true
  try {
    const tables = await listTables(id)
    if (sinkDatasourceId.value === id) sinkTables.value = tables
  } catch (e) {
    if (sinkDatasourceId.value === id) {
      sinkTables.value = []
      tableError.value = `读取目标表列表失败：${errorMessage(e)}`
    }
  } finally {
    if (sinkDatasourceId.value === id) loadingSinkTables.value = false
  }
}

watch(sourceDatasourceId, async (id) => {
  // 仅用户切换数据源时清空表选择；初始化回填由 setup 值 + onMounted 加载负责，不清空。
  leftTable.value = ''
  rightTable.value = ''
  sourceTables.value = []
  columnsByTable.value = {}
  tableError.value = ''
  if (!id) return
  await loadSourceTables(id)
})

watch(sinkDatasourceId, async (id) => {
  sinkTable.value = ''
  sinkTables.value = []
  tableError.value = ''
  if (!id) return
  await loadSinkTables(id)
})

watch(leftTable, (table) => void loadSourceColumns(table))
watch(rightTable, (table) => void loadSourceColumns(table))

watch(
  [sourceDatasourceId, leftTable, rightTable, sinkDatasourceId, sinkTable, sqlText],
  () => {
    result.value = null
    error.value = ''
    saveError.value = ''
  },
)

async function handleValidate() {
  if (!canValidate.value) return
  validating.value = true
  error.value = ''
  saveError.value = ''
  try {
    result.value = await validateFlinkSql({
      sourceDatasourceId: sourceDatasourceId.value,
      leftTable: leftTable.value,
      rightTable: rightTable.value,
      sinkDatasourceId: sinkDatasourceId.value,
      sinkTable: sinkTable.value,
      sqlText: sqlText.value,
    })
  } catch (e) {
    result.value = null
    if (isFlinkSqlDisabled(e)) {
      error.value = 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
    } else {
      error.value = `校验请求失败：${errorMessage(e)}`
      notifyError(error.value)
    }
  } finally {
    validating.value = false
  }
}

async function handleSave() {
  if (!canSave.value) return
  saving.value = true
  saveError.value = ''
  const payload: FlinkSqlSaveTaskPayload = {
    name: name.value.trim(),
    description: description.value.trim() || null,
    sourceDatasourceId: sourceDatasourceId.value,
    leftTable: leftTable.value,
    rightTable: rightTable.value,
    sinkDatasourceId: sinkDatasourceId.value,
    sinkTable: sinkTable.value,
    sqlText: sqlText.value,
  }
  try {
    const saved = props.task
      ? await updateFlinkSqlTask(props.task.id, payload)
      : await createFlinkSqlTask(payload)
    notifySuccess(props.task ? `已保存新版本 v${saved.currentVersion}` : '已创建 Flink SQL 任务')
    emit('saved', saved)
  } catch (e) {
    saveError.value = isFlinkSqlDisabled(e)
      ? 'Flink SQL 流式任务功能未启用（dataark.flink-sql.enabled=false）。'
      : `保存失败：${errorMessage(e)}`
    notifyError(saveError.value)
  } finally {
    saving.value = false
  }
}

async function copyPreview() {
  const sql = result.value?.previewSql
  if (!sql) return
  if (!navigator.clipboard) {
    notifyError('当前浏览器不支持一键复制，请手动选择 SQL 文本')
    return
  }
  try {
    await navigator.clipboard.writeText(sql)
    notifySuccess('生成 SQL 已复制')
  } catch {
    notifyError('复制失败，请手动选择 SQL 文本')
  }
}

function statusText(status: FlinkSqlStatus): string {
  switch (status) {
    case 'PASSED':
      return '通过'
    case 'FAILED':
      return '未通过'
    case 'L4_UNAVAILABLE':
      return 'L4 不可用 · 未验证'
    case 'UNVERIFIED':
      return '未验证'
  }
}

function statusTagType(status: FlinkSqlStatus): 'success' | 'danger' | 'warning' | 'info' {
  switch (status) {
    case 'PASSED':
      return 'success'
    case 'FAILED':
      return 'danger'
    case 'L4_UNAVAILABLE':
      return 'warning'
    case 'UNVERIFIED':
      return 'info'
  }
}

function stageLabel(name: string): string {
  if (name === 'static') return '静态校验'
  if (name === 'l4') return 'L4 离线编译'
  return name
}

function stageTagType(stage: FlinkSqlStage): 'success' | 'danger' | 'info' {
  if (!stage.executed) return 'info'
  return stage.passed ? 'success' : 'danger'
}

onMounted(() => {
  void loadCapabilities()
  // 初始化回填（编辑/重开历史版本）时补加载表选项与列补全，不触发切换清空。
  if (sourceDatasourceId.value) {
    void loadSourceTables(sourceDatasourceId.value)
    if (leftTable.value) void loadSourceColumns(leftTable.value)
    if (rightTable.value) void loadSourceColumns(rightTable.value)
  }
  if (sinkDatasourceId.value) {
    void loadSinkTables(sinkDatasourceId.value)
  }
})
</script>

<template>
  <section v-loading="loadingCapabilities" class="flink-sql" data-test="flink-sql-workbench">
    <header v-if="!props.embedded" class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">Flink SQL 流式 · Streaming SQL</p>
        <div class="title-row">
          <h2>Flink SQL 流式任务</h2>
          <span v-if="capabilities" class="da-count">{{ capabilities.phase }}</span>
        </div>
        <p class="da-page-sub">
          同源 MySQL 两表 INNER JOIN → 人工预建的 Doris UNIQUE KEY 表。校验通过后才能保存任务或新版本；
          保存不会提交作业，运行能力在 R3-T03 接入。生成 SQL 由平台按元数据渲染，用户只写受控 SELECT。
        </p>
      </div>
    </header>

    <el-alert
      v-if="capabilitiesError"
      type="error"
      :closable="false"
      show-icon
      :title="capabilitiesError"
      data-test="flink-sql-capabilities-error"
    />

    <el-alert
      v-if="props.task && props.sourceVersion !== null && props.sourceVersion !== undefined"
      type="info"
      :closable="false"
      show-icon
      :title="`正在以历史版本 v${props.sourceVersion} 重新编辑；保存会生成新版本，不会修改历史版本。`"
      data-test="flink-sql-reopen-notice"
    />

    <div class="flink-sql-grid">
      <el-card class="panel" shadow="never">
        <template #header>
          <div class="panel-head">
            <span>任务与表配置</span>
            <span class="panel-sub">左表 = FROM，右表 = INNER JOIN</span>
          </div>
        </template>

        <el-alert
          v-if="tableError"
          type="warning"
          :closable="false"
          show-icon
          :title="tableError"
          class="table-alert"
          data-test="flink-sql-table-error"
        />

        <el-form label-position="top" size="default" @submit.prevent>
          <el-form-item label="任务名称（必填）">
            <el-input
              v-model="name"
              maxlength="100"
              show-word-limit
              placeholder="例如：订单宽表"
              data-test="flink-sql-name"
            />
          </el-form-item>
          <el-form-item label="任务描述（可选）">
            <el-input
              v-model="description"
              type="textarea"
              :rows="2"
              maxlength="500"
              placeholder="说明用途、口径或变更原因"
              data-test="flink-sql-description"
            />
          </el-form-item>

          <el-form-item label="源 MySQL 数据源（两张表同源）">
            <el-select
              v-model="sourceDatasourceId"
              filterable
              placeholder="选择 MySQL 数据源"
              data-test="flink-sql-source"
            >
              <el-option
                v-for="source in mysqlSources"
                :key="source.id"
                :label="`${source.name}（${source.database || '未配置库名'}）`"
                :value="source.id"
              />
            </el-select>
          </el-form-item>

          <div class="two-col">
            <el-form-item label="左表（FROM，目标键来源）">
              <el-select
                v-model="leftTable"
                filterable
                :disabled="!sourceDatasourceId"
                :loading="loadingSourceTables"
                placeholder="选择左表"
                data-test="flink-sql-left-table"
              >
                <el-option
                  v-for="table in sourceTables"
                  :key="table.name"
                  :label="table.name"
                  :value="table.name"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="右表（INNER JOIN，唯一维表）">
              <el-select
                v-model="rightTable"
                filterable
                :disabled="!sourceDatasourceId"
                :loading="loadingSourceTables"
                placeholder="选择右表"
                data-test="flink-sql-right-table"
              >
                <el-option
                  v-for="table in sourceTables"
                  :key="`right-${table.name}`"
                  :label="table.name"
                  :value="table.name"
                />
              </el-select>
            </el-form-item>
          </div>

          <el-form-item label="目标 Doris 数据源">
            <el-select
              v-model="sinkDatasourceId"
              filterable
              placeholder="选择 Doris 数据源"
              data-test="flink-sql-sink"
            >
              <el-option
                v-for="sink in dorisSources"
                :key="sink.id"
                :label="`${sink.name}（${sink.database || '未配置库名'}）`"
                :value="sink.id"
              />
            </el-select>
          </el-form-item>

          <el-form-item label="目标表（已存在的 UNIQUE KEY 表）">
            <el-select
              v-model="sinkTable"
              filterable
              :disabled="!sinkDatasourceId"
              :loading="loadingSinkTables"
              placeholder="选择目标 Doris 表"
              data-test="flink-sql-sink-table"
            >
              <el-option
                v-for="table in sinkTables"
                :key="`sink-${table.name}`"
                :label="table.name"
                :value="table.name"
              />
            </el-select>
            <p class="field-note">
              平台不会自动建表/改列/改键，也不会清空目标表；目标 Unique Key 必须由左表主键直通映射。
            </p>
          </el-form-item>
        </el-form>

        <div v-if="capabilities" class="capabilities" data-test="flink-sql-capabilities">
          <div class="cap-row">
            <span class="cap-label">可用类型</span>
            <el-tag v-for="type in capabilities.types" :key="type" size="small" effect="plain">
              {{ type }}
            </el-tag>
          </div>
          <div class="cap-row">
            <span class="cap-label">投影</span>
            <el-tag v-for="item in capabilities.projections" :key="item" size="small" effect="plain">
              {{ item }}
            </el-tag>
          </div>
          <div class="cap-row">
            <span class="cap-label">运算符</span>
            <el-tag v-for="op in capabilities.operators" :key="op" size="small" effect="plain">
              {{ op }}
            </el-tag>
          </div>
          <div class="cap-row">
            <span class="cap-label">函数</span>
            <span v-if="capabilities.functions.length === 0" class="cap-empty">当前未开放函数</span>
            <el-tag v-for="fn in capabilities.functions" :key="fn" size="small" effect="plain">
              {{ fn }}
            </el-tag>
          </div>
          <div class="cap-row">
            <span class="cap-label">限制</span>
            <span class="cap-text">
              SQL ≤ {{ capabilities.limits.maxSqlLength }} 字符 · 恰好 {{ capabilities.limits.tableCount }} 张表 ·
              并行度固定 {{ capabilities.limits.parallelism }}
            </span>
          </div>
          <div class="cap-row">
            <span class="cap-label">引擎</span>
            <span class="cap-text da-mono">
              Flink {{ capabilities.engine.flink }} / CDC {{ capabilities.engine.flinkCdc }} /
              Doris {{ capabilities.engine.dorisConnector }}
            </span>
          </div>
          <div class="cap-row">
            <span class="cap-label">已声明禁止</span>
            <span class="cap-text" data-test="flink-sql-expression-scope">{{ expressionScopeText }}</span>
          </div>
          <ul class="forbidden-list">
            <li v-for="item in capabilities.forbidden" :key="item">{{ item }}</li>
          </ul>
        </div>
      </el-card>

      <div class="right-column">
        <el-card class="panel" shadow="never">
          <template #header>
            <div class="panel-head">
              <span>受控 SELECT</span>
              <div class="panel-actions">
                <el-button
                  :loading="validating"
                  :disabled="!canValidate"
                  data-test="flink-sql-validate"
                  @click="handleValidate"
                >
                  校验
                </el-button>
                <el-button
                  type="primary"
                  :loading="saving"
                  :disabled="!canSave"
                  data-test="flink-sql-save"
                  @click="handleSave"
                >
                  {{ props.task ? '保存新版本' : '保存任务' }}
                </el-button>
              </div>
            </div>
          </template>

          <p class="hint" data-test="flink-sql-hint">{{ sqlHintText }}</p>
          <SqlEditor
            v-model="sqlText"
            :tables="editorTables"
            :columns-by-table="columnsByTable"
            :default-table="leftTable || undefined"
            :placeholder="SQL_PLACEHOLDER"
            @run="handleValidate"
          />
          <el-alert
            v-if="error"
            type="error"
            :closable="false"
            show-icon
            :title="error"
            class="result-alert"
            data-test="flink-sql-error"
          />
          <el-alert
            v-if="saveError"
            type="error"
            :closable="false"
            show-icon
            :title="saveError"
            class="result-alert"
            data-test="flink-sql-save-error"
          />
          <details class="skeleton-box">
            <summary>首期语法骨架</summary>
            <pre class="da-mono skeleton">{{ SQL_SKELETON }}</pre>
          </details>
        </el-card>

        <el-card
          v-if="result"
          class="panel result-panel"
          shadow="never"
          data-test="flink-sql-result"
        >
          <template #header>
            <div class="panel-head">
              <span>校验结果</span>
              <el-tag :type="statusTagType(result.status)" effect="light" data-test="flink-sql-status">
                {{ statusText(result.status) }}
              </el-tag>
            </div>
          </template>

          <el-alert
            v-if="verificationWarning"
            type="warning"
            :closable="false"
            show-icon
            :title="verificationWarning"
            data-test="flink-sql-unverified"
          />

          <div class="stages">
            <div v-for="stage in result.stages" :key="stage.name" class="stage-row">
              <span class="stage-name">{{ stageLabel(stage.name) }}</span>
              <el-tag :type="stageTagType(stage)" size="small" effect="plain">
                {{ stage.executed ? (stage.passed ? '通过' : '未通过') : '未执行' }}
              </el-tag>
              <span class="stage-detail">{{ stage.detail }}</span>
            </div>
          </div>

          <div v-if="result.problems.length" class="problems" data-test="flink-sql-problems">
            <h4>问题（{{ result.problems.length }}）</h4>
            <div v-for="(problem, index) in result.problems" :key="`${problem.code}-${index}`" class="problem">
              <div class="problem-head">
                <code class="da-mono">{{ problem.code }}</code>
                <span v-if="problem.field" class="problem-field">{{ problem.field }}</span>
                <span
                  v-if="problem.position !== null && problem.position !== undefined"
                  class="problem-position"
                >
                  SQL 位置 {{ problem.position }}
                </span>
              </div>
              <p class="problem-message">{{ problem.message }}</p>
              <p class="problem-suggestion">建议：{{ problem.suggestion }}</p>
            </div>
          </div>

          <div v-if="result.previewSql" class="preview" data-test="flink-sql-preview">
            <div class="preview-head">
              <h4>本次校验的完整执行计划（口令已掩码）</h4>
              <el-button size="small" data-test="flink-sql-copy" @click="copyPreview">复制</el-button>
            </div>
            <pre class="da-mono preview-sql">{{ result.previewSql }}</pre>
            <p class="hint">
              预览包含运行时 SET、Doris 删除语义和集群 checkpoint 保留数说明；保存后版本里的预览是保存时历史快照，
              启动前会按当前引擎设置重新校验。server-id 与 sink.label-prefix 为本次校验使用的值；真实口令只在提交作业时注入。
            </p>
          </div>
        </el-card>
      </div>
    </div>
  </section>
</template>

<style scoped>
.flink-sql {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
}

.flink-sql-grid {
  display: grid;
  grid-template-columns: minmax(0, 0.9fr) minmax(0, 1.4fr);
  gap: var(--da-space-3);
  align-items: start;
}

.right-column {
  display: flex;
  min-width: 0;
  flex-direction: column;
  gap: var(--da-space-3);
}

.panel {
  min-width: 0;
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
  font-weight: 600;
}

.panel-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-1);
}

.panel-sub {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  font-weight: 400;
}

.flink-sql :deep(.el-select) {
  width: 100%;
}

.flink-sql :deep(.el-form-item) {
  margin-bottom: var(--da-space-2);
}

.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--da-space-2);
}

.field-note,
.hint {
  margin: var(--da-space-1) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.6;
}

.table-alert {
  margin-bottom: var(--da-space-2);
}

.capabilities {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
  margin-top: var(--da-space-2);
  padding-top: var(--da-space-2);
  border-top: 1px solid var(--da-border);
}

.cap-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-1);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.cap-label {
  color: var(--da-text);
  font-weight: 600;
}

.cap-text {
  color: var(--da-text-muted);
  line-height: 1.5;
}

.cap-empty {
  color: var(--da-text-muted);
}

.forbidden-list {
  margin: var(--da-space-1) 0 0;
  padding-left: 1.2em;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.6;
}

.result-alert {
  margin-top: var(--da-space-2);
}

.skeleton-box {
  margin-top: var(--da-space-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.skeleton-box summary {
  cursor: pointer;
  color: var(--da-text-muted);
}

.skeleton {
  margin: var(--da-space-1) 0 0;
  padding: var(--da-space-2);
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  white-space: pre-wrap;
}

.result-panel {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.result-panel :deep(.el-alert) {
  margin-bottom: var(--da-space-2);
}

.stages {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
  margin-bottom: var(--da-space-2);
}

.stage-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-1);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.stage-name {
  color: var(--da-text);
  font-weight: 600;
}

.problems h4,
.preview h4 {
  margin: 0 0 var(--da-space-1);
  font-size: var(--da-font-base);
}

.problem {
  margin-bottom: var(--da-space-2);
  padding: var(--da-space-2);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-bg-sunken);
}

.problem-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-1);
  margin-bottom: var(--da-space-1);
}

.problem-field {
  color: var(--da-text);
  font-weight: 600;
}

.problem-position {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.problem-message,
.problem-suggestion {
  margin: var(--da-space-1) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.6;
}

.problem-suggestion {
  color: var(--da-text);
}

.preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
}

.preview-head h4 {
  margin-bottom: 0;
}

.preview-sql {
  margin: var(--da-space-2) 0 0;
  padding: var(--da-space-2);
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  font-size: var(--da-font-sm);
  white-space: pre-wrap;
  word-break: break-word;
}

@media (max-width: 1100px) {
  .flink-sql-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 700px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>
