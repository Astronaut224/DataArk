<script setup lang="ts">
import { computed } from 'vue'
import { notifyError, notifySuccess } from '@/utils/feedback'
import type {
  BinlogCheck,
  BinlogSeverity,
  CdcReadiness,
  ConnectionTestResult,
  GrantState,
  ProbeStatus,
  PrivilegeCheck,
} from '@/types/datasource'

const props = defineProps<{
  result: ConnectionTestResult | null
  targetLabel?: string
}>()

const statusTagType: Record<ProbeStatus, 'success' | 'warning' | 'danger' | 'info'> = {
  PASS: 'success',
  WARN: 'warning',
  FAIL: 'danger',
  SKIPPED: 'info',
}
const statusLabel: Record<ProbeStatus, string> = {
  PASS: '通过',
  WARN: '需处理',
  FAIL: '失败',
  SKIPPED: '跳过',
}

const grantStateLabel: Record<GrantState, string> = {
  GRANTED: '已具备',
  MISSING: '缺失',
  UNKNOWN: '无法判定',
}
const grantStateTag: Record<GrantState, 'success' | 'danger' | 'info'> = {
  GRANTED: 'success',
  MISSING: 'danger',
  UNKNOWN: 'info',
}

const severityLabel: Record<BinlogSeverity, string> = {
  OK: '正常',
  WARNING: '建议',
  BLOCKER: '阻断',
  UNKNOWN: '未读到',
}
const severityTag: Record<BinlogSeverity, 'success' | 'warning' | 'danger' | 'info'> = {
  OK: 'success',
  WARNING: 'warning',
  BLOCKER: 'danger',
  UNKNOWN: 'info',
}

const alertType = computed(() => (props.result?.success ? 'success' : 'error'))
const readiness = computed<CdcReadiness | null>(() => props.result?.cdcReadiness ?? null)
/** 有 WARN 步骤时即使 success 也要显眼提示，不能只靠绿色的“连接测试通过” */
const hasWarn = computed(() => (props.result?.steps ?? []).some((step) => step.status === 'WARN'))
/** 账号未知 / 无法生成脚本时，给出手工处理说明；完整基线已满足时不会误报。 */
const grantUnavailable = computed(() => {
  const value = readiness.value
  if (!value || value.grantScript) {
    return false
  }
  return value.notes.some((note) => note.includes('无法生成') || note.includes('CURRENT_USER'))
})

async function copyGrantScript(): Promise<void> {
  try {
    const text = readiness.value?.grantScript ?? ''
    if (!text) {
      throw new Error('grant script unavailable')
    }
    if (!navigator.clipboard?.writeText) {
      throw new Error('clipboard unavailable')
    }
    await navigator.clipboard.writeText(text)
    notifySuccess('完整授权 SQL 已复制')
  } catch {
    notifyError('复制失败，请手动选中文本复制')
  }
}

function privilegeRows(): PrivilegeCheck[] {
  return readiness.value?.privileges ?? []
}

function binlogRows(): BinlogCheck[] {
  return readiness.value?.binlogChecks ?? []
}
</script>

