import { ElMessage } from 'element-plus/es/components/message/index'
import { ElMessageBox } from 'element-plus/es/components/message-box/index'
// 命令式组件不经过模板编译，需显式引入样式（按需引入模式下没有全量 CSS）
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'

/**
 * 统一的操作反馈。
 *
 * 抽成独立模块有两个目的：UI 文案集中管理；组件测试可以替换为桩，
 * 不必在 jsdom 中模拟 ElMessageBox 的弹层行为。
 */
export async function confirmDanger(message: string, title = '请确认'): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, {
      type: 'warning',
      confirmButtonText: '确认',
      cancelButtonText: '取消',
    })
    return true
  } catch {
    return false
  }
}

export function notifySuccess(message: string): void {
  ElMessage.success(message)
}

export function notifyError(message: string): void {
  ElMessage.error(message)
}

/** 不阻断操作、但需要用户注意的风险提示（比 error 弱、比 success 强）。 */
export function notifyWarning(message: string): void {
  ElMessage.warning(message)
}

/**
 * 中性提示：用于"已受理/正在执行"这类既不是成功也不是失败的中间态。
 *
 * <p>现场反馈：创建核对后提示"执行中"却用了红色错误样式，用户以为失败了。
 * 中间态必须用中性样式，否则"在跑"和"挂了"看起来一模一样。
 */
export function notifyInfo(message: string): void {
  ElMessage.info(message)
}

/** 把未知异常转成可读文案（不泄露内部细节）。 */
export function errorMessage(error: unknown, fallback = '操作失败，请重试'): string {
  return error instanceof Error && error.message ? error.message : fallback
}
