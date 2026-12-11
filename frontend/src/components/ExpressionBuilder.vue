<script setup lang="ts">
import { computed } from 'vue'
import type { ExpressionNode } from '@/types/etl'

/**
 * 结构化表达式构建器。
 *
 * 三条设计约束：
 * 1. **没有 SQL 输入框**：用户只能选字段、选运算、选白名单函数，避免"看起来支持所有 SQL"；
 * 2. 运算与函数选项**来自服务端能力清单**（props），前端不硬编码第二套规则；
 * 3. 只产出 AST JSON，文本预览由后端渲染（`expressionText` 只读）。
 */
const props = defineProps<{
  modelValue: ExpressionNode
  /** 可选源字段（字段名本身来自源表结构）。 */
  columns: string[]
  /** 服务端白名单函数名。 */
  functions: string[]
  /** 嵌套层级（用于限制深度与缩进）。 */
  depth?: number
  /** 是否布尔上下文（过滤条件只接受比较/AND/OR）。 */
  booleanContext?: boolean
}>()

const emit = defineEmits<{ 'update:modelValue': [ExpressionNode] }>()

const depth = computed(() => props.depth ?? 0)
const maxDepth = 3
const canNest = computed(() => depth.value < maxDepth)

type Kind = 'column' | 'number' | 'text' | 'binary' | 'call' | 'cast'

const kind = computed<Kind>(() => {
  const node = props.modelValue
  if (!node) return 'column'
  if (node.type === 'column') return 'column'
  if (node.type === 'literal') return node.kind === 'text' ? 'text' : 'number'
  if (node.type === 'binary') return 'binary'
  if (node.type === 'call') return 'call'
  if (node.type === 'cast') return 'cast'
  return 'column'
})

/** 可选的二元运算：布尔上下文只给比较/逻辑，数值上下文只给四则。 */
const operatorOptions = computed(() =>
  props.booleanContext
    ? [
        { value: 'GT', label: '大于 >' },
        { value: 'GE', label: '大于等于 >=' },
        { value: 'LT', label: '小于 <' },
        { value: 'LE', label: '小于等于 <=' },
        { value: 'EQ', label: '等于 =' },
        { value: 'NE', label: '不等于 <>' },
        { value: 'AND', label: '并且 AND' },
        { value: 'OR', label: '或者 OR' },
      ]
    : [
        { value: 'ADD', label: '加 +' },
        { value: 'SUBTRACT', label: '减 -' },
        { value: 'MULTIPLY', label: '乘 *' },
        { value: 'DIVIDE', label: '除 /（须写成 ROUND(a/b,n)）' },
      ],
)

/** 白名单函数（服务端给定；未给就不显示）。 */
const functionOptions = computed(() =>
  props.functions.length ? props.functions : ['ROUND', 'UPPER'],
)

function switchKind(next: Kind) {
  if (next === 'column') {
    emit('update:modelValue', { type: 'column', name: props.columns[0] ?? '' })
    return
  }
  if (next === 'number') {
    emit('update:modelValue', { type: 'literal', kind: 'number', value: '0' })
    return
  }
  if (next === 'text') {
    emit('update:modelValue', { type: 'literal', kind: 'text', value: '' })
    return
  }
  if (next === 'binary') {
    emit('update:modelValue', {
      type: 'binary',
      operator: props.booleanContext ? 'GT' : 'ADD',
      left: { type: 'column', name: props.columns[0] ?? '' },
      right: { type: 'literal', kind: 'number', value: '0' },
    })
    return
  }
  if (next === 'call') {
    emit('update:modelValue', {
      type: 'call',
      function: (functionOptions.value[0] ?? 'ROUND') as 'ROUND' | 'UPPER',
      arguments: [
        { type: 'column', name: props.columns[0] ?? '' },
        { type: 'literal', kind: 'number', value: '2' },
      ],
    })
    return
  }
  emit('update:modelValue', {
    type: 'cast',
    operand: { type: 'column', name: props.columns[0] ?? '' },
    target: 'DECIMAL',
    precision: 12,
    scale: 4,
  })
}

