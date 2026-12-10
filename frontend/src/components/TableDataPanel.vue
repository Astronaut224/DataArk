<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { browseTableRows } from '@/api/query'
import QueryResultGrid from '@/components/QueryResultGrid.vue'
import { DEFAULT_PAGE_SIZE, PAGE_SIZES, type QueryResult } from '@/types/query'
import { errorMessage } from '@/utils/feedback'

/**
 * 表数据分页浏览。
 *
 * 为什么翻页用 OFFSET 而不是游标：这是"人肉翻几页看看"的场景，不是导出全表；
 * OFFSET 的代价在大偏移时才明显，而这里每页最多几百行、用户最多翻几十页。
 * 真要看全量请用 SQL 控制台加过滤条件（后端也有行数上限兜底）。
 */
const props = defineProps<{
  datasourceId: string
  table: string
}>()

const result = ref<QueryResult | null>(null)
const loading = ref(false)
const error = ref('')
const pageSize = ref<number>(DEFAULT_PAGE_SIZE)
const offset = ref(0)
const orderBy = ref<string | null>(null)
const order = ref<'ASC' | 'DESC'>('ASC')

const pageNumber = computed(() => Math.floor(offset.value / pageSize.value) + 1)
const canPrev = computed(() => offset.value > 0)
// 返回行数等于页大小 ⇒ 后面可能还有（多取一行的判断由后端做，这里只做保守估计）
const canNext = computed(() => (result.value?.rowCount ?? 0) >= pageSize.value)

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    result.value = await browseTableRows(props.datasourceId, props.table, {
      limit: pageSize.value,
      offset: offset.value,
      ...(orderBy.value ? { orderBy: orderBy.value, order: order.value } : {}),
    })
  } catch (cause) {
    error.value = errorMessage(cause)
    result.value = null
  } finally {
    loading.value = false
  }
}

function onPageSizeChange(size: number): void {
  pageSize.value = size
  offset.value = 0
  void load()
}

function prevPage(): void {
  offset.value = Math.max(0, offset.value - pageSize.value)
  void load()
}

function nextPage(): void {
  offset.value += pageSize.value
  void load()
}

/** 点列头：先按该列升序，再点一次降序；再点第三次取消排序（回到主键顺序）。 */
function toggleSort(columnName: string): void {
  if (orderBy.value !== columnName) {
    orderBy.value = columnName
    order.value = 'ASC'
  } else if (order.value === 'ASC') {
    order.value = 'DESC'
  } else {
    orderBy.value = null
    order.value = 'ASC'
  }
  offset.value = 0
  void load()
}

function resetSort(): void {
  orderBy.value = null
  order.value = 'ASC'
  offset.value = 0
  void load()
}

watch(() => [props.datasourceId, props.table], () => {
  offset.value = 0
  orderBy.value = null
  order.value = 'ASC'
  void load()
})

onMounted(load)

defineExpose({ reload: load, sortBy: toggleSort })
</script>

<template>
  <div class="data-panel">
    <!-- 工具条用全站 .da-toolbar：浅底 + 发丝线，与下方结果表分开，避免按钮直接漂浮在表格上方 -->
    <div class="toolbar da-toolbar">
      <el-button size="small" :loading="loading" data-test="rows-refresh" @click="load">刷新</el-button>

      <el-select
        :model-value="pageSize"
        size="small"
        class="page-size"
        data-test="rows-page-size"
        @update:model-value="onPageSizeChange"
      >
        <el-option v-for="size in PAGE_SIZES" :key="size" :label="`${size} 行/页`" :value="size" />
      </el-select>

      <el-button-group>
        <el-button size="small" :disabled="!canPrev || loading" data-test="rows-prev" @click="prevPage">
          上一页
        </el-button>
        <el-button size="small" :disabled="!canNext || loading" data-test="rows-next" @click="nextPage">
          下一页
        </el-button>
      </el-button-group>

      <span class="hint da-num" data-test="rows-page-info">
        第 {{ pageNumber }} 页 · 偏移 {{ offset }}
        <template v-if="result">· 本页 {{ result.rowCount }} 行 · {{ result.elapsedMs }} ms</template>
      </span>

      <!-- 排序是「对结果的再加工」，与左侧的翻页/页大小不是同一类动作：用 spacer 把它推到右侧 -->
      <span class="da-toolbar__spacer" />

      <el-dropdown v-if="result && result.columns.length > 0" trigger="click" @command="toggleSort">
        <el-button size="small" data-test="rows-sort-menu">排序</el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item
              v-for="column in result.columns"
              :key="column.name"
              :command="column.name"
            >
              {{ column.name }}
              <span v-if="orderBy === column.name" class="sort-mark">{{ order }}</span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button v-if="orderBy" size="small" text data-test="rows-sort-reset" @click="resetSort">
        取消排序（{{ orderBy }} {{ order }}）
      </el-button>
    </div>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      show-icon
      :closable="false"
      data-test="rows-error"
    />

    <QueryResultGrid
      :result="result"
      :loading="loading"
      empty-text="该表当前没有数据"
    />
  </div>
</template>

<style scoped>
.data-panel {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-2);
  height: 100%;
  min-height: 0;
}

/*
 * .da-toolbar 负责底色/描边/内边距，这里只补它没有的排布。
 * 工具条固定高度（flex: none），结果表吃满剩余空间并自己滚 —— 页面不再出现第二条滚动条。
 */
.toolbar {
  display: flex;
  flex: none;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.page-size {
  width: 108px;
}

/* 页信息是「读数」而不是文案：等宽数字 + 次要色，翻页时数字不会左右跳 */
.hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.sort-mark {
  margin-left: var(--da-space-1);
  color: var(--da-accent-ink);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
}
</style>
