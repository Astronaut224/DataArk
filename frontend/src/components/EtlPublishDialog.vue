<template>
  <el-dialog
    :model-value="modelValue"
    title="发布 ETL 规则变更"
    width="720px"
    data-test="etl-publish-dialog"
    @update:model-value="close"
  >
    <div v-loading="loading" class="publish">
      <p class="publish__lead">
        保存只是存了一个版本。这里要选择<strong>存量数据怎么处理</strong>——
        不同策略的后果完全不同，尤其是「仅增量生效」会让目标端长期存在两种口径。
      </p>

      <!-- 变更清单：风险等级由服务端判定，前端不自己判断 -->
      <div class="publish__block" data-test="publish-changes">
        <div class="publish__head">
          <span class="publish__title">本次变更</span>
          <el-tag v-if="preview?.record.riskLevel === 'HIGH'" type="warning" size="small" effect="plain">
            含高风险变更
          </el-tag>
          <el-tag v-else type="info" size="small" effect="plain">普通变更</el-tag>
        </div>
        <ul v-if="preview?.changes.length" class="publish__list">
          <li v-for="(change, index) in preview.changes" :key="index">
            <el-tag
              :type="change.severity === 'HIGH' ? 'warning' : 'info'"
              size="small"
              effect="plain"
            >
              {{ change.severity === 'HIGH' ? '高风险' : '普通' }}
            </el-tag>
            <span class="publish__scope da-mono">{{ change.scope }}</span>
            <span>{{ change.detail }}</span>
          </li>
        </ul>
        <p v-else class="publish__muted">本次没有实质变化。</p>
        <!-- 受影响行数来自服务端只读计数，数字比文字警告更有说服力 -->
        <p v-if="preview?.estimate" class="publish__estimate" data-test="publish-estimate">
          受影响行数预估：{{ preview.estimate }}
        </p>
      </div>

      <!-- 四种策略：默认"暂不发布"——绝不默认选会改数据的策略 -->
      <div class="publish__block">
        <span class="publish__title">存量数据处理策略</span>
        <el-radio-group v-model="strategy" class="publish__strategies" data-test="publish-strategy">
          <el-radio value="HOLD">暂不发布（默认：只存版本，运行口径不变）</el-radio>
          <el-radio value="INCREMENTAL_ONLY">仅增量生效（存量仍是旧口径 → 会形成混合口径）</el-radio>
          <el-radio value="RANGE_RECOMPUTE">指定范围重算（范围外仍是旧口径）</el-radio>
          <el-radio value="FULL_RECOMPUTE">全量重算（发布前会做资源评估）</el-radio>
        </el-radio-group>

        <div v-if="strategy === 'RANGE_RECOMPUTE'" class="publish__range" data-test="publish-range">
          <el-input v-model="rangeColumn" placeholder="范围列（如 id / created_at）" size="small" />
          <el-input v-model="rangeStart" placeholder="起始（含）" size="small" />
          <el-input v-model="rangeEnd" placeholder="结束（不含）" size="small" />
        </div>
      </div>

      <!-- 高风险必须显式确认 -->
      <el-checkbox
        v-if="preview?.record.riskLevel === 'HIGH'"
        v-model="acknowledgeHighRisk"
        data-test="publish-ack"
      >
        我已了解上述高风险变更的后果（会改变目标端哪些行存在，或影响并发保护）
      </el-checkbox>

      <el-alert
        v-if="preview?.mixed"
        type="warning"
        :closable="false"
        show-icon
        data-test="publish-mixed"
        title="该任务当前处于混合口径"
        :description="(preview.mixedReason || '') + ' 这是整任务级近似判断，平台不按时间推断单行属于哪一版口径。'"
      />

      <el-alert
        v-if="errorMessage"
        type="error"
        :closable="false"
        show-icon
        data-test="publish-error"
        :title="errorMessage"
      />

      <el-alert
        v-if="result"
        type="success"
        :closable="false"
        show-icon
        data-test="publish-result"
        :title="`已按「${strategyLabel(result.record.strategy)}」发布 v${result.record.taskVersion}`"
        :description="result.mixed ? '目标端现在同时存在两种口径的数据，任务详情页会常驻提示。' : '未形成混合口径。'"
      />
    </div>

    <template #footer>
      <el-button @click="close(false)">取消</el-button>
      <el-button
        type="primary"
        :loading="submitting"
        :disabled="!!result || !canSubmit"
        data-test="publish-submit"
        @click="submit"
      >
        确认发布
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { previewEtlPublish, publishEtlRules } from '@/api/etl'
import type { EtlPublishStrategy, EtlPublishView } from '@/types/etl'