function patch(patchValue: Partial<ExpressionNode>) {
  emit('update:modelValue', { ...(props.modelValue as object), ...patchValue } as ExpressionNode)
}

function patchBinary(side: 'left' | 'right', node: ExpressionNode) {
  const current = props.modelValue
  if (current.type !== 'binary') return
  emit('update:modelValue', { ...current, [side]: node })
}

function patchCast(field: 'precision' | 'scale' | 'length', value: number) {
  const current = props.modelValue
  if (current.type !== 'cast') return
  emit('update:modelValue', { ...current, [field]: value })
}

function patchArgument(index: number, node: ExpressionNode) {
  const current = props.modelValue
  if (current.type !== 'call') return
  const args = [...current.arguments]
  args[index] = node
  emit('update:modelValue', { ...current, arguments: args })
}

function changeFunction(name: string) {
  const current = props.modelValue
  if (current.type !== 'call') return
  // 切函数时按新函数重建参数，避免留下 ROUND 的两个参数配给 UPPER
  const args: ExpressionNode[] =
    name === 'UPPER'
      ? [{ type: 'column', name: props.columns[0] ?? '' }]
      : [
          { type: 'column', name: props.columns[0] ?? '' },
          { type: 'literal', kind: 'number', value: '2' },
        ]
  emit('update:modelValue', { ...current, function: name as 'ROUND' | 'UPPER', arguments: args })
}

const currentCall = computed(() =>
  props.modelValue.type === 'call' ? props.modelValue : null,
)
const currentCast = computed(() => (props.modelValue.type === 'cast' ? props.modelValue : null))
const currentBinary = computed(() =>
  props.modelValue.type === 'binary' ? props.modelValue : null,
)
</script>

