<script setup lang="ts">
import { computed } from 'vue'
import type { FlinkSqlTaskSpec } from '@/types/flinkSql'
import { formatFlinkSqlExpression } from '@/utils/flinkSqlExpression'

/**
 * Flink SQL 不可变快照的只读视图。
 *
 * 当前任务详情与历史版本详情共用同一渲染，避免两处展示字段/脱敏口径漂移；
 * 只展示快照本身，不发起请求、不允许编辑。previewSql 是保存时快照，不是当前引擎设置
 * 下的实时执行计划；启动前会按当前设置重新校验。
 */
const props = defineProps<{
  spec: FlinkSqlTaskSpec
  taskName?: string
  version?: number
  checksum?: string
  createdBy?: string
  createdAt?: string
  current?: boolean
}>()

const joinText = computed(() => {
  const model = props.spec.queryModel
  if (!model) return '—'
  const conditions = model.joinConditions ?? []
  if (conditions.length === 0) return '—'
  return conditions
    .map((condition) =>
      `${model.left.alias}.${condition.leftColumn} = ${model.right.alias}.${condition.rightColumn}`,
    )
    .join(' AND ')
})

const projections = computed(() =>
  (props.spec.queryModel?.projections ?? []).map((projection, index) => ({
    key: `${projection.targetColumn}-${index}`,
    source: projection.expression
      ? formatFlinkSqlExpression(projection.expression)
      : projection.sourceAlias && projection.sourceColumn
        ? `${projection.sourceAlias}.${projection.sourceColumn}`
        : '—',
    target: projection.targetColumn,
  })),
)

const whereText = computed(() => formatFlinkSqlExpression(props.spec.queryModel?.where))

function formatTime(value?: string): string {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

function targetTable(): string {
  return props.spec.sinkTable?.includes('.')
    ? props.spec.sinkTable
    : `${props.spec.sinkDatabase}.${props.spec.sinkTable}`
}
</script>

<template>
  <section class="snapshot" data-test="flink-sql-snapshot">
    <el-descriptions :column="2" border size="small">
      <el-descriptions-item v-if="taskName" label="任务名称">{{ taskName }}</el-descriptions-item>
      <el-descriptions-item v-if="version !== undefined" label="版本">
        v{{ version }}
        <el-tag v-if="current" type="success" size="small" effect="plain">当前</el-tag>
      </el-descriptions-item>
      <el-descriptions-item label="目标表">
        <span class="da-mono">{{ targetTable() }}</span>
      </el-descriptions-item>
      <el-descriptions-item label="源表">
        <span class="da-mono">
          {{ spec.sourceDatabase }}.{{ spec.leftTable }} / {{ spec.sourceDatabase }}.{{ spec.rightTable }}
        </span>
      </el-descriptions-item>
      <el-descriptions-item v-if="checksum" label="校验和">
        <code class="da-mono snapshot-fingerprint">{{ checksum }}</code>
      </el-descriptions-item>
      <el-descriptions-item v-if="createdAt" label="创建">
        {{ createdBy || '—' }} · {{ formatTime(createdAt) }}
      </el-descriptions-item>
      <el-descriptions-item label="server-id（左 / 右）">
        <code class="da-mono">{{ spec.leftServerId }}</code> /
        <code class="da-mono">{{ spec.rightServerId }}</code>
      </el-descriptions-item>
      <el-descriptions-item label="sink.label-prefix">
        <code class="da-mono">{{ spec.labelPrefix }}</code>
      </el-descriptions-item>
    </el-descriptions>

    <div class="snapshot-block">
      <h4>用户 SQL 原文</h4>
      <pre class="snapshot-pre da-mono" data-test="flink-sql-snapshot-sql">{{ spec.sqlText }}</pre>
    </div>

    <div class="snapshot-block">
      <h4>
        保存时预览（历史快照，口令固定 ******）
        <el-tag type="info" size="small" effect="plain">保存时</el-tag>
      </h4>
      <p class="snapshot-line" data-test="flink-sql-snapshot-preview-note">
        这是版本保存时生成的计划快照，不代表当前引擎设置；校验与启动前会按当前设置重新生成计划。
      </p>
      <pre class="snapshot-pre da-mono" data-test="flink-sql-snapshot-preview">{{ spec.previewSql }}</pre>
    </div>

    <div class="snapshot-block" data-test="flink-sql-snapshot-model">
      <h4>规范化查询模型</h4>
      <p class="snapshot-line">
        左表 <code class="da-mono">{{ spec.queryModel?.left?.database }}.{{ spec.queryModel?.left?.table }}</code>
        （别名 <code class="da-mono">{{ spec.queryModel?.left?.alias }}</code>）；右表
        <code class="da-mono">{{ spec.queryModel?.right?.database }}.{{ spec.queryModel?.right?.table }}</code>
        （别名 <code class="da-mono">{{ spec.queryModel?.right?.alias }}</code>）
      </p>
      <p class="snapshot-line">INNER JOIN：<code class="da-mono">{{ joinText }}</code></p>
      <p v-if="spec.queryModel?.where" class="snapshot-line" data-test="flink-sql-snapshot-where">
        WHERE：<code class="da-mono">{{ whereText }}</code>
      </p>
      <ul class="projection-list">
        <li v-for="projection in projections" :key="projection.key">
          <code class="da-mono">{{ projection.source }}</code>
           → <code class="da-mono">{{ projection.target }}</code>
        </li>
      </ul>
    </div>

    <div class="snapshot-block" data-test="flink-sql-snapshot-fingerprints">
      <h4>结构指纹（保存时）</h4>
      <dl class="fingerprints">
        <dt>左表</dt>
        <dd><code class="da-mono">{{ spec.leftFingerprint }}</code></dd>
        <dt>右表</dt>
        <dd><code class="da-mono">{{ spec.rightFingerprint }}</code></dd>
        <dt>目标表</dt>
        <dd><code class="da-mono">{{ spec.targetFingerprint }}</code></dd>
      </dl>
    </div>
  </section>
</template>

<style scoped>
.snapshot {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
}

.snapshot-block {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-1);
}

.snapshot-block h4 {
  margin: 0;
  font-size: var(--da-font-base);
}

.snapshot-pre {
  margin: 0;
  padding: var(--da-space-2);
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  font-size: var(--da-font-sm);
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.snapshot-line {
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.6;
}

.projection-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin: 0;
  padding-left: 1.2em;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.6;
}

.snapshot-fingerprint {
  word-break: break-all;
}

.fingerprints {
  display: grid;
  grid-template-columns: 56px minmax(0, 1fr);
  gap: var(--da-space-1) var(--da-space-2);
  margin: 0;
  font-size: var(--da-font-sm);
}

.fingerprints dt {
  color: var(--da-text);
  font-weight: 600;
}

.fingerprints dd {
  margin: 0;
  min-width: 0;
  word-break: break-all;
}
</style>
