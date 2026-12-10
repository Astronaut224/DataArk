<script setup lang="ts">
import { onMounted } from 'vue'
import { useRouter } from 'vue-router'
import MigrationReportPanel from '@/components/migration/MigrationReportPanel.vue'
import { useMigrations } from '@/composables/useMigrations'
import { notifySuccess } from '@/utils/feedback'
import type { MigrationView } from '@/types/task'

/**
 * Kettle 迁移页：只做编排（上传、列表、报告面板），逻辑在 useMigrations 与后端。
 *
 * <p>安全提示必须放在页面上：用户需要知道「平台不会执行文件里的任何内容」，
 * 否则会误以为上传就等于迁移完成。
 */
const { records, current, loading, uploading, error, load, upload, select, replace } = useMigrations()
const router = useRouter()

/** 草稿被重算：替换当前项，让左侧列表标签与右侧报告保持一致 */
function onDraftSaved(record: MigrationView): void {
  replace(record)
}

onMounted(async () => {
  await load()
})

async function onFileChange(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) {
    return
  }
  const views = await upload(file)
  if (views.length) {
    notifySuccess(views.length > 1 ? `已解析 ${views.length} 个文件（压缩包）` : '解析完成，请查看迁移报告')
  }
  // 清空选择，允许重复上传同一个文件
  input.value = ''
}

/**
 * B27：把草稿带到任务页预填。
 *
 * <p>用 query 传 migrationId（而不是把草稿塞进 query）：任务页自己按 id 重新取，
 * 刷新后依然可用，也不用担心 URL 过长。
 */
function onCreateTaskFromDraft() {
  if (!current.value) {
    return
  }
  void router.push({ path: '/tasks', query: { draftFrom: current.value.id } })
}

