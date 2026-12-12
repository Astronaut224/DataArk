<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import {
  destroyDedicatedCluster,
  getDedicatedClusters,
  getEngineSettings,
  updateEngineSettings,
} from '@/api/engine'
import { getCapacity } from '@/api/task'
import { useAuth } from '@/composables/useAuth'
import {
  ENGINE_SETTING_LABELS,
  type DedicatedClusterCapacity,
  type DedicatedClusterRow,
  type EngineSettingsPayload,
  type EngineSettingsView,
} from '@/types/engine'
import type { CapacityView } from '@/types/task'
import { confirmDanger, errorMessage, notifySuccess } from '@/utils/feedback'

/**
 * 引擎设置（ADR-0041）。
 *
 * 这页刻意把两件事分开摆：
 * 1. **平台准入策略**（可改）：slot 上限、内存余量下限、排队参数、单任务并行度上限；
 * 2. **集群真实容量**（只读）：Flink 部署期决定的 slot 总数。
 * 混在一起讲会让人以为「把上限调大就多出 slot」——那是两回事，界面上必须说清楚。
 *
 * 另一个刻意的选择：**被改过的项要标记出来**，并且每项都显示默认值。
 * 否则调完半年后没人说得清"这个 4 是配置写的还是谁在页面上点的"。
 */
const auth = useAuth()
const isAdmin = computed(() => auth.currentUser.value?.role === 'ADMIN')

const loading = ref(false)
const saving = ref(false)
const capacityLoading = ref(false)
const error = ref('')
const capacity = ref<CapacityView | null>(null)
const settings = ref<EngineSettingsView | null>(null)

/**
 * 专属集群（S1 方案 A）。单独一块、单独刷新：它与"准入策略"是两件事，
 * 混在一起会让人以为调大预算就能多出集群（预算是上限，不是资源）。
 */
const dedicated = ref<DedicatedClusterCapacity | null>(null)
const dedicatedLoading = ref(false)
const dedicatedError = ref('')
const destroyingId = ref('')

const ACTIVE = new Set(['PROVISIONING', 'RUNNING', 'STOPPING'])

function activeStatus(status: string): boolean {
  return ACTIVE.has(status)
}

/** 状态点只上颜色，文字保持正文色（UI-GUIDELINES §6.2）。 */
function dotClass(status: string): string {
  if (status === 'RUNNING') return 'da-dot--ok'
  if (status === 'LOST' || status === 'FAILED') return 'da-dot--bad'
  if (status === 'PROVISIONING' || status === 'STOPPING') return 'da-dot--warn'
  return ''
}

function statusText(status: string): string {
  switch (status) {
    case 'RUNNING':
      return '运行中'
    case 'PROVISIONING':
      return '创建中'
    case 'STOPPING':
      return '销毁中'
    case 'DESTROYED':
      return '已销毁'
    case 'LOST':
      return '已丢失'
    case 'FAILED':
      return '创建失败'
    default:
      return status
  }
}

const form = reactive<EngineSettingsPayload>({
  slotBudget: null,
  minFreeMemoryMb: 512,
  queueEnabled: true,
  queueIntervalSeconds: 20,
  queueTimeoutSeconds: 3600,
  maxParallelismPerTask: 64,
})

const overridden = computed(() => new Set(settings.value?.overridden ?? []))
const defaults = computed(() => settings.value?.defaults ?? null)

async function loadSettings(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const view = await getEngineSettings()
    settings.value = view
    form.slotBudget = view.slotBudget
    form.minFreeMemoryMb = view.minFreeMemoryMb
    form.queueEnabled = view.queueEnabled
    form.queueIntervalSeconds = view.queueIntervalSeconds
    form.queueTimeoutSeconds = view.queueTimeoutSeconds
    form.maxParallelismPerTask = view.maxParallelismPerTask
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    loading.value = false
  }
}

async function loadDedicated(): Promise<void> {
  dedicatedLoading.value = true
  dedicatedError.value = ''
  try {
    dedicated.value = await getDedicatedClusters()
  } catch (cause) {
    dedicated.value = null
    dedicatedError.value = errorMessage(cause)
  } finally {
    dedicatedLoading.value = false
  }
}

