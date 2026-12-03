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
    <header class="da-page-head">
      <div class="head-text">
        <div class="title-row">
          <h2>Kettle 迁移</h2>
          <span class="da-count">已解析 {{ records.length }} 份</span>
        </div>
        <p class="da-page-sub">
          上传 KJB/KTR/ZIP，得到迁移报告与任务草稿。
          <span class="warn">平台只做只读解析：不执行文件里的 SQL、脚本或命令，不安全内容会被拒绝。</span>
        </p>
      </div>
      <div class="upload">
        <label class="upload-button">
          <input
            type="file"
            accept=".kjb,.ktr,.zip"
            data-test="migration-file"
            :disabled="uploading"
            @change="onFileChange"
          />
          <span>{{ uploading ? '解析中…' : '上传并解析' }}</span>
        </label>
        <span class="hint">支持 .kjb / .ktr / .zip（包内多个文件逐个解析）</span>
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
      左列表固定 280~340px、右报告 minmax(0, 1fr)：
      原来写成 `1fr`，而 el-table 的内容宽度是它的最小尺寸，结果是整页横向溢出，
      报告右侧半截被推到视口外（截图里「表映射草稿」的目标表列就是这样消失的）。
    -->
    <div class="content">
      <div class="list-col">
        <el-table
          :data="records"
          size="small"
          highlight-current-row
          :loading="loading"
          data-test="migration-list"
          @current-change="(row: MigrationView | null) => select(row)"
        >
          <!--
            窄栏里放 5 列必然横向滚动（≥420px 才会全显示）。类型/大小并进文件名副行后只要 2 列，
            三类信息一个都不少，也不再需要左右拖动才能看到「可迁移」。
          -->
          <el-table-column label="文件" min-width="150">
            <template #default="{ row }">
              <div class="da-mono file-name">{{ row.fileName }}</div>
              <div class="file-meta">
                {{ row.kind }} · {{ formatSize(row.fileSize) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column label="可迁移" width="112">
            <template #default="{ row }">
              <el-tag :type="row.migratable ? 'success' : 'warning'" size="small">
                {{ row.migratable ? '是' : '需人工' }}
              </el-tag>
              <span v-if="row.unsupported > 0" class="unsupported">{{ row.unsupported }} 步不支持</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="report-col">
        <MigrationReportPanel
          v-if="current"
          :record="current"
          @create-task="onCreateTaskFromDraft"
          @saved="onDraftSaved"
        />
        <el-empty v-else description="还没有迁移记录：上传一个 KTR 试试" />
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

.warn {
  color: var(--el-color-warning);
}

.upload {
  display: flex;
  flex: none;
  flex-direction: column;
  align-items: flex-end;
  gap: 2px;
}

.upload-button {
  display: inline-flex;
  align-items: center;
  height: var(--da-control-h);
  padding: 0 var(--da-space-4);
  border-radius: 4px;
  background: var(--el-color-primary);
  color: #fff;
  cursor: pointer;
  font-size: var(--da-font-base);
}

.upload-button:hover {
  background: var(--el-color-primary-light-3);
}

.upload-button input {
  display: none;
}

.hint {
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
}

.upload-error {
  flex: none;
}

.content {
  display: grid;
  grid-template-columns: minmax(280px, 340px) minmax(0, 1fr);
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

.file-name {
  overflow-wrap: anywhere;
  line-height: 1.35;
}

.file-meta {
  margin-top: 1px;
  color: var(--da-text-muted);
  font-size: var(--da-font-sm);
  line-height: 1.3;
}

.unsupported {
  display: block;
  margin-top: 2px;
  color: var(--el-color-warning);
  font-size: var(--da-font-sm);
  line-height: 1.3;
}

@media (max-width: 1080px) {
  .content {
    grid-template-columns: minmax(0, 1fr);
  }
  .list-col {
    position: static;
  }
}
</style>
