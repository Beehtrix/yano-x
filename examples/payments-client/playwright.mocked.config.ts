import { defineConfig, devices } from '@playwright/test';

// E2E against a mocked node API (route interception) and an injected CIP-30 test wallet: no chain, no node, no
// DevKit. Covers what a holder sees of ADR-066 asset controls and captures docs/screenshots/controls-*.png.
const port = Number(process.env.PAYMENTS_MOCKED_PORT ?? 5199);

export default defineConfig({
  testDir: 'e2e/mocked',
  timeout: 60_000,
  expect: { timeout: 10_000 },
  workers: 1,
  reporter: [['list']],
  use: { baseURL: `http://localhost:${port}`, trace: 'retain-on-failure', ...devices['Desktop Chrome'],
    viewport: { width: 1280, height: 860 } },
  webServer: {
    command: 'npx vite',
    port,
    reuseExistingServer: false,
    // The proxy target is never reached: every /api call is intercepted by the spec.
    env: { PAYMENTS_CLIENT_PORT: String(port), PAYMENTS_NODE_URL: 'http://127.0.0.1:9' }
  }
});
