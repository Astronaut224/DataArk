<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { updateMigrationDraft, type DraftTableInput } from '@/api/migration'
import { errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import type { MigrationView } from '@/types/task'

/**
 * 迁移报告面板：只负责展示一份解析结果（不做请求）。
 *
 * <p>展示原则：**把「能迁」和「不能迁」分开摆**，并把需要人工确认的点放在最上面，
 * 避免用户看到一个绿色勾就以为整份作业都能自动迁移。
 */
const props = defineProps<{
  record: MigrationView
}>()

const emit = defineEmits<{
  /** 用户确认用这份草稿建任务（父组件负责跳转与预填） */
  createTask: []
  /** 草稿被重算：父组件用新记录替换当前选中项 */
  saved: [record: MigrationView]
}>()

/**
 * 映射编辑态（V0.3.0 迁移向导闭环）。
 *
 * 为什么用"整体副本 + 脏标记"而不是逐字段双向绑定到 props：
 * props 是服务端事实，直接改会让"未保存的修改"和"已保存的草稿"混在一起，
 * 用户看不出自己到底改没改、也无法撤销。
 */
const editTables = ref<DraftTableInput[]>([])
const saving = ref(false)

function cloneTables(): DraftTableInput[] {
  const source = props.record.draft?.tables?.length
    ? props.record.draft.tables
    : props.record.report.tables ?? []
  return source.map((table) => ({
    sourceTable: table.sourceTable ?? '',
    sinkTable: table.sinkTable ?? '',
    columns: (table.columns ?? []).map((column) => ({
      sourceColumn: column.sourceColumn,
      sinkColumn: column.sinkColumn,
    })),
  }))
}

/*
 * 注意 watch 的是**整个 record** 而不是 record.id：
 * 草稿保存成功后父组件用新视图替换当前项，id 不变但内容变了；
 * 只 watch id 会导致"已保存却仍显示未保存"（实测踩到）。
 */
watch(() => props.record, () => {
  editTables.value = cloneTables()
}, { immediate: true })

/** 脏标记：与初始快照逐字段比对，避免"点一下输入框就算改过" */
const baseline = computed(() => JSON.stringify(cloneTablesFrom(props.record)))
const dirty = computed(() => JSON.stringify(editTables.value) !== baseline.value)

function cloneTablesFrom(record: MigrationView): DraftTableInput[] {
  const source = record.draft?.tables?.length ? record.draft.tables : record.report.tables ?? []
  return source.map((table) => ({
    sourceTable: table.sourceTable ?? '',
    sinkTable: table.sinkTable ?? '',
    columns: (table.columns ?? []).map((column) => ({
      sourceColumn: column.sourceColumn,
      sinkColumn: column.sinkColumn,
    })),
  }))
}

function removeColumn(tableIndex: number, columnIndex: number): void {
  editTables.value[tableIndex]?.columns.splice(columnIndex, 1)
}

function resetEdits(): void {
  editTables.value = cloneTables()
}

async function saveDraft(): Promise<void> {
  saving.value = true
  try {
    const updated = await updateMigrationDraft(props.record.id, editTables.value)
    notifySuccess('草稿已按当前映射重算')
    emit('saved', updated)
  } catch (cause) {
    notifyError(errorMessage(cause, '保存草稿失败'))
  } finally {
    saving.value = false
  }
}

/** 没有可用表映射时不允许一键建任务：空草稿建出来的任务没有意义。 */
const canCreateTask = computed(() => {
  // 有未保存修改时不允许建任务：否则会用旧草稿建出与眼前映射不一致的任务
  if (dirty.value) {
    return false
  }
  const tables = props.record.draft?.tables?.length ? props.record.draft.tables : props.record.report.tables ?? []
  return tables.length > 0 && tables.every((table) => !!table.sinkTable)
})

const formatSize = (bytes: number): string => {
  if (bytes < 1024) {
    return `${bytes} B`
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`
  }
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

/**
 * 列映射拆成一个个三元组。
 *
 * 原来把 60 多列拼成一个逗号长串塞进一个 cell，结果是一条横贯全屏、必须靠横向滚动才看得完的
 * 文字墙——恰恰是「表字段是否都能迁过去」这件事最重要的地方。拆成 chip 后按容器宽度自动换行。
 */
/** 摘要条：一眼看清规模，而不是先读几十行映射 */
const summary = computed(() => {
  const report = props.record.report
  const tables = report.tables ?? []
  const columns = tables.reduce((sum, table) => sum + (table.columns?.length ?? 0), 0)
  const unsupported = (report.steps ?? []).filter((step) => !step.supported).length
  return [
    { key: 'steps', label: '步骤', value: `${report.stepCount}`, hint: `不支持 ${unsupported}` },
    { key: 'tables', label: '可迁移表', value: `${tables.length}`, hint: '' },
    { key: 'columns', label: '字段映射', value: `${columns}`, hint: '条' },
    { key: 'warn', label: '告警', value: `${(report.warnings ?? []).length}`, hint: '' },
  ]
})

/**
 * 「需人工确认」问题清单。
 *
 * 把三类来源合并成一处：解析告警、不支持/降级的步骤、映射里标记 needsManualFix 的表。
 * 每条都带「影响 + 建议」，因为只说"有问题"等于没说——用户不知道该改哪里。
 */
interface IssueItem {
  id: string
  kind: 'warning' | 'step' | 'table'
  title: string
  impact: string
  action: string
  /** 可定位到映射表的第几行；undefined 表示这条问题没有对应的表映射 */
  tableIndex?: number
}

const issues = computed<IssueItem[]>(() => {
  const report = props.record.report
  const items: IssueItem[] = []

  ;(report.warnings ?? []).forEach((warning, index) => {
    items.push({
      id: `warn-${index}`,
      kind: 'warning',
      title: warning,
      impact: '该配置未能自动识别，迁移结果可能不完整',
      action: '按原始 KTR/KJB 核对对应步骤，必要时手工补全建任务参数',
    })
  })

  ;(report.steps ?? [])
    .filter((step) => !step.supported)
    .forEach((step, index) => {
      items.push({
        id: `step-${index}`,
        kind: 'step',
        title: `${step.name}（${step.type}）`,
        impact: step.reason || '该组件不在可迁移范围内，不会被转换成平台任务的一部分',
        action: '确认这一步骤是否影响数据正确性；若关键，请在 Doris 侧补等价逻辑',
      })
    })

  ;(report.tables ?? []).forEach((table, index) => {
    if (!table.needsManualFix) {
      return
    }
    items.push({
      id: `table-${index}`,
      kind: 'table',
      title: `表映射需确认：${table.sourceTable || '(未识别)'} → ${table.sinkTable || '(未填写)'}`,
      impact: '目标库/表名或字段映射可能不完整，直接建任务会失败或写错位置',
      action: '点「定位」跳到下方对应行，补全目标表名与字段后再生成任务草稿',
      tableIndex: index,
    })
  })

  return items
})

/**
 * 已人工确认并忽略的问题。
 *
 * 只存在组件内存里：这是"这一屏我要少看两条"的临时视图状态，
 * 不是对迁移结论的持久修改——把它写库会让下一个人看不到真实告警。
 */
const ignored = ref<Set<string>>(new Set())
const highlightIndex = ref<number | null>(null)
const tablesRef = ref<{ $el?: HTMLElement } | null>(null)
let highlightTimer: number | undefined

const visibleIssues = computed(() => issues.value.filter((issue) => !ignored.value.has(issue.id)))

function ignoreIssue(issue: IssueItem): void {
  const next = new Set(ignored.value)
  next.add(issue.id)
  ignored.value = next
}

function restoreIssues(): void {
  ignored.value = new Set()
}

/** 定位到映射表对应行：滚动 + 高亮 2 秒（高亮会自己消失，不需要手动清除） */
function locateIssue(issue: IssueItem): void {
  if (issue.tableIndex === undefined) {
    return
  }
  highlightIndex.value = issue.tableIndex
  const host = tablesRef.value?.$el as HTMLElement | undefined
  const row = host?.querySelectorAll('.el-table__body tbody tr')[issue.tableIndex] as HTMLElement | undefined
  // jsdom 里没有 scrollIntoView：存在才调，避免组件测试直接抛错
  row?.scrollIntoView?.({ behavior: 'smooth', block: 'center' })
  if (highlightTimer) {
    window.clearTimeout(highlightTimer)
  }
  highlightTimer = window.setTimeout(() => {
    highlightIndex.value = null
  }, 2000)
}

/** 给目标行加高亮类（el-table 的 row-class-name 回调） */
function rowClassName(payload: { rowIndex: number }): string {
  return payload.rowIndex === highlightIndex.value ? 'row-highlight' : ''
}

onUnmounted(() => {
  if (highlightTimer) {
    window.clearTimeout(highlightTimer)
  }
})

</script>

<template>
  <div class="report" data-test="migration-report">
    <!--
      报告头：作业名 + 结论标签，第二行是规模元信息，右侧是页面级主操作。
      改之前标题、标签、元信息、按钮挤在同一条 baseline 上，长作业名会把按钮挤到下一行，
      用户扫一眼分不清「这份文件叫什么」和「它能不能自动迁」。
    -->
    <div class="report-head">
      <div class="report-head__text">
        <div class="report-head__title">
          <h3>{{ props.record.report.kettleName || props.record.fileName }}</h3>
          <el-tag :type="props.record.migratable ? 'success' : 'warning'" size="small" effect="plain">
            {{ props.record.migratable ? '可自动迁移' : '需人工确认' }}
          </el-tag>
        </div>
        <span class="hint">
          {{ props.record.report.stepCount }} 步 · 不支持 {{ props.record.unsupported }} 步 ·
          表映射 {{ props.record.report.tables.length }} 个 · {{ formatSize(props.record.fileSize) }}
        </span>
      </div>
      <el-tooltip
        :disabled="canCreateTask"
        content="草稿里没有完整的表映射（缺目标表），请先人工补全后再建任务"
      >
        <span class="create-wrap">
          <el-button
            type="primary"
            size="small"
            :disabled="!canCreateTask"
            data-test="migration-create-task"
            @click="emit('createTask')"
          >
            按草稿建任务
          </el-button>
        </span>
      </el-tooltip>
    </div>

    <div class="report-body">
      <!--
        摘要条：一条带竖分隔线的「事实带」，而不是四个各自描边的盒子。
        原来 4 个圆角盒子并排，看起来像 4 张可点的卡片（其实不可点），
        而且边框数量翻倍，把页面上真正的层级（报告头 / 问题 / 表格）压平了。
      -->
      <div class="summary-strip" data-test="migration-summary">
        <div
          v-for="item in summary"
          :key="item.key"
          class="summary-item"
          :class="{ 'is-hot': item.key === 'warn' && item.value !== '0' }"
        >
          <span class="summary-label">{{ item.label }}</span>
          <span class="summary-value da-num">
            {{ item.value }}<span v-if="item.hint" class="summary-hint">{{ item.hint }}</span>
          </span>
        </div>
      </div>

      <!-- 需人工确认：可逐条定位，而不是散落在一堆映射里 -->
      <el-collapse v-if="issues.length" class="issues" data-test="migration-issues">
        <el-collapse-item :name="'issues'" :title="`需人工确认（${issues.length} 项）`">
          <ul class="issue-list">
            <li
              v-for="issue in visibleIssues"
              :key="issue.id"
              class="issue"
              :data-test="`migration-issue-${issue.id}`"
            >
              <!--
                严重度只用「点」表达：一条问题的类别（告警/不支持步骤/映射待确认）
                已经由后面的文字标签说清楚了，再把整条涂成橙色或红色只会让人不敢往下读。
              -->
              <span class="issue-sev" aria-hidden="true">
                <i class="da-dot" :class="issue.kind === 'step' ? 'da-dot--bad' : 'da-dot--warn'" />
              </span>
              <div class="issue-body">
                <div class="issue-head">
                  <el-tag size="small" type="warning" effect="plain">
                    {{ issue.kind === 'warning' ? '解析告警' : issue.kind === 'step' ? '不支持步骤' : '映射待确认' }}
                  </el-tag>
                  <span class="issue-title">{{ issue.title }}</span>
                </div>
                <div class="issue-hint">影响：{{ issue.impact }}</div>
                <div class="issue-hint">处理：{{ issue.action }}</div>
              </div>
              <div class="issue-actions">
                <el-button
                  v-if="issue.tableIndex !== undefined"
                  link
                  type="primary"
                  size="small"
                  :data-test="`migration-issue-locate-${issue.id}`"
                  @click="locateIssue(issue)"
                >定位</el-button>
                <el-button
                  link
                  size="small"
                  :data-test="`migration-issue-ignore-${issue.id}`"
                  @click="ignoreIssue(issue)"
                >已确认，忽略</el-button>
              </div>
            </li>
          </ul>
          <p v-if="ignored.size" class="issue-restore">
            已忽略 {{ ignored.size }} 项（仅影响本次查看，迁移结论未改变）
            <el-button link type="primary" size="small" data-test="migration-issue-restore" @click="restoreIssues">
              恢复显示
            </el-button>
          </p>
          <p v-if="!visibleIssues.length" class="issue-restore" data-test="migration-issue-all-ignored">
            所有问题都已标记为已确认。
          </p>
        </el-collapse-item>
      </el-collapse>

      <el-alert
        v-if="props.record.report.warnings.length"
        type="warning"
        :closable="false"
        show-icon
        class="warnings"
        data-test="migration-warnings"
      >
        <template #title>需要人工确认（{{ props.record.report.warnings.length }} 项）</template>
        <ul class="warning-list">
          <li v-for="(warning, index) in props.record.report.warnings" :key="index">{{ warning }}</li>
        </ul>
      </el-alert>

      <!--
        段落标题做成「小号宽字距标签」而不是 h4 粗体块：
        报告里有三段并列内容（步骤 / 映射 / 草稿），用同样的粗体 h4 会把页面切成三等份，
        反而看不出哪一段是主体。表格自带发丝线，段落之间只靠间距与标签区分。
      -->
      <section class="section">
        <h4 class="section-title">步骤支持情况</h4>
        <el-table :data="props.record.report.steps" size="small" data-test="migration-steps">
          <el-table-column label="步骤" prop="name" min-width="140" />
          <el-table-column label="类型" prop="type" width="150" />
          <el-table-column label="可迁移" width="80">
            <template #default="{ row }">
              <el-tag :type="row.supported ? 'success' : 'danger'" size="small">
                {{ row.supported ? '支持' : '不支持' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="原因" min-width="220">
            <template #default="{ row }">{{ row.reason || '-' }}</template>
          </el-table-column>
        </el-table>
      </section>

      <!--
        表映射草稿：目标表可直接改，列映射可就地改名/删除，改完保存会重算草稿。
        「脏」提示与保存动作集中到面板底部的固定条（见 .edit-bar），
        而不是夹在标题与表格之间——原来那条横条插在表格上方，加一行字段就滚出视口，
        用户改完最后一列时看不到「有未保存的修改」。
      -->
      <section class="section">
        <h4 class="section-title">表映射草稿</h4>
        <el-table
          ref="tablesRef"
          :data="editTables"
          size="small"
          data-test="migration-tables"
          :row-class-name="rowClassName"
        >
          <el-table-column label="源表" width="180">
            <template #default="{ row }">
              <span class="da-mono">{{ row.sourceTable || '（未识别）' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="目标库.表（可编辑）" width="220">
            <template #default="{ row, $index }">
              <el-input
                v-model="row.sinkTable"
                size="small"
                placeholder="如 ods.orders"
                :data-test="`migration-sink-${$index}`"
              />
            </template>
          </el-table-column>
          <el-table-column label="列映射" min-width="300">
            <template #default="{ row, $index }">
              <div v-if="row.columns.length" class="map-chips">
                <span
                  v-for="(pair, columnIndex) in row.columns"
                  :key="`${pair.sourceColumn}-${columnIndex}`"
                  class="map-chip editable"
                  :class="{
                    renamed: pair.sourceColumn !== pair.sinkColumn,
                    unmapped: !pair.sinkColumn,
                  }"
                >
                  <span class="chip-src">{{ pair.sourceColumn }}</span>
                  <span class="chip-arrow">→</span>
                  <el-input
                    v-model="pair.sinkColumn"
                    size="small"
                    class="chip-input"
                    :data-test="`migration-column-${$index}-${columnIndex}`"
                  />
                  <button
                    type="button"
                    class="chip-remove"
                    :aria-label="`删除列映射 ${pair.sourceColumn}`"
                    :data-test="`migration-remove-column-${$index}-${columnIndex}`"
                    @click="removeColumn($index, columnIndex)"
                  >×</button>
                </span>
              </div>
              <span v-else class="hint">（没有列映射，建任务会失败）</span>
            </template>
          </el-table-column>
        </el-table>
      </section>

      <section v-if="props.record.report.draft" class="draft">
        <h4 class="section-title">TaskSpec 草稿</h4>
        <p class="hint">
          草稿不会自动创建任务：请到「同步任务」按草稿填写数据源与表映射后保存（仍会走校验与版本化）。
        </p>
        <ul class="notes">
          <li v-for="(note, index) in props.record.report.draft.notes" :key="index">{{ note }}</li>
        </ul>
        <el-collapse>
          <el-collapse-item title="查看草稿 JSON" name="draft">
            <pre class="json" data-test="migration-draft">{{ JSON.stringify(props.record.report.draft, null, 2) }}</pre>
          </el-collapse-item>
        </el-collapse>
      </section>
    </div>

    <!--
      草稿动作条 = 面板的 __foot：贴在面板底部，并在滚动时钉在视口下沿。
      之所以要钉住：映射表可以有几十行，改到最后一列时「有未保存的修改 / 撤销 / 保存」必须还在手边；
      之前它固定在表格上方，长表格里保存按钮根本不在视野内（用户直接离开了页面，改动丢失）。
      视觉上只用浅暖底 + 一条上方发丝线 + 一个「有未保存的修改」标签：
      它是「等你确认」，不是「出错了」，所以不铺警示色块。
    -->
    <div class="edit-bar" data-test="migration-edit-bar">
      <span class="hint edit-bar__hint">
        目标表与列映射可直接修改；保存后草稿会按当前映射重算（原始解析结果保留）。
      </span>
      <span class="edit-actions">
        <el-tag v-if="dirty" size="small" type="warning" effect="plain" data-test="migration-dirty">
          有未保存的修改
        </el-tag>
        <el-button
          v-if="dirty"
          size="small"
          data-test="migration-reset"
          @click="resetEdits"
        >撤销修改</el-button>
        <el-button
          type="primary"
          size="small"
          :loading="saving"
          :disabled="!dirty"
          data-test="migration-save-draft"
          @click="saveDraft"
        >保存并重算草稿</el-button>
      </span>
    </div>
  </div>
</template>

<style scoped>
/*
 * 报告 = 一块面板：头 / 体 / 脚三段。
 * 刻意不给 .report 加 overflow: hidden —— 底部的动作条要 position: sticky，
 * 祖先一旦裁切滚动，sticky 会失效（等于没做）。
 */
.report {
  display: flex;
  flex-direction: column;
  /* 报告是 grid 的第二个子项：不给 min-width:0，el-table 的最小内容宽会把整页撑出横向滚动 */
  min-width: 0;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-lg);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-xs);
}

.report-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--da-space-3);
  flex-wrap: wrap;
  padding: 10px var(--da-space-4);
  border-bottom: 1px solid var(--da-border);
}

.report-head__text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.report-head__title {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  min-width: 0;
}

.report-head h3 {
  margin: 0;
  font-size: var(--da-font-md);
  font-weight: var(--da-weight-semibold);
  line-height: 1.35;
  color: var(--da-text-strong);
  overflow-wrap: anywhere;
}

.create-wrap {
  display: inline-flex;
  flex: none;
}

.report-body {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
  min-width: 0;
  padding: var(--da-space-3) var(--da-space-4) var(--da-space-4);
}

/* ── 摘要事实带 ─────────────────────────────────────────────── */
/*
 * 一条外框 + 三条竖分隔线：读起来是「同一组指标」，而不是四张可点的卡片。
 * 底色用 --da-surface-2（表头同色），让它在白色面板里退后一层，不与下面的表格争层级。
 */
.summary-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  overflow: hidden;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface-2);
}

.summary-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
  padding: 7px var(--da-space-3) 8px;
  border-right: 1px solid var(--da-border);
}

.summary-item:last-child {
  border-right: 0;
}

.summary-label {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  letter-spacing: 0.04em;
  line-height: 1.4;
}

.summary-value {
  display: flex;
  align-items: baseline;
  gap: var(--da-space-1);
  color: var(--da-text-strong);
  font-size: var(--da-font-lg);
  font-weight: var(--da-weight-semibold);
  line-height: 1.2;
  letter-spacing: var(--da-tracking-tight);
}

/* 告警不为 0 才上色：0 条告警不该和「不支持步骤」抢注意力 */
.summary-item.is-hot .summary-value {
  color: var(--da-warning);
}

.summary-hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-normal);
  letter-spacing: 0;
}

/* ── 问题清单 ───────────────────────────────────────────────── */
.issues {
  border-top: 0;
  border-bottom: 0;
}

/*
 * 折叠头默认 48px（EP 的 --el-collapse-header-height），在报告这种密集面板里太高：
 * 它只是「展开/收起这条清单」的开关，不是一行内容。压到 34px 与全站控件同高，
 * 一屏能多看到一条问题（这里正是最需要一眼看全的地方）。
 */
.issues :deep(.el-collapse-item__header),
.draft :deep(.el-collapse-item__header) {
  height: 34px;
  line-height: 34px;
}

.issue-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

/* 三列：严重度点 | 正文（标题 + 影响 + 处理） | 动作 */
.issue {
  display: grid;
  grid-template-columns: 7px minmax(0, 1fr) auto;
  gap: var(--da-space-2);
  align-items: start;
  padding: var(--da-space-2) 0;
  border-bottom: 1px solid var(--da-border);
}

.issue:last-child {
  border-bottom: 0;
}

.issue-sev {
  display: flex;
  align-items: center;
  height: 21px;
}

.issue-body {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.issue-head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  min-width: 0;
}

.issue-title {
  color: var(--da-text-strong);
  font-size: var(--da-font-base);
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.issue-hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.5;
}

.issue-actions {
  display: flex;
  gap: var(--da-space-1);
  flex: none;
  align-items: flex-start;
}

.issue-restore {
  margin: var(--da-space-2) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

/*
 * 定位后的行高亮：2 秒自动消失，不需要用户手动取消。
 * 这里保留 !important 是有原因的：base.css 的表格行 hover 规则是双类写法
 * （`.el-table.el-table .el-table__body tr:hover > td.el-table__cell`，优先级 0,5,0），
 * 而 scoped 样式又只能通过 :deep 命中单元格；不加 !important，鼠标一划过高亮就被 hover 底盖掉，
 * 「定位」这个动作就失效了。这是全文件唯一保留的一处 !important。
 */
:deep(.row-highlight) {
  background: var(--da-accent-soft) !important;
}

:deep(.row-highlight > td.el-table__cell) {
  border-top: 1px solid var(--da-accent-line);
  border-bottom: 1px solid var(--da-accent-line);
}

:deep(.row-highlight > td.el-table__cell:first-child) {
  box-shadow: inset 2px 0 0 var(--da-accent);
}

/* ── 表格与段落 ─────────────────────────────────────────────── */
/*
 * 面板里直接铺 EP 表格时，去掉描边的表格会像一张截图贴在白纸上；
 * 给它一层发丝线与圆角，和全站「纸 + 线」的语言对齐（同 base.css 里 .da-fill > .el-table 的做法）。
 */
.report-body :deep(.el-table.el-table) {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  overflow: hidden;
  box-shadow: none;
}

.section {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}

/* 段落标签：小号、宽字距、次要色——它是「这一段的标题」，不是「第二个页面标题」 */
.section-title {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-wide);
  line-height: 1.4;
}

.hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.warnings {
  margin: 0;
}

.warning-list {
  margin: 2px 0 0;
  padding-left: 18px;
  font-size: var(--da-font-sm);
  line-height: var(--da-line);
}

.warning-list li + li {
  margin-top: 2px;
}

/* ── 列映射 chip ────────────────────────────────────────────── */
.map-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  padding: 1px 0;
}

/*
 * chip = 一行「源列 → 目标列（可编辑） + 删除」。
 * 原来是无边框的浅底内联块，一列一行读起来像一串没有边界的代码；
 * 加上发丝线与等宽字体后，60 多个字段映射才扫得动：先看有没有琥珀色（改名过的），
 * 再看有没有虚线（目标列是空的）。
 */
.map-chip {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  height: 24px;
  padding: 0 2px 0 7px;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-surface-2);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: 1;
  white-space: nowrap;
}

.chip-src {
  color: var(--da-text);
}

.chip-arrow {
  color: var(--da-text-faint);
}

/* 源列名 ≠ 目标列名：重命名是最容易出问题、也最难在长列表里被发现的一类改动 */
.map-chip.renamed {
  border-color: var(--da-accent-line);
  background: var(--da-accent-soft);
}

.map-chip.renamed .chip-src {
  color: var(--da-accent-ink);
}

/*
 * 目标列为空 = 这一列还没有落点，建任务必然失败。
 * 用虚线框 + 警示浅底与「改过名」区分开：一个是「你改过，确认一下」，一个是「还缺东西」。
 * 放在 .renamed 之后：空目标列同时满足两个条件时，优先显示「未映射」。
 */
.map-chip.unmapped {
  border-style: dashed;
  border-color: var(--da-warning);
  background: var(--da-warning-soft);
}

.chip-input {
  width: 92px;
}

/* 输入框在 chip 内部退掉边框与底色，只留文本，hover/聚焦时再给一圈描边 */
.chip-input :deep(.el-input__wrapper) {
  padding: 0 var(--da-space-1);
  background: transparent;
  box-shadow: none;
}

.chip-input :deep(.el-input__wrapper:hover) {
  box-shadow: 0 0 0 1px var(--da-border-strong) inset;
}

.chip-input :deep(.el-input__wrapper.is-focus) {
  box-shadow: 0 0 0 1px var(--da-accent-ink) inset;
}

.chip-input :deep(.el-input__inner) {
  height: 20px;
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  color: var(--da-text-strong);
}

.chip-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  padding: 0;
  border: 0;
  border-radius: var(--da-radius-xs);
  background: transparent;
  color: var(--da-text-faint);
  font-size: 13px;
  line-height: 1;
  cursor: pointer;
  transition: background-color var(--da-dur-fast) var(--da-ease), color var(--da-dur-fast) var(--da-ease);
}

.chip-remove:hover {
  background: var(--da-danger-soft);
  color: var(--da-danger);
}

/* ── 草稿段 ─────────────────────────────────────────────────── */
.notes {
  margin: 0;
  padding-left: 18px;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line);
}

.json {
  margin: 0;
  max-height: 320px;
  padding: var(--da-space-2);
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  line-height: 1.55;
}

/* ── 面板脚：草稿动作条 ─────────────────────────────────────── */
.edit-bar {
  position: sticky;
  bottom: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  padding: 8px var(--da-space-4);
  border-top: 1px solid var(--da-border);
  border-radius: 0 0 var(--da-radius-lg) var(--da-radius-lg);
  background: var(--da-surface-2);
}

.edit-bar__hint {
  flex: 1 1 220px;
  min-width: 0;
  line-height: 1.45;
}

.edit-actions {
  display: flex;
  gap: var(--da-space-2);
  align-items: center;
  flex: none;
}

/* 窄屏：动作条换行，主按钮仍然在最右（换行后靠右对齐） */
.edit-actions {
  margin-left: auto;
}

@media (max-width: 720px) {
  .summary-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .summary-item:nth-child(2n) {
    border-right: 0;
  }

  .summary-item:nth-child(-n + 2) {
    border-bottom: 1px solid var(--da-border);
  }
}
</style>
