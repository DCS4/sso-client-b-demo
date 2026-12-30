import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueDevTools from 'vite-plugin-vue-devtools'

// 与后端默认端口一致；更改后端端口时同步修改这里。
// 统一使用 127.0.0.1：Cookie 按主机名共享、端口不隔离，必须和平台登记、SSO 门户使用同一主机名
// （localhost 与 127.0.0.1 是两个不同的 Cookie 主机域，混用会导致登录会话带不过去）。
const backendUrl = 'http://127.0.0.1:18085'
export default defineConfig({
  server: {
    // 显式监听 127.0.0.1，保证浏览器用 http://127.0.0.1:5173 可以访问；
    // 使用期间也请用 127.0.0.1:5173，不要再打开 localhost:5173。
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': backendUrl,
      // 真实页面 URL 必须到达 B 后端守卫，不能由 Vite 静态回退绕过。
      '/pages': backendUrl,
    },
  },
  plugins: [
    vue(),
    vueDevTools(),
  ],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
})
