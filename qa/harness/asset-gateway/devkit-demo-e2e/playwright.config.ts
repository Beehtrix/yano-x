import { defineConfig, devices } from '@playwright/test';

// The gateway demo's browser drill; the client dev server must already run (see ../DEVKIT_DEMO.md).
export default defineConfig({
  testDir: '.',
  timeout: 20 * 60_000,
  expect: { timeout: 90_000 },
  workers: 1,
  reporter: [['list']],
  use: {
    baseURL: process.env.PAYMENTS_CLIENT_URL ?? 'http://localhost:5185', actionTimeout: 60_000,
    trace: 'retain-on-failure', ...devices['Desktop Chrome']
  }
});
