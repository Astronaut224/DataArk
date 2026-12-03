import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  test: {
    environment: 'jsdom',
    include: ['tests/**/*.spec.ts'],
    setupFiles: ['tests/setup.ts'],
    server: {
      deps: {
        // element-plus 内部依赖 async-validator 的 CJS 互操作；
        // 不内联时校验器在 jsdom 下会静默失效（validate() 恒返回 true）
        inline: ['element-plus'],
      },
    },
    restoreMocks: true,
    clearMocks: true,
  },
})
