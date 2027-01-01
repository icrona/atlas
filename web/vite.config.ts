/// <reference types="vitest/config" />
import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// "npm run dev" forwards the API path as the container's web server does, so the page uses one origin in both.
const edgeApi = process.env.ATLAS_EDGE_API_URL ?? 'http://127.0.0.1:8080';

export default defineConfig({
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    proxy: { '/dev/v1': edgeApi },
  },
  build: {
    // Nothing becomes a data: URL, which the content security policy would refuse.
    assetsInlineLimit: 0,
  },
  test: {
    environment: 'jsdom',
  },
});
