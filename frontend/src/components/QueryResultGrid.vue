<script setup lang="ts">
import { computed, ref } from 'vue'
import type { QueryCell, QueryColumn, QueryResult } from '@/types/query'

/**
 * 查询结果表格（数据浏览与 SQL 控制台共用）。
 *
 * 四个刻意的显示选择：
 * 1. **NULL 单独渲染**（斜体灰色）：与空串 `''` 必须能区分，否则"没填"和"填了空"看起来一样；
 * 2. **不做数字转换**：后端把大数/BIGINT 转成了字符串，前端再 `Number()` 一次就会丢精度；
 * 3. **截断如实提示**：`truncated` 为真时把告警放在表格上方，不让人把前 500 行当成全部；
 * 4. **截断的单元格有非 hover 的出口**：表格里用省略号 + tooltip 快速扫读没问题，但 tooltip 只有鼠标能触发，
 *    键盘用户和触摸屏拿不到被截掉的半截值。所以每行都有「详情」入口（按钮可 Tab 聚焦），
 *    点开就是带完整值的键值表；点整行也能打开同一视图。
 */
const props = defineProps<{
  result: QueryResult | null
  loading?: boolean
  /** 空结果时的文案（表为空 vs 查询无命中，语境不同） */
  emptyText?: string
}>()

const columns = computed(() => props.result?.columns ?? [])
const rows = computed(() => props.result?.rows ?? [])
const warnings = computed(() => props.result?.warnings ?? [])

const detailVisible = ref(false)
const detailCells = ref<{ column: QueryColumn; value: QueryCell }[]>([])

/** 打开行详情：把整行按「列名 / 类型 / 完整值」摊开，不受列宽限制。 */
function openDetail(row: QueryCell[]): void {
  detailCells.value = columns.value.map((column, index) => ({
    column,
    value: row[index] ?? null,
  }))
  detailVisible.value = true
}

function isNull(cell: QueryCell): boolean {
  return cell === null
}

function display(cell: QueryCell): string {
  if (cell === null) {
    return 'NULL'
  }
  if (typeof cell === 'boolean') {
    return cell ? 'true' : 'false'
  }
  return String(cell)
}

/** 数字右对齐，其它左对齐——扫描一列数字时对齐比什么都重要。 */
function isNumericColumn(index: number): boolean {
  return rows.value.some((row) => typeof row[index] === 'number')
}
</script>

<template>
  <div class="query-grid" v-loading="loading">
    <el-alert
      v-for="warning in warnings"
      :key="warning"
      :title="warning"
      type="warning"
      show-icon
      :closable="false"
      class="grid-warning"
      data-test="query-warning"
    />

    <div v-if="result && columns.length === 0" class="da-empty" data-test="query-empty-columns">
      <p class="da-empty__title">该语句没有返回列</p>
    </div>

    <el-table
      v-else-if="columns.length > 0"
      :data="rows"
      border
      size="small"
      data-test="query-grid"
      @row-click="(row: QueryCell[]) => openDetail(row)"
    >
      <el-table-column type="index" label="#" width="48" align="right" />
      <el-table-column
        v-for="(column, index) in columns"
        :key="column.name + index"
        :label="column.name"
        :align="isNumericColumn(index) ? 'right' : 'left'"
        min-width="110"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <span v-if="isNull(row[index])" class="cell-null" data-test="cell-null">NULL</span>
          <span v-else>{{ display(row[index]) }}</span>
        </template>
        <template #header>
          <div class="column-header">
            <span class="column-name">{{ column.name }}</span>
            <span class="column-type">{{ column.type }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="完整值" width="72" align="center">
        <template #default="{ row }">
          <!-- 键盘可达的截断出口：tooltip 之外的唯一稳定获取途径 -->
          <el-button
            link
            type="primary"
            size="small"
            data-test="row-detail"
            @click.stop="openDetail(row as QueryCell[])"
          >
            详情
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <div v-else class="da-empty" data-test="query-empty">
      <p class="da-empty__title">{{ emptyText ?? '没有数据' }}</p>
    </div>

    <el-dialog v-model="detailVisible" title="行详情" width="min(680px, 94vw)" data-test="row-detail-dialog">
      <dl class="kv">
        <template v-for="item in detailCells" :key="item.column.name">
          <dt>
            {{ item.column.name }}
            <span class="kv-type">{{ item.column.type }}</span>
          </dt>
          <dd :class="{ 'is-null': item.value === null }">{{ display(item.value) }}</dd>
        </template>
      </dl>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.query-grid {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--da-space-2);
  min-height: 0;
  height: 100%;
}

.grid-warning {
  flex: none;
}

/*
 * 表格自己成为滚动容器（表头固定、表体内部滚动）。
 * 原来靠 el-table 的 height="100%"：EP 对字符串高度只设根节点 style，
 * 表体 wrapper 仍是 overflow:hidden，行多了就被硬切掉半行——数据页底部那道断口就是它。
 */
.query-grid > .el-table {
  flex: 1;
  min-height: 0;
}

.query-grid > .el-table :deep(.el-table__body-wrapper) {
  overflow: auto;
  overscroll-behavior: contain;
}

/*
 * 空态：排版交给全局 .da-empty，这里只补「它是一块结果区」的边。
 * 虚线而不是实线：没有数据时不该看起来像一张已经画好的表。
 */
.query-grid > .da-empty {
  flex: 1;
  align-self: stretch;
  min-height: 120px;
  border: 1px dashed var(--da-border);
  border-radius: var(--da-radius-sm);
}

/*
 * NULL 与空串必须一眼可分：斜体 + 占位色。
 * 这里用 --da-text-faint 而不是 --da-text-muted：NULL 不是内容，它表示「没有值」。
 */
.cell-null {
  color: var(--da-text-faint);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  font-style: italic;
}

.column-header {
  display: flex;
  flex-direction: column;
  line-height: 1.3;
}

/* 列名是标识符：等宽字体；长列名由 EP 的 show-overflow-tooltip 收口 */
.column-name {
  color: var(--da-text-strong);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
}

/* 类型是旁注：比列名再弱一档，避免双行表头把行高撑起来 */
.column-type {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-normal);
  letter-spacing: 0.02em;
}

/*
 * 行详情：列名 / 完整值两栏。
 * 不再自己设 max-height：弹窗 body 已是唯一滚动容器，内层再滚一次会出现「滚动条里的滚动条」。
 */
.kv {
  display: grid;
  grid-template-columns: minmax(120px, 30%) minmax(0, 1fr);
  gap: 0;
  margin: 0;
  overflow: hidden;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
}

.kv dt {
  padding: var(--da-space-2) var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  background: var(--da-surface-2);
  color: var(--da-text-muted);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-medium);
  overflow-wrap: anywhere;
}

.kv dd {
  margin: 0;
  padding: var(--da-space-2) var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  /* 完整值必须能整段看到：允许任意位置换行，不产生横向滚动 */
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  user-select: text;
}

.kv dd.is-null {
  color: var(--da-text-faint);
  font-style: italic;
}

.kv dt:last-of-type,
.kv dd:last-of-type {
  border-bottom: none;
}

.kv-type {
  margin-left: var(--da-space-1);
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-normal);
}
</style>
