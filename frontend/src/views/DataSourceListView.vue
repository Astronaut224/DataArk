<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import {
  createDataSource,
  deleteDataSource,
  listDataSources,
  testConnection,
  testStoredDataSource,
  updateDataSource,
} from '@/api/datasources'
import ConnectionTestResultPanel from '@/components/ConnectionTestResultPanel.vue'
import TableSchemaDialog from '@/components/TableSchemaDialog.vue'
import { confirmDanger, errorMessage, notifyError, notifySuccess } from '@/utils/feedback'
import {
  DATA_SOURCE_STATUS_LABELS,
  CAPABILITY_LABEL,
  CAPABILITY_TAG,
  DATA_SOURCE_STATUS_TAG_TYPE,
  DATA_SOURCE_TYPE_LABELS,
  type CapabilityState,
  type ConnectionTestResult,
  type DataSource,
  type DataSourcePayload,
  type DataSourceStatus,
  type DataSourceType,
} from '@/types/datasource'

interface FormModel {
  name: string
  type: DataSourceType
  host: string
  port: number
  httpPort: number
  database: string
  username: string
  password: string
  description: string
  /** 源库时区；空 = 提交时自动探测 */
  timeZone: string
  /** 快照加锁策略：'NONE' = 不加锁（免 RELOAD）；'' = 默认加锁 */
  snapshotLockingMode: string
}

const items = ref<DataSource[]>([])
const loading = ref(false)
const dialogVisible = ref(false)
const saving = ref(false)
const testing = ref(false)
const editingId = ref<string | null>(null)
const testResult = ref<ConnectionTestResult | null>(null)
/**
 * 本次测试结果是否已经写回后端状态。
 *
 * <p>弹窗里的「测试连接」有两种语义，界面上必须区分，否则用户会以为列表没刷新是 bug：
 * 已保存配置（编辑且未改密码）会落库 → 列表要跟着刷新；
 * 表单里的临时参数（新建 / 改了密码）不落库 → 列表本来就不会变，要明说。
 */
const testPersisted = ref(false)
const testTargetLabel = ref('')
const testingRowId = ref('')
const formRef = ref<FormInstance>()
const schemaVisible = ref(false)
const schemaDatasource = ref<DataSource | null>(null)
const router = useRouter()

const form = reactive<FormModel>(emptyForm())

const isEditing = computed(() => editingId.value !== null)

/** 页头计数：有几个数据源「当前可用」是这页最常被问的一个数，不必逐行数标签 */
const availableCount = computed(() => items.value.filter((item) => item.status === 'UP').length)

const rules = computed<FormRules>(() => ({
  name: [{ required: true, message: '请输入名称', trigger: 'blur' }],
  host: [{ required: true, message: '请输入主机名或 IP', trigger: 'blur' }],
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  port: [{ required: true, message: '请填写 JDBC 端口', trigger: 'change' }],
  // 新建必须填写密码；编辑时留空表示保持原密码
  password: isEditing.value ? [] : [{ required: true, message: '请输入密码', trigger: 'blur' }],
}))

function emptyForm(): FormModel {
  return {
    name: '',
    type: 'MYSQL',
    host: '',
    port: 3306,
    httpPort: 8030,
    database: '',
    username: '',
    password: '',
    description: '',
    timeZone: '',
    snapshotLockingMode: '',
  }
}

async function reload(): Promise<void> {
  loading.value = true
  try {
    items.value = await listDataSources()
  } catch (error) {
    notifyError(errorMessage(error, '加载数据源失败'))
  } finally {
    loading.value = false
  }
}

function openCreate(): void {
  editingId.value = null
  Object.assign(form, emptyForm())
  testResult.value = null
  testPersisted.value = false
  testTargetLabel.value = ''
  dialogVisible.value = true
}

function openEdit(row: DataSource): void {
  editingId.value = row.id
  Object.assign(form, {
    name: row.name,
    type: row.type,
    host: row.host,
    port: row.port,
    httpPort: row.httpPort ?? 8030,
    database: row.database ?? '',
    username: row.username,
    password: '',
    description: row.description ?? '',
    timeZone: row.timeZone ?? '',
    snapshotLockingMode: row.snapshotLockingMode ?? '',
  })
  testResult.value = null
  testPersisted.value = false
  testTargetLabel.value = `${row.name}（${row.host}:${row.port}）`
  dialogVisible.value = true
}

