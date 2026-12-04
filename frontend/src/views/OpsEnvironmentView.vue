<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { fetchHealth } from '@/api/health'
import HealthPanel from '@/components/HealthPanel.vue'
import OpsTabs from '@/components/OpsTabs.vue'
import EngineSettingsView from '@/views/EngineSettingsView.vue'
import { APP_VERSION } from '@/constants'
import type { HealthData } from '@/types/health'

/**
 * 运维中心 → 运行环境（V0.3.0：原「环境自检」+「引擎设置」合并）。
 *
 * 合并的理由不是"少一个菜单"，而是这两件事回答同一个问题：**这台平台现在能不能承载同步**。
 * 原页面把"交付清单/T001–T011"这类研发信息放在首屏，对运维判断无价值，这里全部移除，
 * 只保留可验证的运行事实（服务健康、技术信息、同步就绪、集群资源、平台准入）。
 *
 * 严格的职责边界（页面上也要写清楚）：
 * - **集群资源**（slot / 内存）来自 Flink，平台只读；
 * - **平台准入策略**是平台自己的提交闸门，可改，但改了不会增加真实 slot。
 */
const loading = ref(false)
const health = ref<HealthData | null>(null)
const healthError = ref('')
const traceId = ref('')
const checkedAt = ref('')

async function loadHealth(): Promise<void> {
  loading.value = true
  healthError.value = ''
  try {
    const envelope = await fetchHealth()
    health.value = envelope.data
    traceId.value = envelope.traceId
    checkedAt.value = new Date().toLocaleString('zh-CN', { hour12: false })
  } catch (error) {
    health.value = null
    traceId.value = ''
    healthError.value = error instanceof Error ? error.message : '未知错误'
  } finally {
    loading.value = false
  }
}

onMounted(loadHealth)

/**
 * 技术信息：只读展示，不进首页。
 * 没有 `uptime` 字段时显示「未提供」，不猜。
 */
const technical = computed(() => {
  const h = health.value
  if (!h) return []
  return [
    { label: '服务版本', value: h.version || '未提供' },
    { label: '运行 Profile', value: h.profile || '未提供' },
    { label: 'Java 版本', value: h.javaVersion || '未提供' },
    { label: '前端版本', value: `dataark-web v${APP_VERSION}` },
  ]
})

/**
 * 同步就绪检测。
 *
 * MySQL 的 CDC 前置条件（复制权限 + binlog 配置）已由数据源页「测试连接」真实探测；
 * Doris BE 链路与 Checkpoint 存储仍无独立探测，因此这里如实区分「可在数据源页验证」与「未检测」，
 * 绝不拿「后端 UP」冒充「CDC 可用」。
 */
const readiness = [
  {
    item: 'MySQL 连接',
    state: 'manual',
    hint: '在数据源页对 MySQL 执行连接测试，可得到 TCP/JDBC 分级结果',
  },
  {
    item: 'MySQL CDC（binlog 权限）',
    state: 'manual',
    hint: '数据源页「测试连接」会实测复制权限与 binlog 配置，并给出缺失项的 GRANT 语句',
  },
  {
    item: 'Doris JDBC 查询',
    state: 'manual',
    hint: '对 Doris 数据源执行连接测试（TCP → JDBC）',
  },
  {
    item: 'Doris FE HTTP / Stream Load 链路',
    state: 'manual',
    hint: '连接测试会探测 FE HTTP 端口；BE 链路需实际写入才能确认',
  },
  {
    item: 'Checkpoint 存储',
    state: 'not-tested',
    hint: '由 Flink 作业在运行期上报，平台未做独立探测',
  },
]

function stateLabel(state: string): string {
  return state === 'manual' ? '按需检测' : '未检测'
}
</script>

<template>
  <section class="ops-page">
    <header class="da-page-head">
      <div>
        <h2>运维中心</h2>
        <p class="da-page-sub">
          运行环境、日志与审计。集群资源只读；平台准入策略可调，但它只是提交闸门，不会改变 Flink 真实 slot。
        </p>
      </div>
    </header>

    <OpsTabs />

    <HealthPanel
      :loading="loading"
      :health="health"
      :error-message="healthError"
      :trace-id="traceId"
      :checked-at="checkedAt"
      @refresh="loadHealth"
    />

    <el-card shadow="never" class="tech-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">技术信息</span>
          <span class="hint">仅用于排障，不放首页</span>
        </div>
      </template>
      <div class="tech-grid">
        <div v-for="item in technical" :key="item.label" class="tech-item">
          <span class="tech-label">{{ item.label }}</span>
          <span class="tech-value">{{ item.value }}</span>
        </div>
      </div>
    </el-card>

    <el-card shadow="never" class="ready-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">同步就绪检测</span>
          <span class="hint">「服务 UP」不等于「能同步」：这里按能力项分别标注</span>
        </div>
      </template>
      <el-table :data="readiness" size="small" data-test="ops-readiness">
        <el-table-column prop="item" label="能力项" min-width="220" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.state === 'manual' ? 'warning' : 'info'" effect="plain">
              {{ stateLabel(row.state) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="hint" label="说明" min-width="320" />
      </el-table>
      <p class="hint ready-hint">
        真正要确认 MySQL CDC 与 Doris Stream Load 可用，需要在受控环境跑一次任务并观察运行记录——
        平台不会在只读自检里做写入验证。
      </p>
    </el-card>

    <!-- 复用既有引擎设置页：容量只读 + 准入策略可编辑，权限与保存逻辑保持不变 -->
    <EngineSettingsView />
  </section>
</template>

<style scoped>
.ops-page {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
}

.card-title {
  font-weight: 600;
}

.hint {
  margin: 0;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.5;
}

.tech-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: var(--da-space-2) var(--da-space-3);
}

.tech-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.tech-label {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.tech-value {
  font-size: var(--da-font-base);
  font-weight: 600;
  overflow-wrap: anywhere;
}

.ready-hint {
  margin-top: var(--da-space-2);
}
</style>
