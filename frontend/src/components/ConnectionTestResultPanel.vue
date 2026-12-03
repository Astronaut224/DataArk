<script setup lang="ts">
import { computed } from 'vue'
import type { ConnectionTestResult, ProbeStatus } from '@/types/datasource'

const props = defineProps<{
  result: ConnectionTestResult | null
  targetLabel?: string
}>()

const statusTagType: Record<ProbeStatus, 'success' | 'danger' | 'info'> = {
  PASS: 'success',
  FAIL: 'danger',
  SKIPPED: 'info',
}
const statusLabel: Record<ProbeStatus, string> = {
  PASS: '通过',
  FAIL: '失败',
  SKIPPED: '跳过',
}

const alertType = computed(() => (props.result?.success ? 'success' : 'error'))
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
      :type="alertType"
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

    <p class="result-hint">
      说明：TCP/JDBC/HTTP 检查通过只代表当前网络与账号可用；不代表已具备 CDC 或写入权限。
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

.result-table {
  margin-top: 12px;
}

.result-hint {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--da-text-muted);
}
</style>
