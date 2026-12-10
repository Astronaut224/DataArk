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
        <div class="panel-heading">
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
      <!--
        状态条：先给「一句话结论」（点 + 服务正常/异常），再给原始状态码。
        改之前这一格是一个孤零零的绿色 el-tag "UP"——「UP」是接口字段值，
        运维要的是「服务正常」。原始值保留在旁边，排障时仍能对得上接口返回。
      -->
      <div class="status-strip">
        <span
          class="da-dot"
          :class="health.status === 'UP' ? 'da-dot--ok' : 'da-dot--bad'"
          aria-hidden="true"
        />
        <span class="status-word">{{ health.status === 'UP' ? '服务正常' : '服务异常' }}</span>
        <span class="da-chip" data-test="health-status">{{ health.status }}</span>
        <span class="status-spacer" />
        <span v-if="checkedAt" class="checked-at">最近检测：{{ checkedAt }}</span>
      </div>

      <!--
        事实清单：两列定义列表（4 列栅格 = 两组 dt/dd），比 el-descriptions 的
        表格边框省掉一层线；版本/Java/traceId 用等宽，排障时能直接复制粘贴。
      -->
      <dl class="da-kv health-kv">
        <dt>服务</dt>
        <dd>{{ health.application }}</dd>
        <dt>版本</dt>
        <dd><span class="da-mono" data-test="health-version">{{ health.version }}</span></dd>
        <dt>Profile</dt>
        <dd>{{ health.profile }}</dd>
        <dt>Java</dt>
        <dd class="da-mono">{{ health.javaVersion }}</dd>
        <dt>已运行</dt>
        <dd class="da-num">{{ health.uptimeSeconds }} 秒</dd>
        <dt>启动时间</dt>
        <dd class="da-mono">{{ health.startedAt }}</dd>
        <!-- 构建标识：现场排障最常问的「这台机器装的是哪个包」，有就显示，没有就整行省略 -->
        <template v-if="health.commit || health.buildTime">
          <dt>构建提交</dt>
          <dd>
            <span class="da-mono" data-test="health-commit">{{ health.commit || 'unknown' }}</span>
          </dd>
          <dt>构建时间</dt>
          <dd class="da-mono">{{ health.buildTime || 'unknown' }}</dd>
        </template>
        <dt>traceId</dt>
        <dd><span class="da-mono" data-test="health-trace-id">{{ traceId }}</span></dd>
      </dl>
    </template>

    <el-empty v-else description="暂无检测结果" :image-size="60" />
  </el-card>
</template>

<style scoped>
.panel-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-3);
  flex-wrap: wrap;
}

.panel-heading {
  display: flex;
  align-items: baseline;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  min-width: 0;
}

.panel-title {
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

.panel-subtitle {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-normal);
  color: var(--da-text-muted);
}

/* 状态条：一行、紧凑；下边一条发丝线把「结论」与「事实清单」分开 */
.status-strip {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  padding-bottom: var(--da-space-2);
  margin-bottom: var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  flex-wrap: wrap;
}

.status-word {
  color: var(--da-text-strong);
  font-size: var(--da-font-md);
  font-weight: var(--da-weight-semibold);
}

.status-spacer {
  flex: 1 1 auto;
}

.checked-at {
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  white-space: nowrap;
}

/*
 * 4 列 = 两组 dt/dd 并排。7 条事实从 7 行压到 4 行，
 * 这张卡在页面上占的高度少了一半，首屏能同时看到下面的技术信息与就绪检测。
 */
.health-kv {
  grid-template-columns: max-content minmax(0, 1fr) max-content minmax(0, 1fr);
  gap: 5px var(--da-space-4);
}

/* 窄屏：两组并排会挤成"标签换行、值被切断"，退回单组两列 */
@media (max-width: 900px) {
  .health-kv {
    grid-template-columns: max-content minmax(0, 1fr);
  }
}
</style>