/**
 * 规则变更发布向导（GL7 §6.3）。
 *
 * 守三件事：
 * 1. **默认不改数据**：默认选项是「暂不发布」，绝不预选会改存量的策略；
 * 2. **风险由服务端判定**：前端只展示，不自己算"是不是高风险"；
 * 3. **高风险必须显式勾选**才能提交，按钮在此之前保持禁用。
 */
const props = defineProps<{ modelValue: boolean; taskId: string }>()
const emit = defineEmits<{ 'update:modelValue': [boolean]; published: [] }>()

const loading = ref(false)
const submitting = ref(false)
const preview = ref<EtlPublishView | null>(null)
const result = ref<EtlPublishView | null>(null)
const errorMessage = ref('')
const strategy = ref<EtlPublishStrategy>('HOLD')
const acknowledgeHighRisk = ref(false)
const rangeColumn = ref('')
const rangeStart = ref('')
const rangeEnd = ref('')

const strategyLabels: Record<EtlPublishStrategy, string> = {
  HOLD: '暂不发布',
  INCREMENTAL_ONLY: '仅增量生效',
  RANGE_RECOMPUTE: '指定范围重算',
  FULL_RECOMPUTE: '全量重算',
}

function strategyLabel(value: EtlPublishStrategy): string {
  return strategyLabels[value]
}

const canSubmit = computed(() => {
  if (!preview.value) return false
  if (preview.value.record.riskLevel === 'HIGH' && !acknowledgeHighRisk.value) return false
  if (strategy.value === 'RANGE_RECOMPUTE') {
    return Boolean(rangeColumn.value && rangeStart.value && rangeEnd.value)
  }
  return true
})

async function load() {
  if (!props.taskId) return
  loading.value = true
  errorMessage.value = ''
  result.value = null
  strategy.value = 'HOLD'
  acknowledgeHighRisk.value = false
  try {
    preview.value = await previewEtlPublish(props.taskId)
  } catch (error) {
    preview.value = null
    const candidate = error as { message?: string }
    errorMessage.value = candidate?.message ?? '读取变更预览失败'
  } finally {
    loading.value = false
  }
}

async function submit() {
  if (!canSubmit.value) return
  submitting.value = true
  errorMessage.value = ''
  try {
    result.value = await publishEtlRules(props.taskId, {
      strategy: strategy.value,
      acknowledgeHighRisk: acknowledgeHighRisk.value,
      ...(strategy.value === 'RANGE_RECOMPUTE'
        ? {
            rangeColumn: rangeColumn.value,
            rangeStart: rangeStart.value,
            rangeEnd: rangeEnd.value,
          }
        : {}),
    })
    ElMessage.success('已发布')
    emit('published')
  } catch (error) {
    const candidate = error as { message?: string }
    errorMessage.value = candidate?.message ?? '发布失败'
  } finally {
    submitting.value = false
  }
}

function close(value = false) {
  emit('update:modelValue', value)
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) void load()
  },
  { immediate: true },
)
</script>

<style scoped>
.publish {
  font-size: 13px;
}

.publish__lead {
  margin: 0 0 12px;
  color: var(--da-text-secondary);
}

.publish__block {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  padding: 10px 12px;
  margin-bottom: 12px;
  background: var(--da-surface-2);
}

.publish__head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}

.publish__title {
  font-weight: 600;
  color: var(--da-text-primary);
}

.publish__list {
  margin: 0;
  padding-left: 0;
  list-style: none;
}

.publish__list li {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 4px 0;
  color: var(--da-text-secondary);
  overflow-wrap: anywhere;
}

.publish__scope {
  color: var(--da-text-primary);
}

.publish__estimate {
  margin: 8px 0 0;
  color: var(--da-text-primary);
}

.publish__muted {
  margin: 0;
  color: var(--da-text-secondary);
}

.publish__strategies {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 6px;
}

.publish__range {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-top: 8px;
}
</style>
