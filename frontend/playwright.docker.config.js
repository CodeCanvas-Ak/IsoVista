import {defineConfig} from '@playwright/test'

export default defineConfig({
  testDir: './tests/docker',
  outputDir: '../result/frontend-docker-web',
  forbidOnly: !!process.env.CI,
  workers: 1,
  timeout: 90_000,
  use: {
    baseURL: process.env.ISOVISTA_WEB_URL || 'http://127.0.0.1:8080',
    browserName: 'chromium',
    trace: 'retain-on-failure',
  },
})
