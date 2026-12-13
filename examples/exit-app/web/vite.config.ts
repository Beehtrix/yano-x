import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { defineConfig } from 'vitest/config';

// The page calls the exit builder at the URL in public/exit-app.json (or ?builder=, or the URL set in the page). An
// empty builder URL means this origin: in development the dev server proxies /api to EXIT_BUILDER_URL.
const builder = process.env.EXIT_BUILDER_URL ?? 'http://localhost:8787';
const port = Number(process.env.EXIT_APP_PORT ?? 5189);

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: { port, strictPort: true, proxy: { '/api': builder } },
  preview: { port, strictPort: true, proxy: { '/api': builder } },
  // Unit tests run in node; component tests (*.test.tsx) opt into jsdom with a @vitest-environment docblock.
  test: { include: ['src/**/*.test.{ts,tsx}'], environment: 'node' }
});
