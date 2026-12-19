import { defineConfig, devices } from '@playwright/test';

// E2E against a mocked node API (route interception) and injected CIP-30 test wallets that sign with fixed test
// seeds (the ledger tests' TestWallet keys): no chain, no node. The proxy target is never reached, except by the live
// run (e2e/controls-live.spec.ts, skipped unless its ISSUER_LIVE_* variables are set), which sets ISSUER_NODE_URL.
const port = Number(process.env.ISSUER_CONSOLE_PORT ?? 5197);

export default defineConfig({
  testDir: 'e2e',
  timeout: 60_000,
  expect: { timeout: 10_000 },
  workers: 1,
  reporter: [['list']],
  use: { baseURL: `http://localhost:${port}`, trace: 'retain-on-failure', ...devices['Desktop Chrome'],
    viewport: { width: 1280, height: 900 } },
  webServer: {
    command: 'npx vite',
    port,
    reuseExistingServer: false,
    env: { ISSUER_CONSOLE_PORT: String(port), ISSUER_NODE_URL: process.env.ISSUER_NODE_URL ?? 'http://127.0.0.1:9' }
  }
});
