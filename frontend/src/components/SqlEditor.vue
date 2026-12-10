<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { autocompletion, closeBrackets, completionKeymap } from '@codemirror/autocomplete'
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands'
import { MySQL, sql } from '@codemirror/lang-sql'
import { bracketMatching, defaultHighlightStyle, syntaxHighlighting } from '@codemirror/language'
import { Compartment, EditorState, Prec } from '@codemirror/state'
import {
  drawSelection,
  EditorView,
  highlightActiveLine,
  highlightActiveLineGutter,
  keymap,
  lineNumbers,
  placeholder,
} from '@codemirror/view'
import { buildSqlNamespace } from '@/utils/sqlSchema'

/**
 * SQL 编辑器（CodeMirror 6）。
 *
 * 为什么换成 CodeMirror 而不是继续用 textarea：
 * 用户要的是「像 DBeaver/Navicat 那样有语法高亮和表名/字段补全」。
 * 自己用 textarea + 光标算位置做弹层，既做不出高亮，也很难把补全定位做对；
 * CodeMirror 的 `@codemirror/lang-sql` 原生支持 schema 感知补全（表名、`表.` 后的列名、关键字），
 * 正好对上需求，且路由是懒加载的，不会拖慢首屏。
 *
 * 受控组件：`modelValue` 变化时只在不一致时回灌，避免光标被重置。
 */
const props = defineProps<{
  modelValue: string
  /** 数据源里的表名 */
  tables: string[]
  /** 已加载到的列：{ 表名: [列名…] } */
  columnsByTable: Record<string, string[]>
  /**
   * 默认表（左侧当前选中的那张表）。
   *
   * 必须显式给：`@codemirror/lang-sql` 只有在知道"当前默认表"时才会在
   * `SELECT user_` 这种**未限定列名**的上下文里提示字段；否则只给关键字。
   * 实测过：不带它时输入 user_ 只跳出 USER_RESOURCES 之类关键字，用户会以为补全坏了。
   */
  defaultTable?: string
  placeholder?: string
  readonly?: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: string]
  run: []
}>()

const host = ref<HTMLDivElement | null>(null)
const view = shallowRef<EditorView | null>(null)
/** 语言扩展用 Compartment 包起来，schema 变化时热替换，不重建编辑器（不动光标与历史）。 */
const languageSlot = new Compartment()

function languageExtension() {
  return sql({
    dialect: MySQL,
    schema: buildSqlNamespace(props.tables, props.columnsByTable),
    defaultTable: props.defaultTable,
    upperCaseKeywords: true,
  })
}

