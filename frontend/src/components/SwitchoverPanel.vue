<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElInputNumber, ElTag } from 'element-plus'
import { useAutoRefresh } from '@/composables/useAutoRefresh'
import {
  cancelSwitchover,
  confirmSwitchover,
  createSwitchover,
  listSwitchovers,
} from '@/api/switchover'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import type { SyncTask } from '@/types/task'
import {
  SWITCHOVER_STATUS_LABEL,
  SWITCHOVER_STATUS_TAG,
  canCancelSwitchover,
  canConfirmSwitchover,
  needsAttention,
  type SwitchoverStatus,
  type SwitchoverView,
} from '@/types/switchover'

/**
 * 配置升级「先起后停」切换（B04）。
 *
 * 界面的职责不是"提供按钮"，而是**让两个危险动作看起来危险**：
 *   - 创建只落 PENDING（不启动任何作业），文案必须说清"还没开始"；
 *   - 确认才启动新版本（会与旧作业双跑，资源翻倍）；
 *   - `DRAINING_OLD` 之后没有取消按钮（取消 = 两个作业都停 = 断流）；
 *   - `FAILED` 用红色告警并要求人工——这是唯一"两个作业可能同时在写"的状态。
 */
const props = defineProps<{
  task: SyncTask | null
  visible: boolean
}>()

const emit = defineEmits<{ changed: [] }>()

const switchovers = ref<SwitchoverView[]>([])
const busy = ref(false)
const showForm = ref(false)
const settleSeconds = ref(120)

/** 当前切换：优先取进行中的，否则展示最近一条（历史可见）。 */
const current = computed<SwitchoverView | null>(
  () => switchovers.value.find((item) => item.active) ?? switchovers.value[0] ?? null,
)

const isRunningBoth = computed(() => current.value?.status === 'RUNNING_BOTH')
const isAborted = computed(() => current.value?.status === 'ABORTED')
const isFailed = computed(() => needsAttention(current.value))

watch(
  () => props.visible,
  async (open) => {
    if (open) {
      showForm.value = false
      await load()
    }
  },
  // 弹窗可能在"已打开"状态下才挂载（父组件 v-if），此时不会触发变更 → 必须立即加载一次
  { immediate: true },
)

async function load() {
  if (!props.task) {
    switchovers.value = []
    return
  }
  try {
    const list = await listSwitchovers(props.task.id)
    // 守卫：接口异常/旧后端没有该端点时，不能让整个运行弹窗崩掉
    switchovers.value = Array.isArray(list) ? list : []
  } catch {
    switchovers.value = []
  }
}

/**
 * 切换进行中自动跟随（V0.4）。
 *
 * <p>切换状态由平台 10 秒一轮的调度器推进（RUNNING_BOTH → DRAINING_OLD → SUCCEEDED），
 * 过去界面只在打开时读一次，用户必须反复关开弹窗才能看到进展——而这是一个
 * **"两个作业可能同时在写"的危险窗口**，状态越晚看到越糟糕。
 *
 * <p>只在 `active`（服务端算好的字段）为真时轮询；终态立即停。
 */
const switchoverActive = computed(() => Boolean(props.visible && current.value?.active))

useAutoRefresh({
  intervalMs: 3000,
  enabled: switchoverActive,
  // load() 内部已做"端点不存在/接口异常"的守卫，这里不再额外抛错
  run: () => load(),
  storageKey: 'dataark.auto.switchover',
})

async function onCreate() {
  if (!props.task) {
    return
  }
  const seconds = Number(settleSeconds.value)
  if (!Number.isFinite(seconds) || seconds <= 0) {
    notifyError('稳定时长必须是正整数秒')
    return
  }
  busy.value = true
  try {
    await createSwitchover(props.task.id, { settleSeconds: Math.round(seconds) })
    notifySuccess('切换已创建（待确认）：确认后才会启动新版本')
    showForm.value = false
    await load()
  } catch (error) {
    notifyError(errorMessage(error, '创建切换失败'))
  } finally {
    busy.value = false
  }
}

async function onConfirm() {
  const view = current.value
  if (!view) {
    return
  }
  const ok = await confirmDanger(
    `将启动版本 v${view.taskVersion} 的新作业，并与旧作业同时运行 ${view.settleSeconds} 秒。`
      + '双跑期间集群资源与该表写入量翻倍；确认后不能中止（否则会断流）。',
    '确认启动新版本？',
  )
  if (!ok) {
    return
  }
  busy.value = true
  try {
    const result = await confirmSwitchover(view.id)
    notifySuccess(`已确认：${SWITCHOVER_STATUS_LABEL[result.status]}`)
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '确认切换失败'))
  } finally {
    busy.value = false
  }
}

