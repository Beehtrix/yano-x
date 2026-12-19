import { defineConfig, devices } from '@playwright/test';

// E2E against a mocked builder (route interception) and an injected fake CIP-30 wallet: no chain, no node. With
// EXIT_E2E_BASE_URL (e.g. http://localhost:8787, a builder jar serving its bundled UI) the tests open that page and no
// dev server is started.
const port = Number(process.env.EXIT_APP_PORT ?? 5189);
const external = process.env.EXIT_E2E_BASE_URL;

export default defineConfig({
  testDir: 'e2e',
  timeout: 60_000,
  expect: { timeout: 10_000 },
  workers: 1,
  reporter: [['list']],
  use: { baseURL: external ?? `http://localhost:${port}`, trace: 'retain-on-failure', ...devices['Desktop Chrome'] },
  webServer: external ? undefined : {
    command: 'npx vite',
    port,
    reuseExistingServer: false,
    // The proxy target is never reached: every /api call is intercepted by the spec.
    env: { EXIT_APP_PORT: String(port), EXIT_BUILDER_URL: 'http://127.0.0.1:9' }
  }
});