function onTypeChange(type: DataSourceType): void {
  if (type === 'MYSQL') {
    if (form.port === 9030) {
      form.port = 3306
    }
  } else if (form.port === 3306) {
    form.port = 9030
    // 目标库不接受「快照不加锁」：切换类型时一并清掉，避免保存时才 400
    form.snapshotLockingMode = ''
  }
}

/** 快照加锁开关：true → NONE（不加锁），false → ''（默认加锁）。 */
function onSnapshotLockingChange(value: string | number | boolean): void {
  form.snapshotLockingMode = value === true ? 'NONE' : ''
}

function buildPayload(): DataSourcePayload {
  const payload: DataSourcePayload = {
    name: form.name.trim(),
    type: form.type,
    host: form.host.trim(),
    port: form.port,
    username: form.username.trim(),
  }
  if (form.database.trim()) {
    payload.database = form.database.trim()
  }
  if (form.description.trim()) {
    payload.description = form.description.trim()
  }
  if (form.type === 'DORIS') {
    payload.httpPort = form.httpPort
  }
  // 时区只对 MySQL 源库有意义；编辑时清空要显式发送空串，否则服务端会保留旧值
  payload.timeZone = form.type === 'MYSQL' ? form.timeZone.trim() : ''
  // 快照加锁策略同理：Doris 不接受该字段，清空也要显式发送空串
  payload.snapshotLockingMode = form.type === 'MYSQL' ? form.snapshotLockingMode : ''
  // 编辑时留空表示不修改密码，因此不发送空字符串
  if (form.password) {
    payload.password = form.password
  }
  return payload
}

async function submit(): Promise<void> {
  if (!formRef.value) {
    return
  }
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) {
    return
  }

  saving.value = true
  try {
    if (editingId.value) {
      await updateDataSource(editingId.value, buildPayload())
      notifySuccess('数据源已更新')
    } else {
      await createDataSource(buildPayload())
      notifySuccess('数据源已创建')
    }
    dialogVisible.value = false
    await reload()
  } catch (error) {
    notifyError(errorMessage(error, '保存数据源失败'))
  } finally {
    saving.value = false
  }
}

async function testInDialog(): Promise<void> {
  if (!formRef.value) {
    return
  }
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) {
    return
  }

  testing.value = true
  testResult.value = null
  testPersisted.value = false
  testTargetLabel.value = `${form.host.trim()}:${form.port}`
  try {
    if (editingId.value && !form.password) {
      // 已保存配置（密码在库里）：这次测试会**写回状态与能力**（后端 updateStatus）
      testResult.value = await testStoredDataSource(editingId.value)
      testPersisted.value = true
      // 必须刷新列表：否则"测试通过"但列表还是旧状态，看起来像没生效（现场 2026-12-04 反馈）
      await reload()
    } else {
      // 新建 / 改了密码：用表单里的临时信息试连，**不落库**
      testResult.value = await testConnection(buildPayload())
    }
  } catch (error) {
    notifyError(errorMessage(error, '连接测试失败'))
  } finally {
    testing.value = false
  }
}

function openSchema(row: DataSource): void {
  schemaDatasource.value = row
  schemaVisible.value = true
}

/** 进入数据浏览/只读查询页（ADR-0042）。 */
function browse(row: DataSource): void {
  void router.push({ name: 'datasource-browse', params: { id: row.id } })
}

async function testRow(row: DataSource): Promise<void> {  testingRowId.value = row.id
  testTargetLabel.value = `${row.name}（${row.host}:${row.port}）`
  try {
    testResult.value = await testStoredDataSource(row.id)
    testPersisted.value = true
    await reload()
  } catch (error) {
    notifyError(errorMessage(error, '连接测试失败'))
  } finally {
    testingRowId.value = ''
  }
}

