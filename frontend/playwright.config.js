import {defineConfig} from '@playwright/test'

const baseURL = 'http://127.0.0.1:4173'

export default defineConfig({
  testDir: './tests/browser',
  outputDir: '../result/frontend-browser',
  forbidOnly: !!process.env.CI,
  workers: 1,
  use: {baseURL, browserName: 'chromium', trace: 'retain-on-failure'},
  webServer: {
    command: 'npm run preview -- --host 127.0.0.1 --port 4173 --strictPort',
    url: baseURL,
    reuseExistingServer: false,
  },
})
