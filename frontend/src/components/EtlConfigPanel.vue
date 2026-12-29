<script setup lang="ts">
import { computed, ref } from 'vue'
import type {
  EtlCapabilities,
  EtlConvertResult,
  EtlProblem,
  EtlTableConfig,
  EtlValidateResult,
  ExpressionNode,
} from '@/types/etl'
import { ETL_STATUS_TEXT } from '@/types/etl'
import { previewEtlImpact, validateEtl } from '@/api/etl'
import ExpressionBuilder from './ExpressionBuilder.vue'
import SqlEditor from './SqlEditor.vue'

/**
 * 单表「数据转换」面板：计算列 + 过滤条件 + 校验/试算。
 *
 * 交互约束：
 * - 表达式只通过结构化构建器产出 AST；界面**不提供 SQL 输入框**，避免让人以为支持所有 SQL；
 * - 校验结论四态照实显示，`L4_UNAVAILABLE` 必须显示"未验证"，不得显示成通过；
 * - 试算会真的查一次源库（只读、限行），所以由用户显式点按钮触发，不自动跑。
 */
const props = defineProps<{
  modelValue: EtlTableConfig
  sourceDatasourceId: string
  sinkDatasourceId: string
  sourceTable: string
  sinkTable: string
  /** 源表字段名（供构建器选择）。 */
  columns: string[]
  capabilities: EtlCapabilities | null
  /** 该表在上一版本里是否已有过滤条件（用于"改过滤"的风险提示）。 */
  hasPreviousFilter?: boolean
  /**
   * 已有任务 id（新建时没有）。影响预览要在两侧库上 COUNT，必须先有已保存的任务；
   * 新建任务时不显示该入口——此时还不存在"会被影响的目标数据"。
   */
  taskId?: string
  disabled?: boolean
  /**
   * T07：调用服务端做构建器 ↔ SQL 转换。未提供时（旧调用方/单测）退回保守的本地判定，
   * 不会在本地编造规范 SQL。
   */
  convert?: (targetMode: 'BUILDER' | 'SQL', etl: EtlTableConfig) => Promise<EtlConvertResult>
}>()

const emit = defineEmits<{
  'update:modelValue': [EtlTableConfig]
  'converted': [EtlConvertResult]
}>()

const validating = ref(false)
const impact = ref<import('@/types/etl').EtlImpactResult | null>(null)
const impactLoading = ref(false)
const impactError = ref('')
const result = ref<EtlValidateResult | null>(null)
const errorMessage = ref('')
const converting = ref(false)
const pendingConversion = ref<{ target: 'BUILDER' | 'SQL'; result: EtlConvertResult } | null>(null)
const modeError = ref('')
const modeProblems = ref<EtlProblem[]>([])

const functions = computed(() => props.capabilities?.functions.map((item) => item.name) ?? [])
const computedColumns = computed(() => props.modelValue.computedColumns ?? [])
const hasFilter = computed(() => Boolean(props.modelValue.filter?.expression))
const sampleRows = computed(() => props.capabilities?.limits.sampleRows ?? 20)
const isSqlMode = computed(() => props.modelValue.inputMode === 'SQL')
const sqlCapability = computed(() => props.capabilities?.sql ?? null)
const sqlEnabled = computed(() => sqlCapability.value?.enabled === true)
const sqlForbidden = computed(() => sqlCapability.value?.forbidden ?? [])
const sqlSyntax = computed(() =>
  sqlCapability.value?.syntax
  ?? '仅支持单表 SELECT；函数、类型与禁止项以服务端能力清单为准',
)
const sqlForbiddenText = computed(() =>
  sqlForbidden.value.map((item) => `${item.code} ${item.text}`).join('；'),
)
const sqlTableName = computed(() => props.sourceTable.split('.').pop() ?? props.sourceTable)
const sqlTables = computed(() => [sqlTableName.value])
const sqlColumnsByTable = computed(() => ({ [sqlTableName.value]: props.columns }))

function update(patchValue: Partial<EtlTableConfig>) {
  emit('update:modelValue', { ...props.modelValue, ...patchValue })
}