async function remove(row: DataSource): Promise<void> {
  const confirmed = await confirmDanger(
    `确认删除数据源「${row.name}」？已保存的密码密文会一并删除，且不可恢复。`,
  )
  if (!confirmed) {
    return
  }
  try {
    await deleteDataSource(row.id)
    notifySuccess('数据源已删除')
    await reload()
  } catch (error) {
    notifyError(errorMessage(error, '删除数据源失败'))
  }
}

function formatTime(value?: string): string {
  return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
}

// el-table 插槽中的 row 是 any，这里收敛为带类型的渲染辅助函数，避免模板里做类型断言
function statusLabel(status: DataSourceStatus): string {
  return DATA_SOURCE_STATUS_LABELS[status]
}

/** 能力状态 → 标签文案/颜色（与后端 DataSourceCapabilities 一一对应） */
function capabilityLabel(state: CapabilityState): string {
  return CAPABILITY_LABEL[state] ?? '未检测'
}

function capabilityTag(state: CapabilityState): 'success' | 'danger' | 'info' {
  return CAPABILITY_TAG[state] ?? 'info'
}

function statusTagType(status: DataSourceStatus): 'info' | 'success' | 'danger' {
  return DATA_SOURCE_STATUS_TAG_TYPE[status]
}

onMounted(reload)
</script>