async function onCancel() {
  const view = current.value
  if (!view) {
    return
  }
  busy.value = true
  try {
    await cancelSwitchover(view.id)
    notifySuccess('已请求取消：将停止新作业，旧作业继续同步')
    await load()
    emit('changed')
  } catch (error) {
    notifyError(errorMessage(error, '取消切换失败'))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="switchover" data-test="switchover-panel">
    <div class="head">
      <strong>配置升级切换（先起后停）</strong>
      <span class="hint">新版本先起、旧作业继续跑；确认后才会启动第二个作业，因此升级期间不停同步</span>
      <el-button
        v-if="!showForm && !current?.active"
        size="small"
        type="primary"
        data-test="sw-new"
        @click="showForm = true"
      >
        新建切换
      </el-button>
    </div>

    <!-- 新建：只落 PENDING -->
    <div v-if="showForm" class="form" data-test="sw-form">
      <span class="label">稳定时长（秒）</span>
      <el-input-number
        v-model="settleSeconds"
        :min="1"
        :max="3600"
        size="small"
        data-test="sw-settle"
      />
      <el-button size="small" type="primary" :loading="busy" data-test="sw-submit" @click="onCreate">
        创建（待确认）
      </el-button>
      <el-button size="small" data-test="sw-form-cancel" @click="showForm = false">取消</el-button>
      <div class="hint note">
        创建不会启动作业。需要**任务已配置 sequence 列**（否则两个作业并发写会让旧值覆盖新值）。
      </div>
    </div>

    <!-- 当前切换 -->
    <div v-if="current" class="current" data-test="sw-current">
      <el-tag
        :type="SWITCHOVER_STATUS_TAG[current.status as SwitchoverStatus]"
        size="small"
        :data-test="`sw-status-${current.status}`"
      >
        {{ SWITCHOVER_STATUS_LABEL[current.status as SwitchoverStatus] }}
      </el-tag>
      <span class="mono id">{{ current.id }}</span>
      <span class="hint">v 目标版本 {{ current.taskVersion }} · 旧 run {{ current.previousRunId }}</span>

      <el-button
        v-if="canConfirmSwitchover(current)"
        size="small"
        type="danger"
        :loading="busy"
        data-test="sw-confirm"
        @click="onConfirm"
      >
        确认启动新版本（将与旧作业双跑）
      </el-button>
      <el-button
        v-if="canCancelSwitchover(current)"
        size="small"
        :loading="busy"
        data-test="sw-cancel"
        @click="onCancel"
      >
        取消切换
      </el-button>
      <!-- 取消按钮此时**故意不存在**：取消会把两个作业都停掉 -->
      <span v-if="current.status === 'DRAINING_OLD'" class="hint danger-text" data-test="sw-no-cancel">
        旧作业已在停止中，此时不能取消（取消会让两个作业都停下）
      </span>
    </div>

    <el-alert
      v-if="isRunningBoth"
      class="tip"
      type="warning"
      :closable="false"
      show-icon
      data-test="sw-tip-both"
      title="两个作业同时在跑：集群资源与该表写入量翻倍；未到稳定时间不会停旧作业"
    />
    <el-alert
      v-if="isAborted"
      class="tip"
      type="info"
      :closable="false"
      show-icon
      :title="`切换已中止，旧作业仍在同步：${current?.message ?? ''}`"
      data-test="sw-tip-aborted"
    />
    <el-alert
      v-if="isFailed"
      class="tip"
      type="error"
      :closable="false"
      show-icon
      :title="`切换失败：两个作业可能同时在写同一张表，请人工确认后处理。${current?.message ?? ''}`"
      data-test="sw-tip-failed"
    />
    <div v-if="current?.message && !isAborted && !isFailed" class="hint message" data-test="sw-message">
      {{ current.message }}
    </div>
  </div>
</template>

<style scoped>
.switchover {
  border-top: 1px solid var(--el-border-color-lighter);
  margin-top: 12px;
  padding-top: 10px;
}

.head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.form {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 8px;
}

.label {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

.note {
  width: 100%;
}

.current {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 8px;
}

.mono {
  font-family: var(--el-font-family-mono, monospace);
  font-size: 12px;
}

.id {
  color: var(--el-text-color-secondary);
}

.tip {
  margin-top: 8px;
}

.danger-text {
  color: var(--el-color-danger);
}

.message {
  margin-top: 6px;
  word-break: break-all;
}
</style>