function addColumn() {
  update({
    computedColumns: [
      ...computedColumns.value,
      {
        sinkColumn: '',
        expression: { type: 'column', name: props.columns[0] ?? '' },
      },
    ],
  })
}

function removeColumn(index: number) {
  const next = [...computedColumns.value]
  next.splice(index, 1)
  update({ computedColumns: next })
}

function patchColumn(index: number, patchValue: Partial<{ sinkColumn: string; expression: ExpressionNode }>) {
  const next = computedColumns.value.map((column, i) =>
    i === index ? { ...column, ...patchValue } : column,
  )
  update({ computedColumns: next })
}

function toggleFilter(enabled: boolean) {
  if (!enabled) {
    update({ filter: undefined })
    return
  }
  update({
    filter: {
      expression: {
        type: 'binary',
        operator: 'GT',
        left: { type: 'column', name: props.columns[0] ?? '' },
        right: { type: 'literal', kind: 'number', value: '0' },
      },
    },
  })
}

function patchFilter(expression: ExpressionNode) {
  update({ filter: { ...(props.modelValue.filter ?? {}), expression } })
}

/**
 * 模式切换：两套定义互斥，不能在切换时静默丢掉语义。
 *
 * T07 接通后，转换候选必须来自服务端 `convert`，且只有用户确认后才 emit；
 * 转换被阻止/失败时只展示问题，原配置保持不变。
 */
async function switchMode(next: string) {
  if (props.disabled || converting.value) return
  const target = next === 'SQL' ? 'SQL' : 'BUILDER'
  const current = props.modelValue.inputMode ?? 'BUILDER'
  if (target === current) {
    pendingConversion.value = null
    modeError.value = ''
    modeProblems.value = []
    return
  }
  errorMessage.value = ''
  pendingConversion.value = null
  modeError.value = ''
  modeProblems.value = []

  if (!props.convert) {
    // 旧调用方没有服务端转换能力：只允许不丢语义的本地切换。
    if (target === 'SQL') {
      if (computedColumns.value.length > 0 || hasFilter.value) {
        errorMessage.value = '当前结构化配置非空：当前版本暂不支持自动转换为规范 SQL，已保留原配置，不会静默丢失计算列或过滤条件'
        return
      }
      update({ inputMode: 'SQL', sqlText: props.modelValue.sqlText ?? '' })
      return
    }
    if ((props.modelValue.sqlText ?? '').trim() !== '') {
      errorMessage.value = '当前 SQL 模式已有 SQL 原文：当前版本暂不支持自动重建结构化配置，已保留 SQL 原文，不会静默丢失语义'
      return
    }
    update({ inputMode: 'BUILDER', sqlText: undefined })
    return
  }

  converting.value = true
  try {
    const converted = await props.convert(target, props.modelValue)
    if (converted.problems.length > 0) {
      modeProblems.value = converted.problems
      return
    }
    if (!converted.route?.etl) {
      modeError.value = '服务端未返回可应用的转换结果，已保留原配置'
      return
    }
    pendingConversion.value = { target, result: converted }
  } catch (error) {
    const candidate = error as { message?: string }
    modeError.value = candidate?.message ?? '转换编辑方式失败，已保留原配置'
  } finally {
    converting.value = false
  }
}

function confirmConversion() {
  const pending = pendingConversion.value
  if (!pending?.result.route?.etl) return
  pendingConversion.value = null
  result.value = null
  errorMessage.value = ''
  modeError.value = ''
  modeProblems.value = []
  emit('update:modelValue', pending.result.route.etl)
  emit('converted', pending.result)
}

function cancelConversion() {
  pendingConversion.value = null
}

/** 拼校验请求：只发 AST，不发任何文本。 */
function payload(sampleTrial: boolean) {
  const base = {
    sourceDatasourceId: props.sourceDatasourceId,
    sinkDatasourceId: props.sinkDatasourceId,
    sourceTable: props.sourceTable,
    sinkTable: props.sinkTable,
    expressionAstVersion: props.modelValue.expressionAstVersion,
    sampleTrial,
    sampleLimit: sampleRows.value,
  }
  if (isSqlMode.value) {
    return {
      ...base,
      inputMode: 'SQL' as const,
      sqlText: props.modelValue.sqlText ?? '',
    }
  }
  return {
    ...base,
    computedColumns: computedColumns.value
      .filter((column) => column.sinkColumn.trim() !== '')
      .map((column) => ({ sinkColumn: column.sinkColumn.trim(), expression: column.expression })),
    filter: props.modelValue.filter?.expression
      ? { expression: props.modelValue.filter.expression }
      : undefined,
  }
}