function createState(): EditorState {
  return EditorState.create({
    doc: props.modelValue,
    extensions: [
      lineNumbers(),
      highlightActiveLineGutter(),
      highlightActiveLine(),
      drawSelection(),
      history(),
      bracketMatching(),
      closeBrackets(),
      autocompletion({ activateOnTyping: true, maxRenderedOptions: 50 }),
      languageSlot.of(languageExtension()),
      syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
      EditorView.lineWrapping,
      EditorView.theme({
        '&': { fontSize: '13px', border: '1px solid var(--el-border-color)', borderRadius: '4px', minHeight: '140px' },
        '.cm-content': { fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', padding: '8px 0' },
        '.cm-gutters': { backgroundColor: 'var(--el-fill-color-light)', border: 'none', color: 'var(--da-text-muted)' },
        '&.cm-focused': { outline: 'none', borderColor: 'var(--el-color-primary)' },
      }),
      placeholder(props.placeholder ?? ''),
      // Ctrl/Cmd+Enter 执行：放在最高优先级，避免被补全/换行的默认键位吃掉
      Prec.highest(
        keymap.of([
          {
            key: 'Mod-Enter',
            run: () => {
              if (!props.readonly) {
                emit('run')
              }
              return true
            },
          },
        ]),
      ),
      keymap.of([...completionKeymap, ...defaultKeymap, ...historyKeymap, indentWithTab]),
      EditorView.updateListener.of((update) => {
        if (update.docChanged) {
          emit('update:modelValue', update.state.doc.toString())
        }
      }),
      EditorState.readOnly.of(props.readonly === true),
    ],
  })
}

onMounted(() => {
  if (!host.value) {
    return
  }
  const instance = new EditorView({ state: createState(), parent: host.value })
  view.value = instance
})

onBeforeUnmount(() => {
  view.value?.destroy()
  view.value = null
})

// 外部改值（例如"插入当前表 SELECT"按钮）：只在真的不同才 dispatch，避免光标跳到开头
watch(
  () => props.modelValue,
  (next) => {
    const instance = view.value
    if (!instance) {
      return
    }
    const current = instance.state.doc.toString()
    if (next !== current) {
      instance.dispatch({ changes: { from: 0, to: current.length, insert: next } })
    }
  },
)

// 表/列变化（切表、懒加载列完成）时热替换语言扩展，补全立刻用上新 schema
watch(
  () => [props.tables, props.columnsByTable, props.defaultTable] as const,
  () => {
    view.value?.dispatch({
      effects: languageSlot.reconfigure(languageExtension()),
    })
  },
  { deep: true },
)

defineExpose({
  focus: () => view.value?.focus(),
  /** 在光标处插入文本（供"用当前表生成 SELECT"使用） */
  insert: (text: string) => {
    const instance = view.value
    if (!instance) {
      return
    }
    const { from, to } = instance.state.selection.main
    instance.dispatch({ changes: { from, to, insert: text }, selection: { anchor: from + text.length } })
    instance.focus()
  },
})
</script>

<template>
  <div ref="host" class="sql-editor" data-test="sql-editor" />
</template>

<style scoped>
.sql-editor {
  display: block;
}

/*
 * 边框与圆角对齐全站输入框（base.css 的 .el-input__wrapper：1px 发丝线 + --da-radius）。
 * 原来写死「1px var(--el-border-color) + 4px 圆角」：比它旁边的输入框更方、更深、更灰，
 * 同一列里看起来像另一种控件（2026-12 视觉走查）。
 * 这里用更高优先级覆盖 CodeMirror 自己注入的 theme，不改编辑器脚本里的样式表。
 */
.sql-editor :deep(.cm-editor) {
  min-height: 140px;
  max-height: 320px;
  overflow: auto;
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius);
  background: var(--da-surface);
  transition: border-color var(--da-dur-fast) var(--da-ease), box-shadow var(--da-dur-fast) var(--da-ease);
}

.sql-editor :deep(.cm-editor:hover) {
  border-color: var(--da-border-strong);
}

/* 聚焦与输入框同一套语言：琥珀描边 + 一圈极浅光晕；颜色全部走 token，暗色自动跟随 */
.sql-editor :deep(.cm-editor.cm-focused) {
  outline: none;
  border-color: var(--da-accent-ink);
  box-shadow: 0 0 0 3px var(--da-accent-soft);
}

/* 行号槽：凹陷底 + 右侧发丝线，把「代码区」和「行号区」分成两层，而不是一整块灰 */
.sql-editor :deep(.cm-gutters) {
  border-right: 1px solid var(--da-border);
  background: var(--da-bg-sunken);
  color: var(--da-text-faint);
}

.sql-editor :deep(.cm-activeLineGutter) {
  background: transparent;
  color: var(--da-text-muted);
}

.sql-editor :deep(.cm-activeLine) {
  background: var(--da-surface-2);
}

.sql-editor :deep(.cm-content) {
  color: var(--da-text);
  font-size: var(--da-font-base);
}

/*
 * 占位文案原来用 EP 的占位色变量，而这个颜色只对输入框生效，
 * 在 CodeMirror 里落到继承色上、与真正的 SQL 分不开。这里显式给 faint。
 */
.sql-editor :deep(.cm-placeholder) {
  color: var(--da-text-faint);
}

/* 补全弹层与全站下拉同材质：白纸 + 发丝线 + 轻投影（EP 的 popper 皮肤管不到 CM 的 tooltip） */
.sql-editor :deep(.cm-tooltip) {
  border: 1px solid var(--da-border);
  border-radius: var(--da-radius-sm);
  background: var(--da-surface);
  box-shadow: var(--da-shadow-md);
}

.sql-editor :deep(.cm-tooltip-autocomplete ul li[aria-selected]) {
  background: var(--da-accent-soft);
  color: var(--da-text-strong);
}
</style>
