import { expect, test } from '@playwright/test'

/**
 * The admin page (T621) against `make demo-web`: an operator reads usage and cache results and handles two failed
 * messages that this test causes itself, so it can run again in the same environment. No model call.
 */

const OPERATOR_TOKEN = process.env.TRUSTSCF_E2E_OPERATOR_TOKEN ?? ''
const LEDGER_URL = process.env.TRUSTSCF_E2E_LEDGER_URL ?? 'http://127.0.0.1:38080'
const SHOTS = `${process.env.TRUSTSCF_E2E_OUTPUT ?? 'test-results'}/screenshots`

test('an operator reads usage and handles failed messages', async ({ page, request }) => {
  // Same switch as the story: only set by make demo-web-smoke.
  test.skip(!OPERATOR_TOKEN, 'set by make demo-web-smoke')

  // Confirmed before they were created: the chain refuses both.
  const change = async (businessKey: string, from: string, to: string) => (await request.post(
    `${LEDGER_URL}/api/ledger/state-changes`, { data: { businessKey, requestId: `${from}-${to}`, from, to } })).status()
  const [overtaken, useless] = ['A', 'B'].map((suffix) => `E2E-ADMIN-${Date.now()}-${suffix}`) as [string, string]
  expect(await change(overtaken, 'CREATED', 'CONFIRMED')).toBe(409)
  expect(await change(useless, 'CREATED', 'CONFIRMED')).toBe(409)

  await page.goto('/')
  await page.locator('[data-persona="OPERATOR"]').click()
  await expect(page).toHaveURL(/\/admin$/)
  // Importing the documents already went through llm-gateway.
  await expect(page.getByTestId('usage-table')).toContainText('text-embedding-v4')
  await expect(page.getByTestId('cache-table')).toContainText('embeddings')
  await page.screenshot({ path: `${SHOTS}/T621-admin-usage.png`, fullPage: true })

  await page.getByRole('tab', { name: '失败消息' }).click()
  const row = (businessKey: string) =>
    page.getByTestId('messages-table').getByRole('row').filter({ hasText: businessKey })
  await expect(row(overtaken)).toContainText('LEDGER.STATE_MISMATCH')
  await page.screenshot({ path: `${SHOTS}/T621-admin-messages.png`, fullPage: true })

  // A replay is rejected again. Once a later change of the key is on chain, the ledger refuses to send the old one.
  await row(overtaken).getByTestId('replay').click()
  await expect(page.getByText('重放后仍是 FAILED')).toBeVisible()
  await expect(row(overtaken)).toBeVisible()
  expect(await change(overtaken, 'NONE', 'CREATED')).toBe(200)
  await row(overtaken).getByTestId('replay').click()
  await expect(page.getByTestId('action-problem')).toContainText('is out of date')
  await expect(row(overtaken)).toBeVisible()

  await row(useless).getByTestId('discard').click()
  const dialog = page.locator('.el-message-box')
  await dialog.getByRole('button', { name: '确认丢弃' }).click()
  await expect(dialog).toContainText('请填写原因')
  await dialog.getByRole('textbox').fill('冒烟测试制造的失败消息')
  await dialog.getByRole('button', { name: '取消' }).click()
  await row(useless).getByTestId('detail').click()
  const detail = page.getByTestId('message-detail')
  await expect(detail).toContainText('还没有人处理过')
  await page.keyboard.press('Escape')
  await expect(detail).toBeHidden()

  await row(useless).getByTestId('discard').click()
  await dialog.getByRole('textbox').fill('冒烟测试制造的失败消息')
  await dialog.getByRole('button', { name: '确认丢弃' }).click()
  await expect(row(useless)).toHaveCount(0)
})

test('a buyer sees no admin data, in the page or from the services', async ({ page }) => {
  test.skip(!OPERATOR_TOKEN, 'set by make demo-web-smoke')
  await page.goto('/')
  await page.locator('[data-persona="BUYER"]').click()
  await expect(page.getByText('BUYER-0001')).toBeVisible()
  await page.goto('/admin')
  await expect(page.getByTestId('not-operator')).toBeVisible()
  const statuses = await page.evaluate(async () => {
    const { token } = JSON.parse(sessionStorage.getItem('trustscf.session')!) as { token: string }
    const paths = ['/api/llm-gateway/ops/usage?from=2026-12-01&to=2026-12-02', '/api/ledger/ops/messages', '/api/scf/ops/outbox']
    return Promise.all(paths.map(async (path) =>
      (await fetch(path, { headers: { Authorization: `Bearer ${token}` } })).status))
  })
  expect(statuses).toEqual([403, 403, 403])
})