/** 影响预览：服务端在源库/目标库各算一次 COUNT，前端只负责展示。 */
async function runImpactPreview() {
  if (!props.taskId || props.disabled) return
  impactLoading.value = true
  impactError.value = ''
  try {
    impact.value = await previewEtlImpact(props.taskId, props.sourceTable, props.modelValue)
  } catch (error) {
    // 失败必须显式说"没估算出来"，不能留一个看起来正常的空结果
    impact.value = null
    const candidate = error as { message?: string }
    impactError.value = candidate?.message ?? '影响预览失败'
  } finally {
    impactLoading.value = false
  }
}

async function runValidation(sampleTrial: boolean) {
  if (!props.sourceDatasourceId || !props.sinkDatasourceId) {
    errorMessage.value = '请先选择源数据源与目标数据源'
    return
  }
  validating.value = true
  errorMessage.value = ''
  try {
    result.value = await validateEtl(payload(sampleTrial))
    // 把后端渲染的只读文本回填到本地模型，便于保存后在列表里查看（不参与执行）
    if (result.value.columns.length && !isSqlMode.value) {
      update({
        computedColumns: computedColumns.value.map((column) => {
          const matched = result.value?.columns.find((item) => item.sinkColumn === column.sinkColumn)
          return matched ? { ...column, expressionText: matched.cdcText } : column
        }),
        expressionAstVersion: props.capabilities?.limits.astVersion ?? 1,
        filter: props.modelValue.filter
          ? { ...props.modelValue.filter, expressionText: result.value?.filter?.cdcText }
          : undefined,
      })
    }
  } catch (error) {
    const candidate = error as { message?: string }
    errorMessage.value = candidate?.message ?? '校验请求失败'
    result.value = null
  } finally {
    validating.value = false
  }
}

const statusType = computed(() => {
  if (!result.value) return 'info'
  if (result.value.status === 'PASSED') return 'success'
  if (result.value.status === 'FAILED') return 'danger'
  return 'warning'
})

const statusText = computed(() => (result.value ? ETL_STATUS_TEXT[result.value.status] : '未校验'))
</script>