async function onDestroy(row: DedicatedClusterRow): Promise<void> {
  const ok = await confirmDanger(
    `将强制销毁专属集群 ${row.id}（任务 ${row.taskId} v${row.taskVersion}）：`
      + '进程会被终止且不生成保存点，该集群上的作业会停止。'
      + '正常停机请用运行页的「停止」。确认销毁？',
    '强制销毁专属集群',
  )
  if (!ok) return
  destroyingId.value = row.id
  try {
    const result = await destroyDedicatedCluster(row.id)
    notifySuccess(result.message)
    await loadDedicated()
  } catch (cause) {
    dedicatedError.value = errorMessage(cause)
  } finally {
    destroyingId.value = ''
  }
}

async function loadCapacity(): Promise<void> {
  capacityLoading.value = true
  try {
    capacity.value = await getCapacity()
  } catch (cause) {
    // 容量取不到不该挡住设置：策略与容量是两件事，分开报错
    capacity.value = null
    error.value = errorMessage(cause)
  } finally {
    capacityLoading.value = false
  }
}

async function onSave(): Promise<void> {
  saving.value = true
  error.value = ''
  try {
    const view = await updateEngineSettings({ ...form })
    settings.value = view
    notifySuccess('已保存，下一次提交/排队推进即生效')
    await loadCapacity()
  } catch (cause) {
    error.value = errorMessage(cause)
  } finally {
    saving.value = false
  }
}

function onResetToDefaults(): void {
  const d = defaults.value
  if (!d) return
  form.slotBudget = d.slotBudget
  form.minFreeMemoryMb = d.minFreeMemoryMb
  form.queueEnabled = d.queueEnabled
  form.queueIntervalSeconds = d.queueIntervalSeconds
  form.queueTimeoutSeconds = d.queueTimeoutSeconds
  form.maxParallelismPerTask = d.maxParallelismPerTask
}

onMounted(async () => {
  await Promise.all([loadSettings(), loadCapacity(), loadDedicated()])
})
</script>

