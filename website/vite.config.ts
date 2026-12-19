import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { resolve } from 'path';

// The dashboard is served by the phone itself (Ktor static files from
// app assets), over plain HTTP on the private Tailscale network.
// `base: './'` makes every asset reference relative so the build works
// no matter which host/port serves it. `fs.allow` lets Vite read the
// shared API contract types from ../shared.
export default defineConfig({
  base: './',
  plugins: [react()],
  resolve: {
    alias: {
      '@shared': resolve(__dirname, '../shared'),
    },
  },
  server: {
    fs: {
      allow: [resolve(__dirname, '..')],
    },
    // Local dev convenience: proxy API calls to a running phone.
    // Set PHANTOM_HOST to the phone's Tailscale IP, e.g.
    // PHANTOM_HOST=100.100.100.100 npm run dev
    proxy: process.env.PHANTOM_HOST
      ? {
          '/api': {
            target: `http://${process.env.PHANTOM_HOST}:8081`,
            changeOrigin: true,
          },
        }
      : undefined,
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: false,
  },
});
