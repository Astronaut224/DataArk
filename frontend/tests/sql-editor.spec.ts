import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import SqlEditor from '@/components/SqlEditor.vue'

/**
 * SQL 编辑器（CodeMirror）行为测试。
 *
 * 这里刻意不 stub 编辑器：补全与高亮一旦"只是看起来接上了"，
 * 用户敲字时才会发现问题。用真实 CodeMirror 至少能证明：
 * 编辑器挂载成功、外部改值会同步进文档、Ctrl+Enter 会触发执行事件。
 */
describe('SqlEditor', () => {
  it('挂载出真实编辑器并渲染初始内容', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1', tables: ['orders'], columnsByTable: {} },
      attachTo: document.body,
    })
    await flushPromises()

    expect(wrapper.find('.cm-editor').exists()).toBe(true)
    expect(wrapper.find('.cm-content').text()).toContain('SELECT 1')
    wrapper.unmount()
  })

  it('外部改值会写进文档（切表预填 SELECT 依赖它）', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1', tables: [], columnsByTable: {} },
      attachTo: document.body,
    })
    await flushPromises()

    await wrapper.setProps({ modelValue: 'SELECT * FROM `orders` LIMIT 100' })
    await flushPromises()

    expect(wrapper.find('.cm-content').text()).toContain('FROM `orders`')
    wrapper.unmount()
  })

  it('schema 变化不会重建编辑器（光标与历史要保留）', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT ', tables: ['orders'], columnsByTable: {} },
      attachTo: document.body,
    })
    await flushPromises()
    const before = wrapper.find('.cm-editor').element

    await wrapper.setProps({ tables: ['orders', 'users'], columnsByTable: { orders: ['id'] } })
    await flushPromises()

    expect(wrapper.find('.cm-editor').element).toBe(before)
    wrapper.unmount()
  })

  it('Ctrl+Enter 触发 run 事件', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1', tables: [], columnsByTable: {} },
      attachTo: document.body,
    })
    await flushPromises()

    const content = wrapper.get('.cm-content')
    await content.trigger('keydown', { key: 'Enter', code: 'Enter', ctrlKey: true })

    expect(wrapper.emitted('run')).toHaveLength(1)
    wrapper.unmount()
  })

  it('readonly 时不触发 run', async () => {
    const wrapper = mount(SqlEditor, {
      props: { modelValue: 'SELECT 1', tables: [], columnsByTable: {}, readonly: true },
      attachTo: document.body,
    })
    await flushPromises()

    await wrapper.get('.cm-content').trigger('keydown', { key: 'Enter', code: 'Enter', ctrlKey: true })

    expect(wrapper.emitted('run')).toBeUndefined()
    wrapper.unmount()
  })
})