<template>
  <section class="engine-settings" v-loading="loading">
    <!--
      页头：眉标 → 标题 + 覆盖项计数 → 一句话说明。
      这一段是本次视觉改造新增的「页面锚点」：原来这块内容直接以一张卡片开头，
      在一屏混排的「运维中心」里滚动时没有任何东西告诉你「现在看到的是引擎准入策略」。
      标题只描述本块内容（准入 + 容量），不重复上级页面的「运维中心」。
    -->
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">引擎配置 · Engine</p>
        <div class="title-row">
          <h2>准入策略与集群容量</h2>
          <!-- 覆盖项计数：把「有几项不是配置文件里的值」提到标题行，不必滚到页面底部才知道 -->
          <span v-if="overridden.size" class="da-count">{{ overridden.size }} 项已覆盖</span>
        </div>
        <p class="da-page-sub">
          左侧是集群真实容量（只读），右侧是平台自己的准入门槛（可改）。
          改门槛只影响「平台让不让任务提交」，不会改变 Flink 部署出来的 slot 数量。
        </p>
      </div>
    </header>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" data-test="engine-error" />

    <!--
      原来是「说明卡 → 容量卡 → 表单卡」竖着叠三块，1280×720 下一屏只能看到前两个输入框。
      改成左窄栏（容量 + 说明）+ 右侧字段卡：三块内容同屏可见，纵向滚动基本消失。
    -->
    <div class="settings-grid">
      <aside class="rail">
        <el-card shadow="never" class="capacity-card">
          <template #header>
            <div class="card-header">
              <span class="card-title">集群容量（只读）</span>
              <el-button size="small" :loading="capacityLoading" data-test="capacity-refresh" @click="loadCapacity">
                刷新
              </el-button>
            </div>
          </template>
          <div v-if="capacity" class="capacity-grid" data-test="capacity">
            <div class="capacity-item">
              <span class="label">slot 总数</span>
              <span class="value da-num">{{ capacity.slotsTotal }}</span>
            </div>
            <div class="capacity-item">
              <span class="label">当前可用</span>
              <span class="value strong da-num">{{ capacity.slotsAvailable }}</span>
            </div>
            <div class="capacity-item">
              <span class="label">平台已占用</span>
              <span class="value da-num">{{ capacity.slotsInUse }}</span>
            </div>
            <div class="capacity-item">
              <span class="label">排队中</span>
              <span class="value da-num">{{ capacity.queuedRuns }}</span>
            </div>
            <div class="capacity-item">
              <span class="label">集群未分配内存</span>
              <span class="value da-num">
                {{ capacity.memoryKnown ? `${capacity.freeMemoryMb} MiB` : '未评估' }}
              </span>
            </div>
            <div class="capacity-item wide">
              <span class="label">message</span>
              <span class="value mono">{{ capacity.message }}</span>
            </div>
          </div>
          <p v-else class="hint">容量信息暂不可用（引擎可能未配置或集群不可达）。</p>
          <p v-if="capacity && capacity.slotsAvailable === 0 && capacity.queuedRuns > 0" class="hint warn">
            当前没有空闲 slot 且有 {{ capacity.queuedRuns }} 个运行在排队：这是容量不足，不是排队功能坏了。
            要么等现有任务释放，要么在 Flink 侧增加 slot / TaskManager。
          </p>
        </el-card>

        <el-card shadow="never" class="intro-card">
          <!-- 页面级标题由本节页头与上级「运维中心」提供，这里只做主谓说明，避免第三层标题 -->
          <p class="hint">
            本页只调整<b>平台自己的准入门槛</b>：平台最多占用多少 slot、内存余量不足时是否排队、单任务并行度上限。
            这些改动下一次提交或排队推进即生效，<b>不需要重启</b>。
          </p>
          <p class="hint warn">
            集群里真实有多少 slot 由 Flink 部署决定（<code>taskmanager.numberOfTaskSlots</code> 或 TaskManager 数量），
            平台改不了。要真正并发更多任务，需要在 Flink 侧扩容——把这里的上限调大只会放开闸门，不会多出 slot。
          </p>
        </el-card>
      </aside>

      <el-card shadow="never" class="form-card">
        <template #header>
          <div class="card-header">
            <span class="card-title">准入策略</span>
            <el-tag v-if="!isAdmin" type="info" effect="plain" size="small">只读（仅 ADMIN 可修改）</el-tag>
          </div>
        </template>

        <!--
          覆盖值清单放在字段之前：先说明「这几项已经不是配置文件里的值」，
          再让用户改——原来它压在整个表单的最底部，改完保存后才发现「原来有 3 项是页面覆盖的」。
        -->
        <div v-if="overridden.size > 0" class="overridden-block">
          <h4 class="block-title">覆盖值（已脱离配置文件）</h4>
          <el-descriptions :column="2" border size="small" class="overridden">
            <el-descriptions-item
              v-for="key in settings?.overridden ?? []"
              :key="key"
              :label="ENGINE_SETTING_LABELS[key] ?? key"
            >
              <el-tag size="small" type="warning" effect="plain">已覆盖默认值</el-tag>
            </el-descriptions-item>
          </el-descriptions>
        </div>

        <el-form label-width="168px" label-position="left" :disabled="!isAdmin" data-test="engine-form">
          <!--
            字段分成三组（资源准入 / 排队控制 / 并行度），每组一个描边框 + 一条发丝线表头。
            原来 6 个字段平铺在两列网格里，唯一的分组线索是「哪几个换行了」——
            用户得自己猜「slot 上限」和「排队间隔」是不是同一类参数。
          -->
          <div class="field-groups">
            <section class="field-group">
              <div class="field-group__head">
                <span class="field-group__title">资源准入</span>
                <span class="field-group__hint">平台最多占用多少 slot、内存余量低于多少就不再接新作业</span>
              </div>
              <div class="fields">
                <el-form-item label="平台 slot 上限" class="field-item">
                  <div class="field">
                    <div class="control">
                      <el-input-number
                        v-model="form.slotBudget"
                        :min="0"
                        :max="100000"
                        :step="1"
                        controls-position="right"
                        data-test="engine-slot-budget"
                      />
                      <el-tag v-if="overridden.has('slot-budget')" size="small" type="warning" effect="plain">已修改</el-tag>
                    </div>
                    <span class="field-hint">
                      留空或 0 = 不限（只看集群实际可用）。默认：{{ defaults?.slotBudget ?? '不限' }}
                    </span>
                  </div>
                </el-form-item>

                <el-form-item label="内存余量下限（MiB）" class="field-item">
                  <div class="field">
                    <div class="control">
                      <el-input-number
                        v-model="form.minFreeMemoryMb"
                        :min="0"
                        :max="1048576"
                        :step="128"
                        controls-position="right"
                        data-test="engine-min-free-memory"
                      />
                      <el-tag v-if="overridden.has('min-free-memory-mb')" size="small" type="warning" effect="plain">
                        已修改
                      </el-tag>
                    </div>
                    <span class="field-hint">
                      集群未分配内存低于它就不再接入新作业；0 = 不按内存限制。默认：{{ defaults?.minFreeMemoryMb }}
                    </span>
                  </div>
                </el-form-item>
              </div>
            </section>

            <section class="field-group">
              <div class="field-group__head">
                <span class="field-group__title">排队控制</span>
                <span class="field-group__hint">slot 不足时先排队，而不是直接拒绝提交</span>
              </div>
              <div class="fields">
                <el-form-item label="排队开关" class="field-item">
                  <div class="field">
                    <div class="control">
                      <el-switch v-model="form.queueEnabled" data-test="engine-queue-enabled" />
                      <el-tag v-if="overridden.has('queue-enabled')" size="small" type="warning" effect="plain">已修改</el-tag>
                    </div>
                    <span class="field-hint">
                      关闭后 slot 不足会直接报错而不是排队。默认：{{ defaults?.queueEnabled ? '开启' : '关闭' }}
                    </span>
                  </div>
                </el-form-item>

                <el-form-item label="排队推进间隔（秒）" class="field-item">
                  <div class="field">
                    <div class="control">
                      <el-input-number
                        v-model="form.queueIntervalSeconds"
                        :min="1"
                        :max="3600"
                        :step="5"
                        controls-position="right"
                        data-test="engine-queue-interval"
                      />
                      <el-tag
                        v-if="overridden.has('queue-interval-seconds')"
                        size="small"
                        type="warning"
                        effect="plain"
                      >已修改</el-tag>
                    </div>
                    <span class="field-hint">越小越灵敏，越大越省集群查询。默认：{{ defaults?.queueIntervalSeconds }} 秒</span>
                  </div>
                </el-form-item>

                <el-form-item label="排队超时（秒）" class="field-item field-item--wide">
                  <div class="field">
                    <div class="control">
                      <el-input-number
                        v-model="form.queueTimeoutSeconds"
                        :min="0"
                        :max="86400"
                        :step="600"
                        controls-position="right"
                        data-test="engine-queue-timeout"
                      />
                      <el-tag
                        v-if="overridden.has('queue-timeout-seconds')"
                        size="small"
                        type="warning"
                        effect="plain"
                      >已修改</el-tag>
                    </div>
                    <span class="field-hint">排队超过它即判失败并写明原因；0 = 不超时。默认：{{ defaults?.queueTimeoutSeconds }} 秒</span>
                  </div>
                </el-form-item>
              </div>
            </section>

            <section class="field-group">
              <div class="field-group__head">
                <span class="field-group__title">单任务并行度</span>
                <span class="field-group__hint">防单个任务吃满整个集群（它占的 slot 数 = 并行度）</span>
              </div>
              <div class="fields">
                <el-form-item label="单任务并行度上限" class="field-item field-item--wide">
                  <div class="field">
                    <div class="control">
                      <el-input-number
                        v-model="form.maxParallelismPerTask"
                        :min="1"
                        :max="1024"
                        :step="1"
                        controls-position="right"
                        data-test="engine-max-parallelism"
                      />
                      <el-tag
                        v-if="overridden.has('max-parallelism-per-task')"
                        size="small"
                        type="warning"
                        effect="plain"
                      >已修改</el-tag>
                    </div>
                    <span class="field-hint">
                      防单个任务吃满集群（它占的 slot = 并行度）。默认：{{ defaults?.maxParallelismPerTask }}
                    </span>
                  </div>
                </el-form-item>
              </div>
            </section>
          </div>
        </el-form>

        <!--
          提交条：卡片底部的通条，主按钮压在右下角。
          原来是表单里最后一个 el-form-item（左边距被 label 宽度顶掉 168px），
          「保存」落在栏中间，既不像结尾也不像主操作——用户滚到底还要找一下哪个是保存。
        -->
        <div v-if="isAdmin" class="submit-bar">
          <span class="field-hint inline">保存后立即生效；与默认值相同的项会自动恢复为"跟随配置文件"。</span>
          <el-button data-test="engine-reset" @click="onResetToDefaults">填入默认值</el-button>
          <el-button type="primary" :loading="saving" data-test="engine-save" @click="onSave">保存</el-button>
        </div>
      </el-card>
    </div>

    <!--
      专属集群（S1 方案 A）：与"准入策略"分卡展示。
      为什么单独一块：准入策略是"平台让不让提交"，这里是"每作业一套 JM+TM 的实体与占用"，
      放在同一张卡里会让人以为调大预算就能多出集群（预算是上限，不是资源）。
    -->
    <el-card shadow="never" class="dedicated-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">专属集群（S1 · 每作业独立 JM+TM）</span>
          <div class="header-actions">
            <el-tag v-if="dedicated && !dedicated.enabled" type="info" effect="plain" size="small">
              未开启
            </el-tag>
            <el-button
              size="small"
              :loading="dedicatedLoading"
              data-test="dedicated-refresh"
              @click="loadDedicated"
            >
              刷新
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="dedicatedError"
        :title="dedicatedError"
        type="error"
        show-icon
        :closable="false"
        data-test="dedicated-error"
      />

      <template v-if="dedicated">
        <div class="dedicated-summary" data-test="dedicated-summary">
          <span>实例 <b class="da-num">{{ dedicated.clusters }}</b> / {{ dedicated.maxClusters }}</span>
          <span>
            内存 <b class="da-num">{{ dedicated.usedMemoryMb }}</b> / {{ dedicated.budgetMemoryMb }} MiB
          </span>
          <span>每套 {{ dedicated.jmMemoryMb }} (JM) + {{ dedicated.tmMemoryMb }} (TM) MiB</span>
        </div>

        <el-alert
          v-if="!dedicated.enabled"
          type="info"
          :closable="false"
          show-icon
          title="专属集群未开启：任务只能走共享集群（dataark.engine.dedicated.enabled=false）。"
        />

        <el-table
          v-else-if="dedicated.instances.length"
          :data="dedicated.instances"
          size="small"
          data-test="dedicated-table"
        >
          <el-table-column label="实例" min-width="150">
            <template #default="{ row }"><span class="da-mono">{{ row.id }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <span class="status-cell">
                <i class="da-dot" :class="dotClass(row.status)" />{{ statusText(row.status) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="任务 / 版本" min-width="180">
            <template #default="{ row }">
              <span class="da-mono">{{ row.taskId }}</span>
              <span class="muted"> v{{ row.taskVersion }}</span>
            </template>
          </el-table-column>
          <el-table-column label="REST / 进程" min-width="210">
            <template #default="{ row }">
              <span class="da-mono">{{ row.restUrl }}</span>
              <div class="muted da-num">JM {{ row.jmPid }} · TM {{ row.tmPid }}</div>
            </template>
          </el-table-column>
          <el-table-column label="内存" width="100" align="right">
            <template #default="{ row }">
              <span class="da-num">{{ row.memoryMb }} MiB</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="104" align="right">
            <template #default="{ row }">
              <el-button
                v-if="isAdmin && activeStatus(row.status)"
                link
                type="danger"
                size="small"
                :loading="destroyingId === row.id"
                data-test="dedicated-destroy"
                @click="onDestroy(row)"
              >
                强制销毁
              </el-button>
            </template>
          </el-table-column>
        </el-table>

        <div v-else class="da-empty">
          <p class="da-empty__title">没有专属集群实例</p>
          <p class="da-empty__hint">
            把任务的执行模式设为「专属集群」并启动后，这里会显示每套 JM+TM 的进程、端口与内存占用。
          </p>
        </div>
      </template>
      <p v-else class="hint">专属集群信息暂不可用（接口失败或平台未开启该能力），可点右上「刷新」重试。</p>

      <p class="hint warn">
        强制销毁<b>不生成保存点</b>，只把资源收回来；正常停机请用运行页的「停止」。
        本部署形态下专属 JM/TM 是平台容器的子进程，<b>平台重启会带走它们</b>——
        重启后状态显示为「已丢失」，需要重新提交（作业会重新拉起）。
      </p>
    </el-card>
  </section>
</template>

<style scoped>
.engine-settings {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
}

.head-text {
  min-width: 0;
}

.title-row {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
}

/*
 * 左侧固定窄栏（同步反应集群状态 + 说明），右侧表单自适应。
 * 用 minmax(0, 1fr) 而不是 1fr：表单里含 el-input-number，最小内容宽会把整页顶出横向滚动。
 */
.settings-grid {
  display: grid;
  grid-template-columns: minmax(280px, 340px) minmax(0, 1fr);
  gap: var(--da-gap-block);
  align-items: start;
}

.rail {
  display: flex;
  flex-direction: column;
  gap: var(--da-gap-block);
  min-width: 0;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
}

.dedicated-summary {
  display: flex;
  flex-wrap: wrap;
  gap: var(--da-space-2) var(--da-space-4);
  margin-bottom: var(--da-space-2);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.status-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  /* 状态色只上圆点，文字保持正文色（UI-GUIDELINES §6.2） */
  color: var(--da-text);
}

.muted {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.hint {
  margin: 0 0 var(--da-space-1);
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

.hint:last-child {
  margin-bottom: 0;
}

/*
 * 「容量 ≠ 准入门槛」这段说明原来只是橙色文字，和上一段同样粗细，读起来像同一条要求的续写。
 * 现在给左侧 2px 警示刻度 + 正文色：它是需要被读到的一条限定条件，不是报错。
 */
.hint.warn {
  margin-top: var(--da-space-2);
  padding-left: var(--da-space-2);
  border-left: 2px solid var(--da-warning);
  color: var(--da-text);
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-2);
}

.card-title {
  font-weight: var(--da-weight-semibold);
  color: var(--da-text-strong);
}

/* ── 容量 ───────────────────────────────────────────────────── */
.capacity-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(112px, 1fr));
  gap: var(--da-space-2) var(--da-space-3);
}

.capacity-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

/* message 一行独占整行：它是引擎给的原文，折行比截断有用 */
.capacity-item.wide {
  grid-column: 1 / -1;
  padding-top: var(--da-space-2);
  border-top: 1px solid var(--da-border);
}

.capacity-item .label {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  line-height: 1.4;
}

/* 等宽数字：五个容量事实纵向比对时不会跳列 */
.capacity-item .value {
  color: var(--da-text-strong);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-lg);
  font-weight: var(--da-weight-semibold);
  line-height: 1.3;
  font-variant-numeric: tabular-nums;
}

