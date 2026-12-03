import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import Components from 'unplugin-vue-components/vite'
import { ElementPlusResolver } from 'unplugin-vue-components/resolvers'
import { defineConfig, loadEnv } from 'vite'

/**
 * 开发期：/api 由 Vite 代理到后端，避免跨域与 CORS 配置。
 * 生产期：前端静态文件与 /api 由同一入口（Nginx）提供，同样保持同源（见 deploy/docker/web）。
 *
 * Element Plus 按需引入：模板中的 el-* 组件与 v-loading 指令在编译期由
 * unplugin-vue-components 改写为具体模块与样式，避免全量注册（全量包约 980 kB）。
 * 命令式组件（ElMessage / ElMessageBox）在 utils/feedback.ts 中显式引入并附带样式。
 */
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const proxyTarget = env.DATAARK_WEB_PROXY_TARGET || 'http://127.0.0.1:8080'
  const port = Number(env.DATAARK_WEB_PORT || 5173)

  return {
    plugins: [
      vue(),
      Components({
        resolvers: [ElementPlusResolver({ importStyle: 'css' })],
        // 不生成 components.d.ts：组件由编译期插件解析，模板类型检查关闭 strictTemplates
        dts: false,
      }),
    ],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
    server: {
      host: '127.0.0.1',
      port,
      strictPort: true,
      proxy: {
        '/api': {
          target: proxyTarget,
          changeOrigin: true,
        },
      },
    },
    build: {
      outDir: 'dist',
      sourcemap: false,
    },
  }
})
