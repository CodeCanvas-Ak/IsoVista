import {defineConfig} from '@playwright/test'
import baseConfig from './playwright.config.js'

const baseURL = 'http://127.0.0.1:4173'

// Fast daily UI loop: reuse base browser settings without running vite build / vite preview.
// Pre-merge/release browser verification continues to run npm run build && npm run test:browser.
export default defineConfig({
  ...baseConfig,
  use: {...baseConfig.use, baseURL},
  webServer: {
    command: 'npx vite --host 127.0.0.1 --port 4173 --strictPort',
    url: baseURL,
    reuseExistingServer: false,
  },
})
