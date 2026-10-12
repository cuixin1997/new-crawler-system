import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 开发模式：npm run dev → http://localhost:5173（后端已开 CORS，直连 8080 即可）
// 生产构建：npm run build → dist/，由后端 ApiServer 以 /ui/ 路径托管
export default defineConfig({
  plugins: [react()],
  base: '/ui/', // 构建产物资源引用带 /ui/ 前缀，与后端托管路径一致
  server: {
    port: 5173,
  },
})
