/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// The browser talks to one origin only: the dev server forwards /api and /auth to gateway-edge,
// so gateway-edge needs no CORS (ADR-0031). How the built files are served is decided in T605.
const gateway = process.env.TRUSTSCF_GATEWAY_URL ?? 'http://localhost:8080'

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': { target: gateway, changeOrigin: true },
      '/auth': { target: gateway, changeOrigin: true },
    },
  },
  build: {
    // Element Plus is imported whole (no extra auto-import plugin, ADR-0031): about 1 MB, fine for a demo.
    chunkSizeWarningLimit: 1200,
  },
  test: {
    environment: 'jsdom',
    include: ['tests/**/*.spec.ts'],
  },
})