function formatSize(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`
  }
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}
</script>

<template>
  <section class="page" data-test="migration-page">
    <!--
      页头：眉标 → 标题 + 计数 → 一句话说明。
      改之前这里只有一个裸 h2 加一颗实心主色按钮，页面没有「章节」的起点，
      也没有告诉用户上传后会发生什么；安全提示还混在正文里像一句感叹。
    -->
    <header class="da-page-head">
      <div class="head-text">
        <p class="da-eyebrow">Kettle 迁移 · Migration</p>
        <div class="title-row">
          <h2>Kettle 迁移</h2>
          <span class="da-count">已解析 {{ records.length }} 份</span>
        </div>
        <p class="da-page-sub">
          上传 KJB/KTR/ZIP（压缩包内多个文件逐个解析），得到迁移报告与任务草稿。
          <span class="safety">平台只做只读解析：不执行文件里的 SQL、脚本或命令，不安全内容会被拒绝。</span>
        </p>
      </div>

      <!--
        上传区（纯视觉重构）：原来是一颗实心主色按钮 + 一行小字，
        既不像「选文件的地方」，又与全站「石墨主按钮」的语言冲突。
        现在做成一条紧凑的虚线投放区：左缘一道琥珀刻度线指出主入口，
        第二行用等宽字体列出允许的扩展名（等宽让 .kjb / .ktr / .zip 一眼可比）。

        刻意保留原样的部分：仍是最初那个 <input type="file">（type/accept/data-test/disabled/change
        一个都没动），仍然被 <label> 包住——点整块区域等于点隐藏的文件框，
        键盘 Tab 与读屏软件看到的还是同一个原生控件，不引入任何新状态或新交互。
      -->
      <div class="da-page-actions">
        <label class="drop-zone" :class="{ 'is-busy': uploading }">
          <input
            type="file"
            accept=".kjb,.ktr,.zip"
            data-test="migration-file"
            :disabled="uploading"
            @change="onFileChange"
          />
          <span class="drop-zone__main">{{ uploading ? '解析中…' : '上传并解析' }}</span>
          <span class="drop-zone__hint">支持 .kjb / .ktr / .zip</span>
        </label>
      </div>
    </header>

    <el-alert
      v-if="error"
      class="upload-error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      data-test="migration-error"
    />

    <!--
      两栏：左侧记录列表（窄、粘住）| 右侧报告（吃掉剩余宽度）。
      `minmax(0, 1fr)` 而不是 `1fr`：报告里的 el-table 最小内容宽会把整页顶出横向滚动，
      右侧半截被推到视口外（历史现场：表映射的目标表列就是这样消失的）。
    -->
    <div class="content">
      <div class="list-col">
        <!--
          记录列表从 el-table 换成自带发丝线的清单：
          窄栏里的表格要么横向滚动、要么把文件名挤成一行省略号，
          而这栏最该读清楚的就是文件名。清单每行是「等宽文件名 + 类型/大小次行 + 结论标签」，
          选中行用琥珀左刻度 + 浅底，和全站 current-row 的语言一致。
        -->
        <div v-loading="loading" class="list-panel da-panel" data-test="migration-list">
          <div class="da-panel__head">
            <span class="da-panel__title">迁移记录</span>
            <span class="da-panel__hint">点一行查看报告</span>
          </div>

          <ul v-if="records.length" class="record-list">
            <li
              v-for="record in records"
              :key="record.id"
              class="record-item"
              :class="{ 'is-active': current?.id === record.id }"
            >
              <button type="button" class="record-btn" @click="select(record)">
                <span class="record-text">
                  <span class="record-name da-mono">{{ record.fileName }}</span>
                  <span class="record-meta">
                    {{ record.kind }} · {{ formatSize(record.fileSize) }}
                    <template v-if="record.unsupported > 0"> · {{ record.unsupported }} 步不支持</template>
                  </span>
                </span>
                <el-tag :type="record.migratable ? 'success' : 'warning'" size="small" effect="plain">
                  {{ record.migratable ? '是' : '需人工' }}
                </el-tag>
              </button>
            </li>
          </ul>

          <div v-else class="da-empty">
            <p class="da-empty__title">还没有迁移记录</p>
            <p class="da-empty__hint">用上方的投放区选一个 KTR / KJB，解析完成后这里会出现记录。</p>
          </div>
        </div>
      </div>

      <div class="report-col">
        <MigrationReportPanel
          v-if="current"
          :record="current"
          @create-task="onCreateTaskFromDraft"
          @saved="onDraftSaved"
        />
        <div v-else class="da-panel">
          <div class="da-empty">
            <p class="da-empty__title">还没有迁移记录：上传一个 KTR 试试</p>
            <p class="da-empty__hint">
              解析只读取作业结构，不会执行文件里的 SQL、脚本或命令；报告会显示步骤支持情况与表映射草稿。
            </p>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.page {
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
 * 安全提示：原来是整段橙色文字，紧跟在正文句号后面——读起来像一句「出错信息」，
 * 但它其实是使用前提。改成正文色 + 左侧 2px 琥珀刻度，单独成行，
 * 让人先读到「上传能得到什么」，再读到「平台不会做什么」。
 * 琥珀只占这一条 2px 的刻度，不铺底色，避免页头出现第二个色块。
 */
.safety {
  display: block;
  margin-top: 3px;
  padding-left: var(--da-space-2);
  border-left: 2px solid var(--da-accent);
  color: var(--da-text);
  font-size: var(--da-font-sm);
  line-height: var(--da-line-relaxed);
}

/* ── 上传投放区 ─────────────────────────────────────────────── */
.drop-zone {
  position: relative;
  display: inline-flex;
  flex-direction: column;
  gap: 1px;
  min-width: 210px;
  padding: var(--da-space-2) var(--da-space-3) var(--da-space-2) 13px;
  border: 1px dashed var(--da-border-strong);
  border-radius: var(--da-radius);
  background: var(--da-surface);
  cursor: pointer;
  transition: border-color var(--da-dur-fast) var(--da-ease), background-color var(--da-dur-fast) var(--da-ease);
}

/* 左缘琥珀刻度：主入口的标记。用 2px 而不是整块填色，页头不会变成两个色块 */
.drop-zone::before {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 2px;
  border-radius: var(--da-radius) 0 0 var(--da-radius);
  background: var(--da-accent);
}

.drop-zone:hover {
  border-color: var(--da-accent-line);
  background: var(--da-surface-2);
}

/* 解析中：虚线转实线，收敛视觉噪声，同时保留「这里仍在处理」的提示 */
.drop-zone.is-busy {
  border-style: solid;
  cursor: progress;
}

.drop-zone.is-busy::before {
  background: var(--da-border-strong);
}

/* 原生文件框视觉隐藏但保留在无障碍树里：用 label 承载点击，键盘与读屏仍命中同一个 input */
.drop-zone input {
  position: absolute;
  width: 1px;
  height: 1px;
  opacity: 0;
  pointer-events: none;
}

/*
 * 隐藏的 input 拿到键盘焦点时，把焦点环画在整块投放区上。
 * 原来 input 是 display:none，Tab 根本落不到上传入口上——键盘用户无法上传文件。
 * 现在 input 可聚焦（1px 透明），焦点由 :focus-within 转译成投放区的一圈琥珀描边。
 */
.drop-zone:focus-within {
  border-color: var(--da-accent-ink);
  box-shadow: 0 0 0 3px var(--da-accent-soft);
}

.drop-zone__main {
  color: var(--da-text-strong);
  font-size: var(--da-font-base);
  font-weight: var(--da-weight-semibold);
  line-height: 1.35;
}

.drop-zone__hint {
  color: var(--da-text-muted);
  font-family: var(--da-font-mono);
  font-size: var(--da-font-2xs);
  line-height: 1.4;
}

.upload-error {
  flex: none;
  margin: 0;
}

/* ── 两栏 ───────────────────────────────────────────────────── */
.content {
  display: grid;
  grid-template-columns: minmax(268px, 320px) minmax(0, 1fr);
  gap: var(--da-space-4);
  align-items: start;
}

.list-col {
  min-width: 0;
  /* 右栏很长时左列表跟着滚走会让人找不到自己在看哪一行，粘住更省事 */
  position: sticky;
  top: 0;
}

.report-col {
  min-width: 0;
}

/*
 * 记录清单：面板本身吃满栏宽，内部自己滚。
 * max-height 让 20 条记录也不把整页顶长——页头与报告首屏仍然可见。
 */
.list-panel {
  min-width: 0;
  max-height: min(560px, calc(100dvh - 250px));
  overflow: hidden;
}

.record-list {
  flex: 1;
  min-height: 0;
  margin: 0;
  padding: 0;
  list-style: none;
  overflow-y: auto;
  overscroll-behavior: contain;
}

/* 行间只保留一条发丝线：密集列表里再加底色分隔会与「选中」抢注意力 */
.record-item {
  position: relative;
  border-bottom: 1px solid var(--da-border);
}

.record-item:last-child {
  border-bottom: 0;
}

/* 选中态：浅暖底 + 琥珀左刻度（与 el-table 的 current-row 同一套语言） */
.record-item.is-active {
  background: var(--da-surface-2);
}

.record-item.is-active::before {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 2px;
  background: var(--da-accent);
}

.record-btn {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--da-space-2);
  width: 100%;
  padding: 7px 10px 7px 12px;
  border: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background-color var(--da-dur-fast) var(--da-ease);
}

.record-btn:hover {
  background: var(--da-surface-3);
}

.record-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

/* 等宽文件名：一眼比对同名不同版本的 KTR（xxx.ktr / xxx_v2.ktr），也允许长名折行 */
.record-name {
  color: var(--da-text-strong);
  font-size: var(--da-font-sm);
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.record-meta {
  color: var(--da-text-muted);
  font-size: var(--da-font-2xs);
  line-height: 1.35;
}

.record-btn :deep(.el-tag) {
  flex: none;
  margin-top: 1px;
}

@media (max-width: 1080px) {
  .content {
    grid-template-columns: minmax(0, 1fr);
  }
  .list-col {
    position: static;
  }
  .list-panel {
    max-height: none;
  }
}
</style>