<template>
  <section class="datasource-page da-fill">
    <header class="da-page-head">
      <div class="head-text">
        <!-- 眉标说「这一页是什么」，标题说「在这里做什么」：英文只出现在眉标里，避免与左侧导航重复读一遍 -->
        <p class="da-eyebrow">数据源 · Data Sources</p>
        <div class="title-row">
          <h2>数据源管理</h2>
          <span class="da-count" data-test="ds-total">共 {{ items.length }} 个</span>
          <!-- 「可用 N」原本自己复制了一份浅绿底样式，与 base.css 的 .da-count.ok 打架（暗色下尤其明显），现在直接用全局那一个 -->
          <span v-if="availableCount > 0" class="da-count ok">可用 {{ availableCount }}</span>
        </div>
        <p class="da-page-sub">登记 MySQL 与 Doris 连接。密码加密保存、只写不读，页面与接口都不会回显明文。</p>
      </div>
      <div class="da-page-actions">
        <el-button :loading="loading" data-test="ds-refresh" @click="reload">刷新</el-button>
        <el-button type="primary" data-test="ds-create" @click="openCreate">新建数据源</el-button>
      </div>
    </header>

    <el-table
      v-loading="loading"
      size="small"
      :data="items"
      class="ds-table"
      data-test="ds-table"
      empty-text="暂无数据源，请先新建"
    >
      <el-table-column prop="name" label="名称" min-width="180">
        <template #default="{ row }">
          <div class="ds-name">{{ row.name }}</div>
          <div v-if="row.description" class="ds-desc" :title="row.description">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="类型" width="92">
        <template #default="{ row }">
          <!-- 类型是「分类」不是「状态」：用中性 chip，不参与红黄绿语义，一屏也不会出现一排彩色标签 -->
          <span class="da-chip">{{ DATA_SOURCE_TYPE_LABELS[row.type as DataSourceType] }}</span>
        </template>
      </el-table-column>
      <el-table-column label="地址" min-width="200">
        <template #default="{ row }">
          <!-- 主机:端口 必须一行显示：CSV 式的「host:port / http:port」折行后，端口看起来像另一个地址 -->
          <span class="addr">
            <span class="da-mono">{{ row.host }}:{{ row.port }}</span>
            <span v-if="row.httpPort" class="http-port">· http:{{ row.httpPort }}</span>
          </span>
        </template>
      </el-table-column>
      <el-table-column label="库 / 账号" min-width="160">
        <template #default="{ row }">
          <!-- 库名与账号是「要逐个字符对着看」的内容，改等宽 + 次要色，避免与名称列抢注意力 -->
          <span class="db-account da-mono">{{ row.database || '—' }} / {{ row.username }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态与能力" width="200">
        <template #default="{ row }">
          <div class="status-cell">
            <!--
              主状态改成「圆点 + 文字」而不是实心标签：整张表每行都挂标签时，
              真正异常的那一行反而埋进同一片彩色块里；状态色只落在 7px 的圆点上（见 base.css .da-dot 的注释）。
              ds-state--/cap-- 的色调后缀直接复用 statusTagType / capabilityTag 的结果，
              状态 → 颜色的映射只有 types/datasource.ts 一处，不在这里再抄一份。
            -->
            <span class="ds-state" :class="`ds-state--${statusTagType(row.status)}`">
              <i class="da-dot" aria-hidden="true" />{{ statusLabel(row.status) }}
            </span>
            <!--
              能力分项：CDC 已由「权限预检 + binlog 预检」真实探测（2026-12-03），
              未跑过/旧明细才是「未检测」；不要把 NOT_TESTED 画成可用。
              三项排成可换行的一行「点 + 名 + 结论」：三个等宽标签并排时会把列顶宽，
              竖排三行又会把行高从 34px 抬到 70px 以上。
            -->
            <div v-if="row.capabilities" class="caps" :data-test="`ds-caps-${row.id}`">
              <span
                class="cap"
                :class="`cap--${capabilityTag(row.capabilities.jdbc)}`"
                :data-test="`ds-cap-jdbc-${row.id}`"
              >
                <i class="da-dot" aria-hidden="true" />JDBC {{ capabilityLabel(row.capabilities.jdbc) }}
              </span>
              <span
                class="cap"
                :class="`cap--${capabilityTag(row.capabilities.cdc)}`"
                :data-test="`ds-cap-cdc-${row.id}`"
              >
                <i class="da-dot" aria-hidden="true" />CDC {{ capabilityLabel(row.capabilities.cdc) }}
              </span>
              <span
                v-if="row.type === 'DORIS'"
                class="cap"
                :class="`cap--${capabilityTag(row.capabilities.streamLoad)}`"
                :data-test="`ds-cap-stream-${row.id}`"
              >
                <i class="da-dot" aria-hidden="true" />StreamLoad {{ capabilityLabel(row.capabilities.streamLoad) }}
              </span>
            </div>
            <!-- 快照不加锁是权限受限现场的常见配置，列表里要能一眼看出来；用浅琥珀 badge 而不是警告标签，避免与「失败」同色 -->
            <span
              v-if="row.snapshotLockingMode === 'NONE'"
              class="da-chip no-lock"
              :data-test="`ds-no-lock-${row.id}`"
            >快照不加锁</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="最近检测" width="150">
        <template #default="{ row }">
          <span class="da-num last-check" :title="row.lastCheckedAt">{{ formatTime(row.lastCheckedAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <div class="actions">
            <el-button
              link
              type="primary"
              :loading="testingRowId === row.id"
              data-test="ds-row-test"
              @click="testRow(row as DataSource)"
            >
              测试
            </el-button>
            <el-button link data-test="ds-row-schema" @click="openSchema(row as DataSource)">结构</el-button>
            <el-button link data-test="ds-row-browse" @click="browse(row as DataSource)">浏览</el-button>
            <el-button link data-test="ds-row-edit" @click="openEdit(row as DataSource)">编辑</el-button>
            <el-button link type="danger" data-test="ds-row-delete" @click="remove(row as DataSource)">删除</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <ConnectionTestResultPanel :result="testResult" :target-label="testTargetLabel" />

    <el-dialog
      v-model="dialogVisible"
      :title="isEditing ? '编辑数据源' : '新建数据源'"
      width="620px"
      class="ds-dialog"
      data-test="ds-dialog"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="110px">
        <el-form-item label="名称" prop="name">
          <el-input v-model="form.name" maxlength="100" placeholder="如：业务库-只读" data-test="ds-name" />
        </el-form-item>
        <el-form-item label="类型" prop="type">
          <el-select v-model="form.type" class="full" data-test="ds-type" @change="onTypeChange">
            <el-option label="MySQL" value="MYSQL" />
            <el-option label="Doris" value="DORIS" />
          </el-select>
        </el-form-item>
        <el-form-item label="主机" prop="host">
          <el-input v-model="form.host" placeholder="主机名或 IP（不要带协议、端口、路径）" data-test="ds-host" />
        </el-form-item>
        <el-form-item label="JDBC 端口" prop="port">
          <el-input-number v-model="form.port" :min="1" :max="65535" :controls="false" data-test="ds-port" />
          <span class="field-hint">MySQL 默认 3306；Doris FE 查询端口默认 9030</span>
        </el-form-item>
        <el-form-item v-if="form.type === 'DORIS'" label="FE HTTP 端口">
          <el-input-number v-model="form.httpPort" :min="1" :max="65535" :controls="false" data-test="ds-http-port" />
          <span class="field-hint">用于 Stream Load 与健康检查，默认 8030</span>
        </el-form-item>
        <el-form-item label="库名">
          <el-input v-model="form.database" maxlength="64" placeholder="可选，默认库" />
        </el-form-item>
        <el-form-item label="账号" prop="username">
          <el-input v-model="form.username" maxlength="100" placeholder="只读账号 / 同步账号" data-test="ds-username" />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            autocomplete="new-password"
            :placeholder="isEditing ? '留空表示不修改已保存密码' : '仅提交给后端加密保存，不回显'"
            data-test="ds-password"
          />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.description" maxlength="500" placeholder="可选" />
        </el-form-item>
        <!--
          源库时区只对 MySQL 有意义：CDC 提交时 Debezium 会强校验，不一致作业启动即崩。
          留空走后端自动探测；这里填的值优先级更高（见 ADR-0054）。
        -->
        <el-form-item v-if="form.type === 'MYSQL'" label="服务器时区">
          <el-input
            v-model="form.timeZone"
            maxlength="64"
            placeholder="留空=提交时自动探测，例如 GMT+08:00"
            data-test="ds-timezone"
          />
          <el-text size="small" type="info" class="field-note">
            必须与源库一致；填 GMT+08:00 或 Asia/Shanghai，不要用 CST 这类有歧义的缩写
          </el-text>
        </el-form-item>
        <!--
          快照加锁策略：现场 DBA 常只卡 RELOAD（FLUSH TABLES WITH READ LOCK 需要它）。
          打开后生成的 YAML 带 debezium.snapshot.locking.mode: none，快照阶段不取全局读锁。
          代价必须写在界面上：初始快照不再保证时间点一致。
        -->
        <el-form-item v-if="form.type === 'MYSQL'" label="快照加锁">
          <el-switch
            :model-value="form.snapshotLockingMode === 'NONE'"
            active-text="不加锁（免 RELOAD）"
            inactive-text="默认加锁"
            data-test="ds-snapshot-locking"
            @update:model-value="onSnapshotLockingChange"
          />
          <el-text size="small" type="info" class="field-note">
            打开后不再需要 RELOAD / FLUSH_TABLES 权限；代价是初始快照不保证时间点一致
          </el-text>
        </el-form-item>
      </el-form>

      <ConnectionTestResultPanel :result="testResult" :target-label="testTargetLabel" />
      <p v-if="testResult && !testPersisted" class="test-hint" data-test="ds-test-not-persisted">
        临时测试：本次用的是表单里尚未保存的信息，<b>不会写入列表状态</b>；
        保存后平台会自动探测并记录（已保存的数据源可直接点行内「调试」写入状态）。
      </p>

      <template #footer>
        <div class="dialog-footer">
          <el-button :loading="testing" data-test="ds-dialog-test" @click="testInDialog">测试连接</el-button>
          <div>
            <el-button @click="dialogVisible = false">取消</el-button>
            <el-button type="primary" :loading="saving" data-test="ds-submit" @click="submit">保存</el-button>
          </div>
        </div>
      </template>
    </el-dialog>

    <TableSchemaDialog v-model="schemaVisible" :datasource="schemaDatasource" />
  </section>
</template>

<style scoped>
.datasource-page {
  /* 间距由 .da-fill 的 gap 统一提供，这里不再叠加自己的 gap */
  padding: 0;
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
 * 名称两行：主名 + 备注。
 * 备注单行省略（title 兜底全文）：不省略时一条长备注会把整行从 34px 撑到 60px，
 * 一屏少看两行数据，而多数备注只是「XX 库的只读副本」这类可推断信息。
 */
.ds-name {
  font-weight: var(--da-weight-semibold);
  line-height: 1.4;
  color: var(--da-text-strong);
}

.ds-desc {
  margin-top: 1px;
  overflow: hidden;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.35;
  white-space: nowrap;
  text-overflow: ellipsis;
}

/*
 * 状态区纵向三行（主状态 / 能力 / 不加锁），而不是并排三个标签：
 * 并排时「JDBC 未检测」这种最长文案会把列顶到 260px 以上，且换行后各行高度不齐。
 */
.status-cell {
  display: flex;
  flex-direction: column;
  gap: 3px;
  align-items: flex-start;
  line-height: 1.35;
}

.ds-state,
.cap {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
}

.ds-state {
  font-weight: var(--da-weight-medium);
  color: var(--da-text-strong);
}

/* 能力项比主状态弱一档；12px 是正文下限，不再往下压 */
.cap {
  font-size: var(--da-font-sm);
  color: var(--da-text-muted);
}

/*
 * 状态色只染 7px 圆点，文字保持正文色：
 * 整行都上色时（原来的三枚 plain 标签），几十行里真正的失败行反而看不出差别。
 * 这里的 success / danger / info 后缀直接来自 statusTagType()、capabilityTag()，
 * 状态 → 颜色的映射仍只有 types/datasource.ts 一处，不在样式里另立一套判断。
 */
.ds-state--success .da-dot,
.cap--success .da-dot {
  background: var(--da-success);
}

.ds-state--danger .da-dot,
.cap--danger .da-dot {
  background: var(--da-danger);
}

.ds-state--info .da-dot,
.cap--info .da-dot {
  background: var(--da-text-faint);
}

.caps {
  display: flex;
  flex-direction: row;
  flex-wrap: wrap;
  gap: 2px var(--da-space-3);
}

/* 「快照不加锁」是代价提示而不是失败：浅琥珀底，不与 danger 抢色 */
.no-lock {
  height: 18px;
  border-color: transparent;
  background: var(--da-warning-soft);
  color: var(--da-warning);
}

.addr {
  display: inline-flex;
  align-items: baseline;
  gap: var(--da-space-1);
  white-space: nowrap;
}

/* 地址与端口是逐个字符核对的次要信息：等宽 + 次要色，把视线留给名称列 */
.addr .da-mono {
  color: var(--da-text-muted);
}

.http-port {
  font-size: var(--da-font-sm);
  color: var(--da-text-faint);
}

.db-account {
  white-space: nowrap;
  color: var(--da-text-muted);
}

.last-check {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  white-space: nowrap;
}

.actions {
  display: flex;
  align-items: center;
}

/* 与任务页一致的紧凑操作列：去掉 EP 相邻按钮的 12px 固定间距，高度保持 32px */
.actions :deep(.el-button.is-link) {
  display: inline-flex;
  align-items: center;
  height: var(--da-control-h);
  margin-left: 0;
  padding: 0 6px;
  font-size: var(--da-font-base);
}

.field-hint {
  margin-left: var(--da-space-3);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  color: var(--da-text-muted);
}

/*
 * 表单里的第二行说明（el-text）。
 * 原来它与输入框同处一个 flex 行：输入框短时说明被挤到右侧、折成两行还紧贴输入框，
 * 看上去像输入框的一部分。这里强制独占一行，与字段标签左对齐。
 */
.field-note {
  flex: 0 0 100%;
  margin-top: var(--da-space-1);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  color: var(--da-text-muted);
}

/* 「临时测试不写状态」的说明：必须看起来是提示，不是错误 */
.test-hint {
  margin: var(--da-space-2) 0 0;
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
  color: var(--da-text-muted);
}

.full {
  width: 100%;
}

/*
 * 弹窗页脚：左「测试连接」/ 右「取消 + 保存」。
 * EP 给相邻按钮固定 12px 左边距，与这里 gap 叠加后右侧两钮间距会变成 20px；
 * 统一清零再用 gap 控制，左右两组才对齐得稳。
 */
.dialog-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--da-space-3);
}

.dialog-footer > div {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
}

.dialog-footer :deep(.el-button) {
  margin-left: 0;
}
</style>
