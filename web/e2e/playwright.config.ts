import { defineConfig, devices } from '@playwright/test'

/**
 * Smoke test of the web demo (T605). Runs against an environment started by `make demo-web`; started by
 * `make demo-web-smoke`, which passes the addresses and the operator token in the environment. Not part of
 * `make web-build`: it needs the whole backend and calls the real model.
 */
const output = process.env.TRUSTSCF_E2E_OUTPUT ?? 'test-results'

export default defineConfig({
  testDir: '.',
  outputDir: `${output}/results`,
  // One story, step after step: no parallel workers, no retries that would hide a flaky step.
  fullyParallel: false,
  workers: 1,
  retries: 0,
  // The risk agent review alone calls the model several times (tens of seconds).
  timeout: 15 * 60_000,
  expect: { timeout: 20_000 },
  reporter: [['list'], ['html', { outputFolder: `${output}/report`, open: 'never' }]],
  use: {
    baseURL: process.env.TRUSTSCF_E2E_BASE_URL ?? 'http://127.0.0.1:4173',
    // The pages mark elements with data-test (also used by the Vitest page tests).
    testIdAttribute: 'data-test',
    ...devices['Desktop Chrome'],
    viewport: { width: 1440, height: 900 },
    locale: 'zh-CN',
    // Kept only when the story fails. Traces hold request headers, the bearer tokens of the demo personas
    // included: they expire after 15 minutes and stay in target/demo-web, which is never committed.
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    launchOptions: {
      // A Chromium already on the machine (cloud sessions), instead of `npx playwright install chromium`.
      executablePath: process.env.TRUSTSCF_E2E_CHROMIUM || undefined,
    },
  },
})