<template>
  <el-card v-if="result" class="test-result" shadow="never" data-test="test-result">
    <template #header>
      <div class="result-header">
        <span class="result-title">
          连接测试结果
          <span v-if="targetLabel" class="result-target">{{ targetLabel }}</span>
        </span>
        <span class="result-time">{{ new Date(result.checkedAt).toLocaleString('zh-CN', { hour12: false }) }}</span>
      </div>
    </template>

    <!--
      结论行：原来是一条整宽的 el-alert，浅绿 / 浅红铺满两行。
      一屏里出现两块彩色底时，「通过」与「需处理」的差异反而被面积差稀释；
      这里只让 7px 圆点带颜色，结论文字用正文色加粗，状态仍然一眼可辨。
    -->
    <div class="verdict" :class="`verdict--${hasWarn && result.success ? 'warning' : alertType}`">
      <i class="da-dot" aria-hidden="true" />
      <span class="verdict-text" data-test="test-summary">{{ result.summary }}</span>
    </div>

    <!--
      探针步骤：紧凑对齐列表（点 / 步骤 / 结论 / 说明 / 耗时）。
      原来用 el-table 时，四五个步骤也要 34px 表头 + 外框 + 斑马底，
      而这几列根本没有排序或选中需求；换成列表后同样的信息少了将近一半高度。
    -->
    <ul class="steps" data-test="test-steps">
      <li
        v-for="(step, index) in result.steps"
        :key="index"
        class="step"
        :class="`step--${statusTagType[step.status as ProbeStatus]}`"
      >
        <i class="da-dot step-dot" aria-hidden="true" />
        <span class="step-name">{{ step.name }}</span>
        <span class="step-status">{{ statusLabel[step.status as ProbeStatus] }}</span>
        <span class="step-detail">{{ step.detail }}</span>
        <span class="step-time da-num">{{ step.durationMs }} ms</span>
      </li>
    </ul>

    <!-- CDC 就绪报告：权限逐条 + binlog 逐项 + 可复制的 GRANT 语句 -->
    <section v-if="readiness" class="cdc" data-test="cdc-readiness">
      <h4 class="cdc-title">CDC 前置条件（权限 / binlog 配置）</h4>

      <!--
        阻断项原来是 el-alert + 内置图标 + 浅黄底：一个「结论」被做成了「告警」。
        现在是一条发丝线框 + 左侧 2px 危险色竖轨，信息一条不少，但不再用底色喊话。
      -->
      <div v-if="readiness.blockers.length" class="blockers" data-test="cdc-blockers">
        <p class="blockers-title">
          <i class="da-dot da-dot--bad" aria-hidden="true" />
          有 {{ readiness.blockers.length }} 项会导致 CDC 跑不起来
        </p>
        <ul class="blockers-list">
          <li v-for="(blocker, index) in readiness.blockers" :key="index">{{ blocker }}</li>
        </ul>
      </div>

      <el-table :data="privilegeRows()" size="small" class="cdc-table" data-test="cdc-privileges">
        <el-table-column prop="privilege" label="权限" width="170" />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="grantStateTag[row.state as GrantState]" size="small" effect="plain">
              {{ grantStateLabel[row.state as GrantState] }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="是否必需" width="90">
          <template #default="{ row }">
            <span :class="{ muted: !row.required }">{{ row.required ? '必需' : '不需要' }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="purpose" label="用途" min-width="200" />
        <el-table-column prop="evidence" label="判定依据" min-width="200" />
      </el-table>

      <el-table :data="binlogRows()" size="small" class="cdc-table" data-test="cdc-binlog">
        <el-table-column prop="variable" label="配置项" width="200" />
        <el-table-column prop="actual" label="实际值" width="110" />
        <el-table-column prop="expected" label="要求" width="110" />
        <el-table-column label="结论" width="90">
          <template #default="{ row }">
            <el-tag :type="severityTag[row.severity as BinlogSeverity]" size="small" effect="plain">
              {{ severityLabel[row.severity as BinlogSeverity] }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="处理动作" min-width="260">
          <template #default="{ row }">
            <span>{{ row.remedy }}</span>
            <el-tag v-if="row.needsRestart" type="danger" size="small" effect="plain" class="restart-tag">
              需重启 mysqld
            </el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="readiness.grantScript" class="grants" data-test="cdc-grants">
        <div class="grants-head">
          <span class="grants-title">完整授权 SQL（覆盖该 MySQL 的所有库，请 DBA 执行一次）</span>
          <span class="grants-actions">
            <el-button
              link
              type="primary"
              data-test="cdc-grant-copy"
              @click="copyGrantScript"
            >
              复制完整 SQL
            </el-button>
          </span>
        </div>
        <!-- GRANT 语句是「要原样抄给 DBA」的文本：等宽 + 凹陷底，复制按钮紧贴其上，不让人误抄了别的内容 -->
        <pre class="grant-code" data-test="cdc-grant-script">{{ readiness.grantScript }}</pre>
      </div>
      <p v-else-if="grantUnavailable" class="grants-unavailable" data-test="cdc-grant-unavailable">
        当前账号未知，无法生成账号级 GRANT 脚本；请按实际账号手工补权限，并查看上方说明。
      </p>

      <ul v-if="readiness.notes.length" class="cdc-notes">
        <li v-for="(note, index) in readiness.notes" :key="index">{{ note }}</li>
      </ul>
    </section>

    <p class="da-hint result-hint">
      说明：TCP / JDBC / HTTP 通过只代表网络与账号可用；CDC 能否运行另由上面的前置条件决定（缺权限时连接仍算"可用"）。
    </p>
  </el-card>
</template>

<style scoped>
/* 结果卡是页面的附属信息而不是主内容：不随 .da-fill 拉高，按内容自然高度收住 */
.test-result {
  flex: none;
}

.result-header {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--da-space-3);
}

.result-title {
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

/* 被测试的目标（库名 + 地址）比标题弱：它是「测谁」，不是「发生了什么」 */
.result-target {
  margin-left: var(--da-space-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-normal);
  font-family: var(--da-font-mono);
}

.result-time {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

/*
 * 结论行：浅底 + 发丝线，颜色只在圆点上。
 * 这样「连接测试通过」与「连接可用，但 CDC 前置条件有 2 项需处理」只在
 * 圆点颜色与文案上不同，不会被两种大面积底色误读成两种严重程度。
 */
.verdict {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-surface-2);
}

.verdict-text {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-medium);
  line-height: var(--da-line-relaxed);
}

.verdict--success .da-dot {
  background: var(--da-success);
}

.verdict--warning .da-dot {
  background: var(--da-warning);
}

.verdict--error .da-dot {
  background: var(--da-danger);
}

/* 有 WARN 但连接本身成功：结论文字用警告色，提醒「能连上 != 能跑 CDC」 */
.verdict--warning .verdict-text {
  color: var(--da-warning);
}

/*
 * 步骤列表：五列对齐（点 / 步骤 / 结论 / 说明 / 耗时）。
 * 说明列用 minmax(0, 1fr) 而不是 auto：后端给的 detail 可能很长，
 * auto 会把整行顶宽并让卡片出现横向滚动条。
 */
.steps {
  display: flex;
  flex-direction: column;
  margin: var(--da-space-3) 0 0;
  padding: 0;
  list-style: none;
  border-top: 1px solid var(--da-border);
}

.step {
  display: grid;
  grid-template-columns: 8px minmax(96px, 150px) 56px minmax(0, 1fr) 60px;
  align-items: center;
  gap: var(--da-space-2);
  padding: 5px 0;
  border-bottom: 1px solid var(--da-border);
  font-size: var(--da-font-sm);
  line-height: var(--da-line);
}

.step-name {
  color: var(--da-text-strong);
  font-weight: var(--da-weight-medium);
}

.step-status {
  color: var(--da-text-muted);
  white-space: nowrap;
}

.step-detail {
  color: var(--da-text);
  overflow-wrap: anywhere;
}

.step-time {
  color: var(--da-text-faint);
  font-size: var(--da-font-2xs);
  text-align: right;
  white-space: nowrap;
}

/* 步骤结论的色调后缀来自 statusTagType，与列表页的能力圆点同一套语义 */
.step--success .step-dot {
  background: var(--da-success);
}

.step--warning .step-dot {
  background: var(--da-warning);
}

.step--danger .step-dot {
  background: var(--da-danger);
}

.step--info .step-dot {
  background: var(--da-border-strong);
}

.cdc {
  margin-top: var(--da-space-4);
  padding-top: var(--da-space-3);
  border-top: 1px solid var(--da-border);
}

.cdc-title {
  margin: 0 0 var(--da-space-2);
  color: var(--da-text-strong);
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-semibold);
}

.cdc-table {
  margin-top: var(--da-space-2);
}

/* 阻断项：白底 + 2px 危险色竖轨。竖轨只占 2px，却比浅黄底更快被扫到 */
.blockers {
  margin-bottom: var(--da-space-2);
  padding: var(--da-space-2) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-left: 2px solid var(--da-danger);
  border-radius: var(--da-radius-sm);
  background: var(--da-surface);
}

.blockers-title {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  margin: 0;
  color: var(--da-text-strong);
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-semibold);
}

.blockers-list {
  margin: var(--da-space-1) 0 0;
  padding-left: var(--da-space-4);
  color: var(--da-text);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.grants {
  margin-top: var(--da-space-3);
}

.grants-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

.grants-title {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.grants-actions {
  display: flex;
  align-items: center;
  gap: var(--da-space-1);
}

/* GRANT 语句：凹陷底 + 等宽 + 发丝线，与周围白纸形成「工具区」对比 */
.grant-code {
  margin: var(--da-space-1) 0 0;
  padding: var(--da-space-2) var(--da-space-3);
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-bg-sunken);
  color: var(--da-text);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  white-space: pre-wrap;
  word-break: break-all;
}

.grants-unavailable {
  margin: var(--da-space-2) 0 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.cdc-notes {
  margin: var(--da-space-2) 0 0;
  padding-left: var(--da-space-4);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.restart-tag {
  margin-left: var(--da-space-1);
}

.muted {
  color: var(--da-text-faint);
}

.result-hint {
  margin: var(--da-space-3) 0 0;
}
</style>
