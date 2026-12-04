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

async function copyStatement(text: string): Promise<void> {
  try {
    if (!navigator.clipboard?.writeText) {
      throw new Error('clipboard unavailable')
    }
    await navigator.clipboard.writeText(text)
    notifySuccess('GRANT 语句已复制')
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

    <el-alert
      :type="hasWarn && result.success ? 'warning' : alertType"
      :closable="false"
      show-icon
      :title="result.summary"
      data-test="test-summary"
    />

    <el-table :data="result.steps" size="small" class="result-table" data-test="test-steps">
      <el-table-column prop="name" label="步骤" width="160" />
      <el-table-column label="结果" width="90">
        <template #default="{ row }">
          <el-tag :type="statusTagType[row.status as ProbeStatus]" size="small">
            {{ statusLabel[row.status as ProbeStatus] }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="detail" label="说明" min-width="240" />
      <el-table-column label="耗时" width="90">
        <template #default="{ row }">{{ row.durationMs }} ms</template>
      </el-table-column>
    </el-table>

    <!-- CDC 就绪报告：权限逐条 + binlog 逐项 + 可复制的 GRANT 语句 -->
    <section v-if="readiness" class="cdc" data-test="cdc-readiness">
      <h4 class="cdc-title">CDC 前置条件（权限 / binlog 配置）</h4>

      <el-alert
        v-if="readiness.blockers.length"
        type="warning"
        :closable="false"
        show-icon
        class="cdc-blockers"
        data-test="cdc-blockers"
      >
        <template #title>有 {{ readiness.blockers.length }} 项会导致 CDC 跑不起来</template>
        <ul class="cdc-list">
          <li v-for="(blocker, index) in readiness.blockers" :key="index">{{ blocker }}</li>
        </ul>
      </el-alert>

      <el-table :data="privilegeRows()" size="small" class="cdc-table" data-test="cdc-privileges">
        <el-table-column prop="privilege" label="权限" width="170" />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="grantStateTag[row.state as GrantState]" size="small">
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
            <el-tag :type="severityTag[row.severity as BinlogSeverity]" size="small">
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

      <div v-if="readiness.grantStatements.length" class="grants" data-test="cdc-grants">
        <div class="grants-head">
          <span class="grants-title">按缺失项生成的授权语句（请 DBA 执行）</span>
          <el-button
            v-for="(statement, index) in readiness.grantStatements"
            :key="index"
            link
            type="primary"
            data-test="cdc-grant-copy"
            @click="copyStatement(statement)"
          >
            复制第 {{ index + 1 }} 条
          </el-button>
        </div>
        <pre v-for="(statement, index) in readiness.grantStatements" :key="index" class="grant-code">{{ statement }}</pre>
      </div>

      <ul v-if="readiness.notes.length" class="cdc-notes">
        <li v-for="(note, index) in readiness.notes" :key="index">{{ note }}</li>
      </ul>
    </section>

    <p class="result-hint">
      说明：TCP / JDBC / HTTP 通过只代表网络与账号可用；CDC 能否运行另由上面的前置条件决定（缺权限时连接仍算"可用"）。
    </p>
  </el-card>
</template>

<style scoped>
.result-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.result-title {
  font-weight: 600;
}

.result-target {
  margin-left: 8px;
  font-size: 12px;
  font-weight: 400;
  color: var(--da-text-muted);
}

.result-time {
  font-size: 12px;
  color: var(--da-text-muted);
}

.result-table,
.cdc-table {
  margin-top: 12px;
}

.cdc {
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px dashed var(--el-border-color, #dcdfe6);
}

.cdc-title {
  margin: 0 0 8px;
  font-size: 13px;
  font-weight: 600;
}

.cdc-blockers {
  margin-bottom: 8px;
}

.cdc-list {
  margin: 4px 0 0 16px;
  padding: 0;
  font-size: 12px;
}

.grants {
  margin-top: 12px;
}

.grants-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.grants-title {
  font-size: 12px;
  color: var(--da-text-muted);
}

.grant-code {
  margin: 6px 0 0;
  padding: 8px 10px;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  background: var(--el-fill-color-light, #f5f7fa);
  border-radius: 4px;
}

.cdc-notes {
  margin: 10px 0 0 16px;
  padding: 0;
  font-size: 12px;
  color: var(--da-text-muted);
}

.restart-tag {
  margin-left: 6px;
}

.muted {
  color: var(--da-text-muted);
}

.result-hint {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--da-text-muted);
}
</style>