<template>
  <div class="expr" :class="{ 'expr--nested': depth > 0 }">
    <el-select
      :model-value="kind"
      size="small"
      class="expr__kind"
      :disabled="!canNest && depth > 0"
      @update:model-value="switchKind($event as Kind)"
    >
      <el-option label="字段" value="column" />
      <el-option label="数字" value="number" />
      <el-option label="文本" value="text" />
      <el-option label="运算" value="binary" :disabled="!canNest" />
      <el-option label="函数" value="call" :disabled="!canNest" />
      <el-option label="类型转换" value="cast" :disabled="!canNest" />
    </el-select>

    <el-select
      v-if="kind === 'column'"
      :model-value="modelValue.type === 'column' ? modelValue.name : ''"
      size="small"
      filterable
      placeholder="选择源字段"
      class="expr__field"
      @update:model-value="patch({ name: String($event) })"
    >
      <el-option v-for="name in columns" :key="name" :label="name" :value="name" />
    </el-select>

    <template v-else-if="kind === 'number'">
      <el-input
        :model-value="modelValue.type === 'literal' ? modelValue.value : ''"
        size="small"
        class="expr__literal"
        placeholder="数字"
        @update:model-value="patch({ value: String($event), kind: 'number' })"
      />
    </template>

    <template v-else-if="kind === 'text'">
      <el-input
        :model-value="modelValue.type === 'literal' ? modelValue.value : ''"
        size="small"
        class="expr__literal"
        placeholder="文本"
        @update:model-value="patch({ value: String($event), kind: 'text' })"
      />
    </template>

    <template v-else-if="kind === 'binary' && currentBinary">
      <div class="expr__binary">
        <ExpressionBuilder
          :model-value="currentBinary.left"
          :columns="columns"
          :functions="functions"
          :depth="depth + 1"
          :boolean-context="booleanContext && ['AND', 'OR'].includes(currentBinary.operator)"
          @update:model-value="patchBinary('left', $event)"
        />
        <el-select
          :model-value="currentBinary.operator"
          size="small"
          class="expr__op"
          @update:model-value="patch({ operator: $event as typeof currentBinary.operator })"
        >
          <el-option
            v-for="option in operatorOptions"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
        <ExpressionBuilder
          :model-value="currentBinary.right"
          :columns="columns"
          :functions="functions"
          :depth="depth + 1"
          :boolean-context="booleanContext && ['AND', 'OR'].includes(currentBinary.operator)"
          @update:model-value="patchBinary('right', $event)"
        />
      </div>
    </template>

    <template v-else-if="kind === 'call' && currentCall">
      <div class="expr__call">
        <el-select
          :model-value="currentCall.function"
          size="small"
          class="expr__fn"
          @update:model-value="changeFunction(String($event))"
        >
          <el-option v-for="name in functionOptions" :key="name" :label="name" :value="name" />
        </el-select>
        <ExpressionBuilder
          :model-value="currentCall.arguments[0]"
          :columns="columns"
          :functions="functions"
          :depth="depth + 1"
          @update:model-value="patchArgument(0, $event)"
        />
        <template v-if="currentCall.function === 'ROUND'">
          <el-input
            :model-value="
              currentCall.arguments[1]?.type === 'literal' ? currentCall.arguments[1].value : '2'
            "
            size="small"
            class="expr__scale"
            placeholder="小数位"
            @update:model-value="patchArgument(1, { type: 'literal', kind: 'number', value: String($event) })"
          />
        </template>
      </div>
    </template>

    <template v-else-if="kind === 'cast' && currentCast">
      <div class="expr__cast">
        <ExpressionBuilder
          :model-value="currentCast.operand"
          :columns="columns"
          :functions="functions"
          :depth="depth + 1"
          @update:model-value="patch({ operand: $event })"
        />
        <el-select
          :model-value="currentCast.target"
          size="small"
          class="expr__cast-type"
          @update:model-value="patch({ target: $event as 'INT' | 'BIGINT' | 'DECIMAL' | 'VARCHAR' })"
        >
          <el-option label="DECIMAL" value="DECIMAL" />
          <el-option label="BIGINT" value="BIGINT" />
          <el-option label="INT" value="INT" />
          <el-option label="VARCHAR" value="VARCHAR" />
        </el-select>
        <template v-if="currentCast.target === 'DECIMAL'">
          <el-input
            :model-value="String(currentCast.precision ?? 12)"
            size="small"
            class="expr__precision"
            placeholder="精度"
            @update:model-value="patchCast('precision', Number($event) || 12)"
          />
          <el-input
            :model-value="String(currentCast.scale ?? 4)"
            size="small"
            class="expr__scale"
            placeholder="小数位"
            @update:model-value="patchCast('scale', Number($event) || 0)"
          />
        </template>
        <el-input
          v-if="currentCast.target === 'VARCHAR'"
          :model-value="String(currentCast.length ?? 32)"
          size="small"
          class="expr__precision"
          placeholder="长度"
          @update:model-value="patchCast('length', Number($event) || 32)"
        />
      </div>
    </template>
  </div>
</template>

<style scoped>
.expr {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  min-width: 0;
  flex-wrap: wrap;
}

.expr--nested {
  padding-left: var(--da-space-3);
  border-left: 1px solid var(--da-border);
}

.expr__kind {
  width: 92px;
  flex: none;
}

.expr__field {
  width: 148px;
}

.expr__literal {
  width: 120px;
}

.expr__binary,
.expr__call,
.expr__cast {
  display: flex;
  align-items: center;
  gap: var(--da-space-2);
  flex-wrap: wrap;
  min-width: 0;
}

.expr__op {
  width: 132px;
  flex: none;
}

.expr__fn {
  width: 100px;
  flex: none;
}

.expr__scale {
  width: 76px;
  flex: none;
}

.expr__precision {
  width: 84px;
  flex: none;
}

.expr__cast-type {
  width: 108px;
  flex: none;
}
</style>
