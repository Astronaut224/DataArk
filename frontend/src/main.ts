import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import { initTheme } from './composables/useTheme'
// Element Plus 暗色变量表（按 html.dark 生效）。必须在 base.css 之前引入，
// 让我们的 token 覆盖在它之上，而不是被它盖住。
import 'element-plus/theme-chalk/dark/css-vars.css'
// 样式最后引入：按需组件样式先加载，确保自定义主题变量（--el-color-primary 等）覆盖生效
import './styles/base.css'

// 挂载前定主题：避免首屏先渲染浅色再闪成深色
initTheme()

createApp(App).use(router).mount('#app')
