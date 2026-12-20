import type { Page } from '@playwright/test'
import { expect, test } from './record'

/**
 * Extra clicks for the static demo recording (T607): runs after smoke.spec.ts, only when TRUSTSCF_E2E_HAR is set,
 * so that the recorded answers cover what a visitor of the static pages is likely to try beyond the story (every
 * window's check, every finding's arbitration, the other example questions, a free agent question, ...).
 * It asserts little: whatever the backend answered, a 403 included, is what the static pages will show.
 */

const RECORDING = Boolean(process.env.TRUSTSCF_E2E_HAR)

async function login(page: Page, persona: 'BUYER' | 'SUPPLIER' | 'FUNDER') {
  await page.goto('/login')
  // Logged in already: the login page sends us on; log out first.
  if (await page.getByTestId('logout').isVisible()) await page.getByTestId('logout').click()
  await expect(page.locator(`[data-persona="${persona}"]`)).toBeVisible()
  await page.locator(`[data-persona="${persona}"]`).click()
  await expect(page.getByText(`${persona}-0001`)).toBeVisible()
}

/** Clicks every button of a list, waiting for each to settle (Element Plus marks a busy button is-loading). */
async function clickEach(page: Page, testId: string, settle = 60_000) {
  const buttons = page.getByTestId(testId)
  const count = await buttons.count()
  for (let i = 0; i < count; i++) {
    await buttons.nth(i).click()
    await expect(buttons.nth(i)).not.toHaveClass(/is-loading/, { timeout: settle })
  }
}

test('tour for the static demo recording', async ({ page }) => {
  test.skip(!RECORDING, 'only for the static demo recording (TRUSTSCF_E2E_HAR)')

  for (const persona of ['BUYER', 'SUPPLIER', 'FUNDER'] as const) {
    await test.step(`device page as ${persona}`, async () => {
      await login(page, persona)
      await page.goto('/iot')
      for (const batch of ['BATCH-00000', 'BATCH-00001']) {
        await page.getByTestId('batch-id').fill(batch)
        await page.getByTestId('load').click()
        await page.waitForLoadState('networkidle')
        if (persona === 'FUNDER') await clickEach(page, 'verify')
      }
    })

    await test.step(`reconciliation as ${persona}`, async () => {
      await page.goto('/reconcile')
      await page.getByTestId('batch-no').fill('BATCH-00002')
      await page.getByTestId('load').click()
      await page.waitForLoadState('networkidle')
      if (persona !== 'FUNDER') return
      const rows = page.getByTestId('discrepancies').locator('.el-table__body tr')
      const count = await rows.count()
      for (let i = 0; i < count; i++) {
        await rows.nth(i).locator('td').first().click()
        await page.waitForLoadState('networkidle')
      }
      await clickEach(page, 'arbitrate')
    })

    await test.step(`overview as ${persona}`, async () => {
      await page.goto('/')
      await page.waitForLoadState('networkidle')
    })
  }

  await test.step('document Q&A: the other examples, the originals, their check and the search debug', async () => {
    await page.goto('/knowledge')
    for (let i = 0; i < 3; i++) {
      await page.getByTestId(`example-${i}`).click()
      await page.getByTestId('ask').click()
      await expect(page.getByTestId('answer').or(page.getByTestId('refusal')).first())
        .toBeVisible({ timeout: 3 * 60_000 })
      const originals = page.getByTestId('open-original')
      const count = await originals.count()
      for (let j = 0; j < count; j++) {
        await originals.nth(j).click()
        await page.waitForLoadState('networkidle')
        await page.getByTestId('verify-original').click()
        await expect(page.getByTestId('verification').first()).toBeVisible({ timeout: 30_000 })
        // The original opens in a drawer over the answer: close it before the next citation.
        await page.keyboard.press('Escape')
        await expect(page.locator('.el-drawer')).toBeHidden()
      }
      await page.getByTestId('debug').locator('.el-collapse-item__header').first().click()
      await expect(page.getByTestId('debug-summary').or(page.getByTestId('problem')).first())
        .toBeVisible({ timeout: 60_000 })
    }
  })

  await test.step('risk agent: a free question and the run check', async () => {
    await page.goto('/risk-agent')
    await page.getByTestId('ask').click()
    await expect(page.getByTestId('answer').or(page.getByTestId('problem')).first())
      .toBeVisible({ timeout: 5 * 60_000 })
    await page.getByTestId('verify').click()
    await expect(page.getByTestId('verification').first()).toBeVisible({ timeout: 60_000 })
  })
})