.capacity-item .value.strong {
  color: var(--da-success);
}

.capacity-item .value.mono {
  font-size: var(--da-font-sm);
  font-weight: var(--da-weight-normal);
  color: var(--da-text);
  overflow-wrap: anywhere;
}

/* ── 覆盖值 ─────────────────────────────────────────────────── */
.overridden-block {
  margin-bottom: var(--da-space-3);
}

.block-title {
  margin: 0 0 var(--da-space-1);
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-wide);
  line-height: 1.4;
}

.overridden {
  margin: 0;
}

/* ── 字段组 ─────────────────────────────────────────────────── */
.field-groups {
  display: flex;
  flex-direction: column;
  gap: var(--da-space-3);
}

/*
 * 每组 = 一条描边 + 一个浅底表头 + 内部两列字段。
 * 组与组之间靠间距分开，组内靠表头那条发丝线分开；不再给每个字段单独描边，
 * 否则一屏会出现 6 个框，边界比内容还多。
 */
.field-group {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  overflow: hidden;
}

.field-group__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--da-space-2);
  padding: 5px var(--da-space-3);
  border-bottom: 1px solid var(--da-border);
  background: var(--da-surface-2);
  flex-wrap: wrap;
}

.field-group__title {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  font-weight: var(--da-weight-semibold);
  letter-spacing: var(--da-tracking-wide);
  line-height: 1.5;
}

