import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: './tests/browser',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 30000,
  use: { channel: 'chrome', headless: true, trace: 'off', video: 'off', screenshot: 'off' },
  reporter: [['list']],
});
