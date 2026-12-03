<script setup lang="ts">
import type { HealthData } from '@/types/health'

defineProps<{
  loading: boolean
  health: HealthData | null
  errorMessage: string
  traceId: string
  checkedAt: string
}>()

defineEmits<{
  (event: 'refresh'): void
}>()
</script>

<template>
  <el-card class="health-panel" shadow="never">
    <template #header>
      <div class="panel-header">
        <div>
          <span class="panel-title">后端服务健康检查</span>
          <span class="panel-subtitle">管理服务、元数据库与引擎连通性</span>
        </div>
        <el-button size="small" :loading="loading" data-test="health-refresh" @click="$emit('refresh')">
          重新检测
        </el-button>
      </div>
    </template>

    <el-alert
      v-if="errorMessage"
      type="error"
      :closable="false"
      show-icon
      title="健康检查失败"
      :description="errorMessage"
      data-test="health-error"
    />

    <el-skeleton v-else-if="loading" :rows="3" animated data-test="health-loading" />

    <template v-else-if="health">
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="状态">
          <el-tag :type="health.status === 'UP' ? 'success' : 'danger'" data-test="health-status">
            {{ health.status }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="服务">{{ health.application }}</el-descriptions-item>
        <el-descriptions-item label="版本"><span data-test="health-version">{{ health.version }}</span></el-descriptions-item>
        <el-descriptions-item label="Profile">{{ health.profile }}</el-descriptions-item>
        <el-descriptions-item label="Java">{{ health.javaVersion }}</el-descriptions-item>
        <el-descriptions-item label="已运行">{{ health.uptimeSeconds }} 秒</el-descriptions-item>
        <el-descriptions-item label="启动时间" :span="2">{{ health.startedAt }}</el-descriptions-item>
        <el-descriptions-item label="traceId" :span="2">
          <span class="mono" data-test="health-trace-id">{{ traceId }}</span>
        </el-descriptions-item>
      </el-descriptions>
      <p class="checked-at">最近检测：{{ checkedAt }}</p>
    </template>

    <el-empty v-else description="暂无检测结果" :image-size="60" />
  </el-card>
</template>

<style scoped>
.panel-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.panel-title {
  font-weight: 600;
  color: var(--da-text-strong);
}

.panel-subtitle {
  margin-left: 8px;
  font-size: 12px;
  color: var(--da-text-muted);
}

.mono {
  font-family: 'JetBrains Mono', 'Cascadia Code', Consolas, monospace;
  font-size: 12px;
}

.checked-at {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--da-text-muted);
}
</style>
