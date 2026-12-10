<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { listAuditActions, listAuditLogs } from '@/api/audit'
import OpsTabs from '@/components/OpsTabs.vue'
import { maskSensitive, maskSummary } from '@/utils/mask'
import { errorMessage } from '@/utils/feedback'
import {
  AUDIT_DEFAULT_SIZE,
  AUDIT_MAX_SIZE,
  AUDIT_RESULT_LABELS,
  actorLabel,
  type AuditLogEntry,
  type AuditLogQuery,
  type AuditResult,
  actionLabel,
} from '@/types/audit'

/**
 * 审计日志（B11）。
 *
 * 只读页面：审计一旦写入就不允许通过界面或接口修改，任何「可编辑审计」都等于没有审计。
 *
 * 两个刻意的产品选择：
 * - **不自动轮询**：审计是事后追责的场景，按条件主动查询比不停刷新更有用，
 *   也避免在大表上制造无意义负载；
 * - **空结果与出错必须区分**：把「查不到」画成空表、把「查询失败」也画成空表，
 *   会让人误以为「没发生过这事」，这在审计场景是危险的。
 */
const items = ref<AuditLogEntry[]>([])
const actions = ref<string[]>([])
const loading = ref(false)
const error = ref('')
const total = ref(0)
const page = ref(1)
const size = ref(AUDIT_DEFAULT_SIZE)

const filters = reactive({
  actor: '',
  action: '',
  objectType: '',
  objectId: '',
  result: '' as AuditResult | '',
  keyword: '',
})

/** 时间范围用 Date 承载（不预设格式），提交时转 UTC ISO，避免把本地时间当 UTC 传。 */
const timeRange = ref<[Date, Date] | null>(null)

const hasFilters = computed(() => {
  const filled = Object.values(filters).some((value) => String(value ?? '').trim() !== '')
  return filled || timeRange.value !== null
})

function buildQuery(): AuditLogQuery {
  const query: AuditLogQuery = {
    actor: filters.actor.trim(),
    action: filters.action,
    objectType: filters.objectType.trim(),
    objectId: filters.objectId.trim(),
    result: filters.result,
    keyword: filters.keyword.trim(),
    page: page.value,
    size: size.value,
  }
  if (timeRange.value) {
    query.from = timeRange.value[0].toISOString()
    query.to = timeRange.value[1].toISOString()
  }
  return query
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const result = await listAuditLogs(buildQuery())
    items.value = result.items
    total.value = result.total
    // 后端以 page/size 为准：条件变化后如果页码被夹紧，这里同步回来，避免分页器显示错位
    page.value = result.page
    size.value = result.size
  } catch (e) {
    // 保留上一次结果会让人以为「还是这些数据」，审计页宁可清空并明确报错
    items.value = []
    total.value = 0
    error.value = errorMessage(e, '审计日志查询失败')
  } finally {
    loading.value = false
  }
}

async function loadActions(): Promise<void> {
  try {
    actions.value = await listAuditActions()
  } catch {
    // 动作下拉只是便利功能，失败时退化成手工输入，不阻断查询
    actions.value = []
  }
}

function search(): void {
  page.value = 1
  void load()
}

function reset(): void {
  filters.actor = ''
  filters.action = ''
  filters.objectType = ''
  filters.objectId = ''
  filters.result = ''
  filters.keyword = ''
  timeRange.value = null
  page.value = 1
  void load()
}

function onPageChange(next: number): void {
  page.value = next
  void load()
}

function onSizeChange(next: number): void {
  size.value = Math.min(next, AUDIT_MAX_SIZE)
  page.value = 1
  void load()
}

function formatTime(value: string): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

/** 详情抽屉：列表只给摘要，完整内容（已脱敏）在这里看 */
const detailVisible = ref(false)
const selected = ref<AuditLogEntry | null>(null)

function openDetail(row: AuditLogEntry): void {
  selected.value = row
  detailVisible.value = true
}

