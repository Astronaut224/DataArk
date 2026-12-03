import { ref } from 'vue'
import { listMigrations, uploadMigration } from '@/api/migration'
import { errorMessage } from '@/utils/feedback'
import type { MigrationView } from '@/types/task'

/**
 * 迁移记录的状态与副作用（T009）。
 *
 * <p>抽成 composable 的原因：上传与列表是**两个独立副作用**，视图只负责编排；
 * 出错信息需要留在页面上（安全拦截原因要能被用户看到），所以 error 也在这里。
 */
export function useMigrations() {
  const records = ref<MigrationView[]>([])
  const current = ref<MigrationView | null>(null)
  const loading = ref(false)
  const uploading = ref(false)
  const error = ref('')

  async function load() {
    loading.value = true
    try {
      const list = await listMigrations()
      records.value = Array.isArray(list) ? list : []
      // 只在没有选中项时自动选第一条，避免刷新把用户正在看的结果顶掉
      if (!current.value && records.value.length) {
        current.value = records.value[0]
      }
    } catch (cause) {
      error.value = errorMessage(cause)
    } finally {
      loading.value = false
    }
  }

  /**
   * 上传并解析。
   *
   * @returns 解析出的记录（zip 可能是多条）；失败时返回空数组并设置 error
   */
  async function upload(file: File): Promise<MigrationView[]> {
    uploading.value = true
    error.value = ''
    try {
      const views = await uploadMigration(file)
      current.value = views[0] ?? null
      await load()
      return views
    } catch (cause) {
      // 安全拦截（XXE/Zip Slip/炸弹）与格式错误都由后端给出可读原因，这里原样展示
      error.value = errorMessage(cause)
      return []
    } finally {
      uploading.value = false
    }
  }

  function select(record: MigrationView | null) {
    current.value = record
  }

  /**
   * 用服务端返回的新视图替换当前项与列表中的同名项（V0.3.0 草稿重算后）。
   *
   * 为什么要同时更新 records：左侧列表显示"可自动迁移/需人工确认"，
   * 只换 current 会让列表标签与右侧报告矛盾。
   */
  function replace(record: MigrationView): void {
    current.value = record
    records.value = records.value.map((item) => (item.id === record.id ? record : item))
  }

  return { records, current, loading, uploading, error, load, upload, select, replace }
}