.field-group__hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  line-height: 1.5;
}

/*
 * 两列：1280 下 6 个字段从 6 行压到 3 行（组内 2 列），一屏可见全部策略项。
 * 列宽取 1fr 而不是 auto：这样左右两列的标签起点、控件起点在每个组里都对齐成同一竖直线。
 */
.fields {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(330px, 1fr));
  gap: 0 var(--da-space-4);
  padding: var(--da-space-3) var(--da-space-3) 0;
}

/* 0,4,0：压过 base.css 的 .el-form-item.el-form-item 默认 16px 下边距，否则组内会多出一截空白 */
.fields :deep(.el-form-item.field-item) {
  margin-bottom: var(--da-space-3);
  min-width: 0;
}

/*
 * 组内落单的字段（排队超时、单任务并行度）占满整行，并且把说明文字放到控件右侧。
 * 不改的话网格第二行只在左列有一个控件、右列空白——一屏出现两块「半个格子」的空白，
 * 看起来像内容没加载完。整行排布 + 行内说明把这个洞填掉，行高不变。
 */
.fields :deep(.el-form-item.field-item--wide) {
  grid-column: 1 / -1;
}

.field-item--wide .field {
  flex-direction: row;
  align-items: center;
  flex-wrap: wrap;
  gap: 2px var(--da-space-3);
}