function resultTagType(result: AuditResult): 'success' | 'danger' {
  return result === 'FAILED' ? 'danger' : 'success'
}

onMounted(async () => {
  await Promise.all([load(), loadActions()])
})
</script>

<template>
  <section class="page" data-test="audit-page">
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">运维中心 · Audit</p>
        <div class="title-row">
          <h2>审计日志</h2>
          <span class="da-count" data-test="audit-total">
            共 {{ total }} 条<template v-if="hasFilters">（已按条件筛选）</template>
          </span>
        </div>
        <p class="da-page-sub">
          记录「谁在什么时候做了什么」。操作者为<strong>系统</strong>时表示平台后台动作（调度/异步完成），
          发起人请按对象 id 关联对应创建记录。<span class="warn">审计记录只读，平台不提供任何修改或删除入口。</span>
        </p>
      </div>
      <div class="da-page-actions">
        <el-button :loading="loading" data-test="audit-refresh" @click="load">刷新</el-button>
      </div>
    </header>

    <!-- V0.3.0：审计降为运维中心子页，保留子导航 -->
    <OpsTabs />

    <!--
      筛选区从「inline 自动换行」改成显式栅格：inline 模式下 Element Plus 的
      form-item 有 18px 下边距 + 不定宽控件，8 个条件稳定折成 3 行、白吃 150px 高度。
      栅格下 1280 屏 2 行、1680 屏 1~2 行，且控件随列宽自适应（不再出现 180px 固定宽）。

      视觉上再包一层 .da-toolbar（浅底 + 发丝线 + 圆角）：8 个条件现在读作「一组筛选」，
      而不是散在页面顶部的一堆输入框。栅格布局由 .audit-filters 覆盖 toolbar 的默认 flex。
    -->
    <el-form class="da-toolbar audit-filters" @submit.prevent>
      <el-form-item label="操作者">
        <el-input
          v-model="filters.actor"
          placeholder="精确匹配，如 admin"
          clearable
          data-test="audit-actor"
          @keyup.enter="search"
        />
      </el-form-item>
      <el-form-item label="动作">
        <el-select
          v-model="filters.action"
          placeholder="全部"
          clearable
          filterable
          allow-create
          default-first-option
          data-test="audit-action"
        >
          <el-option
            v-for="item in actions"
            :key="item"
            :label="actionLabel(item)"
            :value="item"
          />
        </el-select>
      </el-form-item>
      <el-form-item label="对象类型">
        <el-input
          v-model="filters.objectType"
          placeholder="如 task / datasource"
          clearable
          data-test="audit-object-type"
          @keyup.enter="search"
        />
      </el-form-item>
      <el-form-item label="对象 id">
        <el-input
          v-model="filters.objectId"
          placeholder="精确匹配"
          clearable
          data-test="audit-object-id"
          @keyup.enter="search"
        />
      </el-form-item>
      <el-form-item label="结果">
        <el-select v-model="filters.result" placeholder="全部" clearable data-test="audit-result">
          <el-option label="成功" value="SUCCESS" />
          <el-option label="失败" value="FAILED" />
        </el-select>
      </el-form-item>
      <el-form-item label="时间范围" class="range-item">
        <el-date-picker
          v-model="timeRange"
          type="datetimerange"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          data-test="audit-time-range"
        />
      </el-form-item>
      <el-form-item label="关键字">
        <el-input
          v-model="filters.keyword"
          placeholder="详情子串"
          clearable
          data-test="audit-keyword"
          @keyup.enter="search"
        />
      </el-form-item>
      <el-form-item class="action-item">
        <el-button type="primary" :loading="loading" data-test="audit-search" @click="search">查询</el-button>
        <el-button :disabled="loading || !hasFilters" data-test="audit-reset" @click="reset">重置</el-button>
      </el-form-item>
    </el-form>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      show-icon
      :closable="false"
      class="audit-error"
      data-test="audit-error"
    />

    <section class="da-panel">
      <header class="da-panel__head">
        <span class="da-panel__title">审计记录</span>
        <span class="da-panel__hint">只读；敏感字段在详情里打码展示</span>
      </header>
      <div class="da-panel__body da-panel__body--flush">
        <el-table
          v-loading="loading"
          size="small"
          :data="items"
          class="audit-table"
          data-test="audit-table"
          empty-text="没有符合条件的审计记录"
        >
          <el-table-column label="时间" width="150">
            <template #default="{ row }">
              <span class="da-num" :title="row.createdAt">{{ formatTime(row.createdAt) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作者" width="110">
            <template #default="{ row }">
              <span data-test="audit-row-actor">{{ actorLabel(row.actor) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="动作" width="180">
            <template #default="{ row }">
              <span>{{ actionLabel(row.action) }}</span>
              <!--
                越权标记：原来是句尾一段 12px 的红色文字「越权」，混在动作名后像动作名的一部分，
                混在整行文本里很难一眼挑出来。改成 danger 底/描边的极简 tag，
                既与同列的 el-tag（结果列）同一个视觉语言，也还是「一小块红」，不抢整行。
              -->
              <el-tag
                v-if="row.result === 'FAILED' && row.action === 'ACCESS_DENIED'"
                class="denied-flag"
                type="danger"
                size="small"
                effect="plain"
              >
                越权
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="objectType" label="对象类型" width="110" />
          <el-table-column label="对象 id" width="190">
            <template #default="{ row }">
              <span class="da-mono" :title="row.objectId">{{ row.objectId || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="结果" width="84">
            <template #default="{ row }">
              <el-tag :type="resultTagType(row.result)" size="small" effect="plain">
                {{ AUDIT_RESULT_LABELS[row.result as AuditResult] }}
              </el-tag>
            </template>
          </el-table-column>
          <!--
            详情原来是 show-overflow-tooltip：追责时「谁改了哪个字段」正是必读信息，
            却必须 hover 才能看全，键盘用户更是完全拿不到。改成整格换行，宁可这一行高一点也不藏。
          -->
          <el-table-column label="详情摘要" min-width="260">
            <template #default="{ row }">
              <!-- 列表只放单行摘要：完整内容在抽屉里看，避免一行动辄 80px 把表格撑散 -->
              <span class="detail-summary" :data-test="`audit-summary-${row.id}`">
                {{ maskSummary(row.detail) || '—' }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="82">
            <template #default="{ row }">
              <el-button link type="primary" :data-test="`audit-detail-${row.id}`" @click.stop="openDetail(row)">
                详情
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <footer v-if="total > 0" class="da-panel__foot">
        <el-pagination
          class="audit-pagination"
          data-test="audit-pagination"
          background
          size="small"
          layout="total, sizes, prev, pager, next"
          :total="total"
          :current-page="page"
          :page-size="size"
          :page-sizes="[20, 50, 100, AUDIT_MAX_SIZE]"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </footer>
    </section>

    <el-drawer v-model="detailVisible" title="审计详情" size="520px" data-test="audit-detail-drawer">
      <template v-if="selected">
        <!--
          详情头改成两列定义列表（.da-kv）：原来是一张「左标签右值」的分隔线表格，
          与抽屉外表格的发丝线重复，读起来像第二张表。定义列表只剩标签/值的对齐，
          时间、id、对象这类「标识符」一律等宽，便于跨记录比对与复制。
        -->
        <dl class="da-kv detail-kv">
          <dt>时间</dt>
          <dd class="da-num">{{ formatTime(selected.createdAt) }}</dd>
          <dt>操作者</dt>
          <dd>{{ actorLabel(selected.actor) }}</dd>
          <dt>动作</dt>
          <dd>
            {{ actionLabel(selected.action) }}
            <span class="da-mono detail-code">{{ selected.action }}</span>
          </dd>
          <dt>对象</dt>
          <dd>
            {{ selected.objectType }} · <span class="da-mono">{{ selected.objectId || '—' }}</span>
          </dd>
          <dt>结果</dt>
          <dd>{{ AUDIT_RESULT_LABELS[selected.result] }}</dd>
        </dl>
        <h4>详情</h4>
        <pre class="detail-full" data-test="audit-detail-full">{{ maskSensitive(selected.detail) || '（无详情）' }}</pre>
        <p class="detail-note">
          敏感内容（口令、令牌、连接串口令）已按展示规则打码；原始记录保持不变，供授权审计使用。
        </p>
      </template>
    </el-drawer>
  </section>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
  /* App.vue 的 .app-main 已经给了页面级内边距，这里不再叠加第二层 padding */
  padding: 0;
}

.head-text {
  min-width: 0;
}

/* 面板要裁掉表格四角，否则表格的直角会顶破 12px 圆角 */
.da-panel {
  overflow: hidden;
}

.title-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

/*
 * 筛选栅格。包在 .da-toolbar 里（浅底 + 发丝线 + 圆角），
 * 这里用 grid 覆盖 toolbar 的默认 flex 排布：8 个条件在 1680 宽下只占 1~2 行。
 */
.audit-filters {
  display: grid;
  flex: none;
  grid-template-columns: repeat(auto-fit, minmax(184px, 1fr));
  gap: var(--da-space-2) var(--da-space-3);
  align-items: center;
}

.audit-filters :deep(.el-form-item) {
  margin: 0;
  min-width: 0;
}

.audit-filters :deep(.el-form-item__label) {
  padding-right: var(--da-space-2);
  font-size: var(--da-font-sm);
  line-height: var(--da-control-h);
}

.audit-filters :deep(.el-input),
.audit-filters :deep(.el-select),
.audit-filters :deep(.el-date-editor) {
  width: 100%;
}

/* 时间范围是两个日期选择器拼起来的，需要两列宽，否则「开始时间/结束时间」占位符被截断 */
.range-item {
  grid-column: span 2;
}

.action-item {
  justify-self: end;
}

.action-item :deep(.el-form-item__content) {
  justify-content: flex-end;
}

.audit-error {
  flex: none;
  margin: 0;
}

.audit-pagination {
  justify-content: flex-end;
  margin: 0;
}

/* 越权标记：只占 20px 高的一个小牌，不与动作名抢注意力 */
.denied-flag {
  margin-left: var(--da-space-1);
  vertical-align: middle;
}

.detail-summary {
  display: block;
  overflow: hidden;
  color: var(--da-text-muted);
  white-space: nowrap;
  text-overflow: ellipsis;
}

/* 详情抽屉：标签列固定宽度，值列可换行；行间距用 6px，比表格行更像"清单" */
.detail-kv {
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 6px var(--da-space-4);
  margin: 0 0 var(--da-space-4);
}

/* 动作原始码：只在详情里给，排障时能直接对着后端日志/接口文案查 */
.detail-code {
  margin-left: var(--da-space-2);
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
}

h4 {
  margin: 0 0 var(--da-space-2);
  font-size: var(--da-font-base);
  color: var(--da-text-strong);
}

/*
 * 完整详情是「原样文本」：凹陷纸面 + 发丝线 + 等宽。
 * 改之前是 el-fill-color-light 的浅灰块且没有边框，在白色抽屉里是一块没有边界的灰斑；
 * 长 JSON 与连接串混排时也分不清是页面说明还是记录内容。
 */
.detail-full {
  margin: 0;
  padding: var(--da-space-3);
  max-height: 46vh;
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  user-select: text;
}

.detail-note {
  margin: var(--da-space-2) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.warn {
  color: var(--da-warning);
}

@media (max-width: 720px) {
  .range-item {
    grid-column: span 1;
  }
  .action-item {
    justify-self: stretch;
  }
}
</style>
