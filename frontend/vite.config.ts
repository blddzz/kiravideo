import vue from '@vitejs/plugin-vue'
import { defineConfig, loadEnv } from 'vite'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'KIRAVIDEO_')
  const proxy = { '/api': env.KIRAVIDEO_API_URL || 'http://127.0.0.1:8080' }
  return {
    plugins: [vue()],
    server: { proxy },
    preview: { proxy },
  }
})
