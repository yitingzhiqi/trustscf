/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// The browser talks to one origin only: the dev server forwards /api and /auth to gateway-edge,
// so gateway-edge needs no CORS (ADR-0031). The built files are served the same way by `vite preview`
// in the web demo environment (make demo-web, T605, ADR-0031 补充).
const gateway = process.env.TRUSTSCF_GATEWAY_URL ?? 'http://localhost:8080'
// With the closing slash: /api-docs/ of the static site (T613) is a page, not a backend call.
const proxy = {
  '/api/': { target: gateway, changeOrigin: true },
  '/auth/': { target: gateway, changeOrigin: true },
}

// `--mode static` (T607) builds the pages with the recorded answers instead of a gateway, under relative paths
// and hash routes, into dist-static: any static host (an artifact, GitHub Pages) can serve it.
export default defineConfig(({ mode }) => ({
  plugins: [vue()],
  base: mode === 'static' ? './' : '/',
  server: {
    port: 5173,
    strictPort: true,
    proxy,
  },
  preview: {
    host: '127.0.0.1',
    port: 4173,
    strictPort: true,
    proxy,
  },
  build: {
    // Element Plus is imported whole (no extra auto-import plugin, ADR-0031): about 1 MB, fine for a demo.
    chunkSizeWarningLimit: 1200,
    outDir: mode === 'static' ? 'dist-static' : 'dist',
  },
  test: {
    environment: 'jsdom',
    include: ['tests/**/*.spec.ts'],
  },
}))
