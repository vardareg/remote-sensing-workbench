import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

const api = process.env.IYTE_API_ORIGIN ?? 'http://localhost:8080'

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/actuator': api,
      '/api': api,
    },
  },
})