<template>
  <div class="etl-panel">
    <div v-if="sqlEnabled" class="etl-panel__mode" data-test="etl-mode">
      <div>
        <p class="etl-panel__title">编辑方式</p>
        <p class="etl-panel__hint">
          SQL 模式只是现有单表 ETL 的受限输入前端；执行仍走同一套 AST、Flink CDC 与补数/核对链路。
        </p>
      </div>
      <el-radio-group
        :model-value="isSqlMode ? 'SQL' : 'BUILDER'"
        size="small"
        :disabled="disabled || converting"
        @update:model-value="switchMode(String($event))"
      >
        <el-radio-button value="BUILDER" data-test="etl-mode-builder">结构化构建器</el-radio-button>
        <el-radio-button value="SQL" data-test="etl-mode-sql">SQL 模式</el-radio-button>
      </el-radio-group>
      <span v-if="converting" class="etl-panel__muted" data-test="etl-converting">正在转换…</span>
    </div>

    <el-alert
      v-if="pendingConversion"
      type="info"
      :closable="false"
      show-icon
      class="etl-panel__convert"
      data-test="etl-convert-confirm"
      title="确认切换编辑方式"
    >
      <div class="etl-panel__convert-body">
        <p>
          将切换为
          <strong>{{ pendingConversion.target === 'SQL' ? 'SQL 模式' : '结构化构建器' }}</strong>。
          转换候选由服务端生成；保存后仍走既有校验与变更治理，不会跳过任何保存前检查。
        </p>
        <code
          v-if="pendingConversion.target === 'SQL' && pendingConversion.result.normalizedSql"
          class="etl-panel__code"
          data-test="etl-convert-sql"
        >{{ pendingConversion.result.normalizedSql }}</code>
        <div class="etl-panel__convert-actions">
          <el-button
            size="small"
            type="primary"
            data-test="etl-convert-confirm-yes"
            @click="confirmConversion"
          >
            确认切换
          </el-button>
          <el-button size="small" data-test="etl-convert-confirm-no" @click="cancelConversion">
            取消
          </el-button>
        </div>
      </div>
    </el-alert>

    <el-alert
      v-if="modeError"
      type="error"
      :closable="false"
      show-icon
      data-test="etl-mode-error"
      :title="modeError"
    />

    <el-alert
      v-if="modeProblems.length"
      type="error"
      :closable="false"
      show-icon
      data-test="etl-mode-problems"
      title="无法切换编辑方式，原配置未变"
    >
      <ul class="etl-panel__mode-problems">
        <li v-for="(problem, index) in modeProblems" :key="`${problem.code}-${index}`">
          <span class="da-mono">{{ problem.code }}</span>
          <span v-if="problem.field" class="etl-panel__field">{{ problem.field }}</span>
          <span>{{ problem.message }}</span>
          <span v-if="problem.suggestion" class="etl-panel__muted">{{ problem.suggestion }}</span>
        </li>
      </ul>
    </el-alert>

    <template v-if="!isSqlMode">
    <div class="etl-panel__head">
      <div>
        <p class="etl-panel__title">计算列</p>
        <p class="etl-panel__hint">
          表达式由结构化构建器生成并保存为 AST；右侧文本是服务端渲染的只读预览。
        </p>
      </div>
      <div class="etl-panel__actions">
        <el-button size="small" :disabled="disabled" @click="addColumn">添加计算列</el-button>
      </div>
    </div>

    <el-table v-if="computedColumns.length" :data="computedColumns" size="small" class="etl-panel__table">
      <el-table-column label="目标字段" width="180">
        <template #default="{ row, $index }">
          <el-input
            :model-value="row.sinkColumn"
            size="small"
            placeholder="目标表已有列"
            :disabled="disabled"
            @update:model-value="patchColumn($index, { sinkColumn: String($event) })"
          />
        </template>
      </el-table-column>
      <el-table-column label="表达式" min-width="420">
        <template #default="{ row, $index }">
          <ExpressionBuilder
            :model-value="row.expression"
            :columns="columns"
            :functions="functions"
            :depth="0"
            :disabled="disabled"
            @update:model-value="patchColumn($index, { expression: $event })"
          />
        </template>
      </el-table-column>
      <el-table-column label="推断类型" width="132">
        <template #default="{ row }">
          <span v-if="row.expressionText" class="da-mono">{{ row.expressionText }}</span>
          <span v-else class="etl-panel__muted">未校验</span>
        </template>
      </el-table-column>
      <el-table-column label="" width="64" align="right">
        <template #default="{ $index }">
          <el-button
            link
            type="danger"
            size="small"
            :disabled="disabled"
            @click="removeColumn($index)"
          >
            移除
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <p v-else class="etl-panel__empty">
      还没有计算列。目标列必须先在 Doris 建好——平台不会自动建列或改列。
    </p>

    <div class="etl-panel__filter">
      <div class="etl-panel__head">
        <div>
          <p class="etl-panel__title">行过滤</p>
          <p class="etl-panel__hint">
            只有满足条件的行会写入目标表。当前版本仅支持引用源表字段，不支持引用计算列。
            <strong>实测：源端某行一旦跨出条件，目标表里该行会被删除</strong>，因此不要与其它任务共用目标表。
          </p>
        </div>
        <el-switch
          :model-value="hasFilter"
          :disabled="disabled"
          active-text="启用"
          @update:model-value="toggleFilter(Boolean($event))"
        />
      </div>
      <ExpressionBuilder
        v-if="hasFilter && modelValue.filter"
        :model-value="modelValue.filter.expression"
        :columns="columns"
        :functions="functions"
        :depth="0"
        boolean-context
        :disabled="disabled"
        @update:model-value="patchFilter"
      />
      <!-- GL6：过滤带来的"被过滤掉多少行 / 失败多少行"当前没有采集。
           按 UI 规范（A8）必须写"未接入 + 原因"，不能留空让人以为一切正常。 -->
      <el-alert
        v-if="hasFilter"
        type="info"
        :closable="false"
        show-icon
        data-test="etl-filter-observability"
        title="过滤行数与失败行数当前不可观测"
        description="平台未接入 Flink 侧的行级计数指标：无法告诉你「今天被过滤掉多少行」「有多少行写失败」。请以 Doris 侧行数与核对结论为准；该限制已记录在上线门禁 GL6。"
      />
      <el-alert
        v-if="hasPreviousFilter && hasFilter"
        type="warning"
        :closable="false"
        show-icon
        class="etl-panel__warn"
        title="修改过滤条件后目标表不会自动清理"
        description="按旧规则写入、新规则已不匹配的行会留在 Doris 里（快照不会删除它们）。平台不会自动 TRUNCATE；目标表已有数据时服务端会拒绝保存。"
      />
    </div>
    </template>

    <div v-else class="etl-panel__sql" data-test="etl-sql-panel">
      <div class="etl-panel__head">
        <div>
          <p class="etl-panel__title">受限 SQL（单表 SELECT）</p>
          <p class="etl-panel__hint">
            仅支持单表 SELECT、服务端能力清单里的函数/类型与可选 WHERE；不支持 JOIN、聚合、子查询、变量与定时调度。
          </p>
        </div>
      </div>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        data-test="etl-sql-capability"
        title="SQL 模式能力边界（来自服务端能力清单）"
        :description="sqlSyntax + (sqlForbiddenText ? ' 禁止项：' + sqlForbiddenText : '')"
      />
      <SqlEditor
        :model-value="modelValue.sqlText ?? ''"
        :tables="sqlTables"
        :columns-by-table="sqlColumnsByTable"
        :default-table="sqlTableName"
        :placeholder="`SELECT id, ... FROM ${sourceTable} WHERE ...`"
        :readonly="disabled"
        data-test="etl-sql-editor"
        @update:model-value="update({ sqlText: String($event) })"
      />
      <ul v-if="sqlForbidden.length" class="etl-panel__caps" data-test="etl-sql-forbidden">
        <li v-for="item in sqlForbidden" :key="item.code">
          <span class="da-mono">{{ item.code }}</span>
          <span>{{ item.text }}</span>
        </li>
      </ul>
    </div>

    <div class="etl-panel__verify">
      <el-button size="small" :loading="validating" :disabled="disabled" @click="runValidation(false)">
        {{ isSqlMode ? '校验 SQL' : '校验表达式' }}
      </el-button>
      <el-button
        size="small"
        :loading="validating"
        :disabled="disabled"
        @click="runValidation(true)"
      >
        样本试算
      </el-button>
      <el-button
        v-if="taskId"
        size="small"
        :loading="impactLoading"
        :disabled="disabled"
        data-test="etl-impact-preview"
        @click="runImpactPreview"
      >
        影响预览
      </el-button>
      <span class="etl-panel__status">
        <el-tag :type="statusType" effect="plain" size="small">{{ statusText }}</el-tag>
      </span>
    </div>

    <el-alert v-if="errorMessage" type="error" :closable="false" show-icon :title="errorMessage" />
    <el-alert
      v-if="impactError"
      type="error"
      :closable="false"
      show-icon
      data-test="etl-impact-error"
      title="影响预览失败"
      :description="impactError + '（未估算影响，不代表没有影响）'"
    />

    <!-- 影响预览：数字全部来自服务端两侧 COUNT，前端不加工 -->
    <div v-if="impact" class="etl-panel__impact" data-test="etl-impact-result">
      <div class="etl-panel__head">
        <p class="etl-panel__title">影响预览</p>
        <el-tag
          :type="impact.risk === 'DANGER' ? 'danger' : impact.risk === 'WARN' ? 'warning' : 'info'"
          size="small"
          effect="plain"
          data-test="etl-impact-risk"
        >
          {{ impact.risk === 'DANGER' ? '会删除数据' : impact.risk === 'WARN' ? '会少同步' : impact.risk === 'UNKNOWN' ? '未估算' : '无影响' }}
        </el-tag>
      </div>
      <div class="etl-panel__impact-row">
        <span>源表总行数 <b class="da-num">{{ impact.sourceRows >= 0 ? impact.sourceRows : '未估算' }}</b></span>
        <span>满足过滤 <b class="da-num">{{ impact.matchedRows >= 0 ? impact.matchedRows : '未估算' }}</b></span>
        <span>目标现有 <b class="da-num">{{ impact.sinkRows >= 0 ? impact.sinkRows : '未估算' }}</b></span>
        <span>预计删除 <b class="da-num">{{ impact.estimated ? impact.estimatedDeleted : '未估算' }}</b></span>
      </div>
      <p class="etl-panel__hint" data-test="etl-impact-message">{{ impact.message }}</p>
    </div>

    <template v-if="result">
      <div class="etl-panel__stages">
        <div v-for="stage in result.stages" :key="stage.name" class="etl-panel__stage">
          <span class="da-dot" :class="stage.passed ? 'da-dot--ok' : stage.executed ? 'da-dot--bad' : 'da-dot--warn'" />
          <span class="etl-panel__stage-name">{{
            stage.name === 'static' ? '静态校验' : stage.name === 'compile' ? '引擎编译校验' : '样本试算'
          }}</span>
          <span class="etl-panel__muted">{{ stage.detail }}</span>
        </div>
      </div>

      <el-alert
        v-if="result.status === 'L4_UNAVAILABLE'"
        type="warning"
        :closable="false"
        show-icon
        title="该表达式没有通过真实引擎编译校验"
        description="服务端未配置 Flink CDC 依赖或校验不可用：这不等于通过，保存会被拒绝。"
      />

      <ul v-if="result.problems.length" class="etl-panel__problems">
        <li v-for="(problem, index) in result.problems" :key="index">
          <span class="da-mono">{{ problem.code }}</span>
          <span v-if="problem.field" class="etl-panel__field">{{ problem.field }}</span>
          <span v-if="problem.position" class="etl-panel__muted">位置 {{ problem.position }}</span>
          <span>{{ problem.message }}</span>
          <span class="etl-panel__suggest">建议：{{ problem.suggestion }}</span>
        </li>
      </ul>

      <div v-if="result.columns.length" class="etl-panel__preview">
        <p class="etl-panel__title">渲染预览（只读）</p>
        <div v-for="column in result.columns" :key="column.sinkColumn" class="etl-panel__preview-row">
          <span class="da-mono etl-panel__field">{{ column.sinkColumn }}</span>
          <span class="da-chip">{{ column.type }}</span>
          <span class="etl-panel__muted">CDC</span>
          <code class="etl-panel__code">{{ column.cdcText }}</code>
          <span class="etl-panel__muted">MySQL</span>
          <code class="etl-panel__code">{{ column.mysqlText }}</code>
        </div>
        <div v-if="result.filter" class="etl-panel__preview-row">
          <span class="da-mono etl-panel__field">filter</span>
          <span class="etl-panel__muted">CDC</span>
          <code class="etl-panel__code">{{ result.filter.cdcText }}</code>
          <span class="etl-panel__muted">MySQL</span>
          <code class="etl-panel__code">{{ result.filter.mysqlText }}</code>
        </div>
      </div>
      <div v-if="result.sql?.normalizedSql" class="etl-panel__preview-row" data-test="etl-sql-normalized">
        <span class="etl-panel__title">规范化 SQL</span>
        <code class="etl-panel__code">{{ result.sql.normalizedSql }}</code>
      </div>

      <div v-if="result.trial" class="etl-panel__trial">
        <p class="etl-panel__title">
          样本试算
          <span class="etl-panel__muted">（{{ result.trial.rows.length }} 行，只读查询）</span>
        </p>
        <el-alert
          v-for="(warning, index) in result.trial.warnings"
          :key="index"
          type="info"
          :closable="false"
          :title="warning"
          class="etl-panel__warn"
        />
        <el-table :data="result.trial.rows" size="small" max-height="260">
          <el-table-column label="源值" min-width="220">
            <template #default="{ row }">
              <span v-for="column in result.trial?.sourceColumns ?? []" :key="column" class="etl-panel__cell">
                <span class="etl-panel__muted">{{ column }}</span>
                <span class="da-mono">{{ row.source[column] ?? '—' }}</span>
              </span>
            </template>
          </el-table-column>
          <el-table-column :label="isSqlMode ? '输出结果' : '计算结果'" min-width="220">
            <template #default="{ row }">
              <span v-for="column in result.trial?.computedColumns ?? []" :key="column" class="etl-panel__cell">
                <span class="etl-panel__muted">{{ column }}</span>
                <span class="da-mono">{{ row.computed[column] ?? '—' }}</span>
              </span>
            </template>
          </el-table-column>
          <el-table-column label="过滤" width="100">
            <template #default="{ row }">
              <span v-if="row.filterPassed === null" class="etl-panel__muted">未启用</span>
              <el-tag v-else :type="row.filterPassed ? 'success' : 'info'" effect="plain" size="small">
                {{ row.filterPassed ? '保留' : '被过滤' }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
        <p v-if="result.trial.truncated" class="etl-panel__muted">结果已按行数上限截断，不代表全部数据。</p>
      </div>
    </template>
  </div>
</template>

<style scoped>
.etl-panel {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
}

.etl-panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--da-space-3);
}