.field-item--wide .field-hint {
  flex: 1 1 240px;
  min-width: 0;
}

.field {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  width: 100%;
  min-width: 0;
}

.control {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  /* 「已修改」标签在窄列里允许掉到下一行：宁可多一行，也不要让它挤出容器 */
  flex-wrap: wrap;
  min-height: var(--da-control-h);
}

/* 控件统一宽度：一列里 150px 与 190px 两种宽度的数字框会让「严格网格」失效 */
.control :deep(.el-input-number) {
  width: 168px;
}

/* 数字用等宽字体：改 slot 上限这类操作要能一眼数清位数（10000 / 100000 差一位） */
.control :deep(.el-input__inner) {
  font-family: var(--da-font-mono);
  font-variant-numeric: tabular-nums;
}

.field-hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  line-height: 1.5;
}

.field-hint.inline {
  flex: 1 1 240px;
  min-width: 0;
  font-size: var(--da-font-sm);
}

/* ── 提交条 ─────────────────────────────────────────────────── */
/*
 * 负边距把这条拉满卡片宽度：el-card__body 有 16px 内边距，
 * 不抵消的话「通条」两侧会缩进去，看起来仍是一块浮在中间的表单项。
 */
.submit-bar {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  margin: 0 calc(var(--da-space-4) * -1) calc(var(--da-space-4) * -1);
  padding: 9px var(--da-space-4);
  border-top: 1px solid var(--da-border);
  border-radius: 0 0 var(--da-radius-lg) var(--da-radius-lg);
  background: var(--da-surface-2);
}

/*
 * <1080：窄栏挪到上面，表单回到单列。
 * 这里不追求「一屏装下」——小屏强行压缩只会让每个控件都变成 300px 宽的挤压条。
 */
@media (max-width: 1080px) {
  .settings-grid {
    grid-template-columns: minmax(0, 1fr);
  }
  .fields {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