.etl-panel__mode {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--da-space-3);
  padding-bottom: var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
}

.etl-panel__convert-body {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.etl-panel__convert-body p {
  margin: 0;
}

.etl-panel__convert-actions {
  display: flex;
  gap: var(--da-space-2);
}

.etl-panel__mode-problems {
  margin: 0;
  padding-left: var(--da-space-4);
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
}

.etl-panel__sql {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.etl-panel__caps {
  margin: 0;
  padding-left: var(--da-space-4);
  display: flex;
  flex-wrap: wrap;
  gap: var(--da-space-1) var(--da-space-3);
  font-size: var(--da-font-xs);
  color: var(--da-text-muted);
}

.etl-panel__title {
  margin: 0;
  font-size: var(--da-font-sm);
  font-weight: 600;
  color: var(--da-text-strong);
}

.etl-panel__hint {
  margin: 2px 0 0;
  font-size: var(--da-font-xs);
  color: var(--da-text-muted);
  max-width: 92ch;
}

.etl-panel__muted {
  color: var(--da-text-muted);
  font-size: var(--da-font-xs);
}

.etl-panel__empty {
  margin: 0;
  padding: var(--da-space-3);
  border: 1px dashed var(--da-border);
  border-radius: var(--da-radius-sm);
  color: var(--da-text-muted);
  font-size: var(--da-font-xs);
}

.etl-panel__filter {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  padding-top: var(--da-space-3);
  border-top: 1px solid var(--da-border);
}

.etl-panel__verify {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
}

.etl-panel__stages {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
}

.etl-panel__stage {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  font-size: var(--da-font-xs);
}

.etl-panel__stage-name {
  color: var(--da-text-strong);
  min-width: 96px;
}

.etl-panel__problems {
  margin: 0;
  padding-left: var(--da-space-4);
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
  font-size: var(--da-font-xs);
  color: var(--da-text);
}

.etl-panel__problems li {
  display: flex;
  flex-wrap: wrap;
  gap: var(--da-space-2);
}

.etl-panel__field {
  color: var(--da-text-strong);
  font-weight: 600;
}

.etl-panel__suggest {
  color: var(--da-accent-ink);
}

.etl-panel__preview,
.etl-panel__trial {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
}

.etl-panel__preview-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--da-space-2);
  font-size: var(--da-font-xs);
}

.etl-panel__code {
  font-family: var(--da-mono-font, monospace);
  font-size: var(--da-font-xs);
  color: var(--da-text);
  background: var(--da-surface-2);
  border-radius: var(--da-radius-xs);
  padding: 2px 6px;
  word-break: break-all;
}

.etl-panel__cell {
  display: inline-flex;
  gap: var(--da-space-1);
  margin-right: var(--da-space-3);
}

.etl-panel__warn {
  margin: 0;
}

.etl-panel__impact {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  padding: 10px 12px;
  background: var(--da-surface-2);
}

.etl-panel__impact-row {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-size: 12px;
  color: var(--da-text-secondary);
  margin: 6px 0;
}

.etl-panel__impact-row .da-num {
  color: var(--da-text-primary);
}
</style>
