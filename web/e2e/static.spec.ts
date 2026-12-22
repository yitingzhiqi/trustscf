import { expect, test, type Page } from '@playwright/test'

/**
 * The static demo (T607) in a real browser: the same story as smoke.spec.ts against web/dist-static, with no
 * backend at all. Run with TRUSTSCF_E2E_STATIC=1 and TRUSTSCF_E2E_BASE_URL pointing at any static server of
 * web/dist-static (e.g. `npx vite preview --mode static --port 4174`).
 */

const STATIC = process.env.TRUSTSCF_E2E_STATIC === '1'
const SHOTS = `${process.env.TRUSTSCF_E2E_OUTPUT ?? 'test-results'}/screenshots`

async function shot(page: Page, name: string) {
  await page.screenshot({ path: `${SHOTS}/T607-${name}.png`, fullPage: true })
}

async function act(page: Page, title: string) {
  const action = page.getByTestId('action')
  await expect(action.getByTestId('step-title')).toHaveText(title)
  const switchButton = action.getByTestId('switch')
  if (await switchButton.isVisible()) {
    await switchButton.click()
    await expect(switchButton).toBeHidden()
  }
  await action.getByTestId('act').click()
  await expect(action.getByTestId('step-title').filter({ hasText: new RegExp(`^${title}$`) })).toHaveCount(0)
  await expect(action.getByTestId('problem')).toHaveCount(0)
}

test('the static demo replays the whole story without a backend', async ({ page }) => {
  test.skip(!STATIC, 'set TRUSTSCF_E2E_STATIC=1 to run against web/dist-static')
  const backendCalls: string[] = []
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname.startsWith('/api/') || url.pathname.startsWith('/auth/')) backendCalls.push(url.pathname)
  })

  await page.goto('./')
  await expect(page.getByTestId('static-banner')).toContainText('静态演示')
  await shot(page, 'login')
  await page.locator('[data-persona="BUYER"]').click()
  await expect(page.getByText('BUYER-0001')).toBeVisible()

  await page.goto('./#/financing')
  const action = page.getByTestId('action')
  await page.getByTestId('restart').click()
  await act(page, '下单')
  await action.getByTestId('try-anyway').click()
  await expect(action.getByTestId('problem')).toContainText('403')
  await shot(page, 'financing-forbidden')
  await act(page, '发货')
  await act(page, '收货')
  await act(page, '确权')
  await act(page, '申请融资')
  await expect(action.getByTestId('step-title')).toHaveText('审批')
  // Leaving and coming back re-reads the financing: still waiting for approval, never a later recorded state.
  await page.goto('./#/')
  await page.goto('./#/financing')
  await expect(action.getByTestId('step-title')).toHaveText('审批')

  await action.getByTestId('switch').click()
  await expect(page.getByText('FUNDER-0001')).toBeVisible()
  await page.goto('./#/risk-agent')
  await page.getByTestId('review').click()
  const proposal = page.getByTestId('proposal')
  await expect(proposal).toBeVisible()
  await expect(proposal.getByTestId('proposal-status')).toHaveText('待资金方确认')
  await shot(page, 'risk-proposal')
  await proposal.getByTestId('reason').fill('冒烟测试：资金方已核对依据')
  await proposal.getByTestId('approve').click()
  await page.locator('.el-message-box').getByRole('button', { name: '确认批准' }).click()
  await expect(proposal.getByTestId('decided')).toBeVisible()

  await page.goto('./#/financing')
  await act(page, '确认放款')
  await expect(action.getByTestId('step-title')).toHaveText('运维复核')
  // Nothing moves until the operator's confirmation is played.
  await action.getByTestId('refresh').click()
  await expect(action.getByTestId('step-title')).toHaveText('运维复核')
  await shot(page, 'financing-operator')
  await action.getByTestId('static-operator').click()
  await act(page, '结清')
  await expect(page.getByText('融资已结清')).toBeVisible()

  await page.goto('./#/iot')
  await page.getByTestId('batch-id').fill('BATCH-00000')
  await page.getByTestId('load').click()
  await page.getByTestId('windows').getByTestId('verify').first().click()
  await expect(page.getByTestId('windows').getByTestId('verify-result').first()).toHaveText('原文与链上一致')
  await shot(page, 'iot-match')

  await page.goto('./#/reconcile')
  await page.getByTestId('batch-no').fill('BATCH-00002')
  await page.getByTestId('load').click()
  await expect(page.getByTestId('matrix').locator('.flagged').first()).toBeVisible()
  await page.getByTestId('arbitrate').first().click()
  await expect(page.getByTestId('verdict').first()).toBeVisible()
  await shot(page, 'reconcile')

  await page.goto('./#/knowledge')
  await page.getByTestId('example-1').click()
  await page.getByTestId('ask').click()
  // The recorded answer is played back piece by piece, as the backend streams it (T622).
  await expect(page.getByTestId('draft')).toBeVisible()
  await shot(page, 'knowledge-draft')
  await expect(page.getByTestId('answer')).toBeVisible()
  await expect(page.getByTestId('draft')).toHaveCount(0)
  await shot(page, 'knowledge-answer')
  await page.getByTestId('question').fill('随便问一个没录过的问题')
  await page.getByTestId('ask').click()
  await expect(page.getByTestId('problem')).toContainText('示例问题')

  await page.goto('./#/')
  const timeline = page.getByTestId('timeline')
  for (const stage of ['ship', 'anchor', 'receive', 'confirm', 'finance', 'settle', 'reconcile']) {
    await expect(timeline.getByTestId(`stage-${stage}`)).toHaveAttribute('data-state', 'done')
  }
  await shot(page, 'overview-done')

  // The admin page (T621) runs on made-up data and says so.
  await page.getByTestId('logout').click()
  await page.locator('[data-persona="OPERATOR"]').click()
  await expect(page.getByTestId('sample-data')).toBeVisible()
  await expect(page.getByTestId('usage-table')).toContainText('qwen/qwen-plus')
  await expect(page.getByTestId('cache-total')).toContainText('命中率')
  await shot(page, 'admin-usage')
  await page.getByRole('tab', { name: '失败消息' }).click()
  const messages = page.getByTestId('messages-table')
  await expect(messages.getByTestId('replay')).toHaveCount(4)
  await shot(page, 'admin-messages')
  await messages.getByRole('row').filter({ hasText: 'CHAIN_UNAVAILABLE' }).getByTestId('replay').click()
  await expect(messages.getByTestId('replay')).toHaveCount(3)

  // Every answer came from the recording: the browser never asked a server for /api or /auth.
  expect(backendCalls).toEqual([])
})

test('the API reference shows every service without sending requests', async ({ page }) => {
  test.skip(!STATIC, 'set TRUSTSCF_E2E_STATIC=1 to run against web/dist-static')
  const origin = new URL(test.info().project.use.baseURL!).origin
  const elsewhere: string[] = []
  page.on('request', (request) => {
    if (/^https?:/.test(request.url()) && new URL(request.url()).origin !== origin) elsewhere.push(request.url())
  })

  await page.goto('./api-docs/')
  const select = page.locator('.topbar select')
  const services = await select.locator('option').allTextContents()
  expect(services).toHaveLength(7)
  for (const service of services) {
    await select.selectOption({ label: service })
    await expect(page.locator('.info .link')).toHaveText(`specs/${service}.json`)
    await expect(page.locator('.opblock').first()).toBeVisible()
    await expect(page.locator('.errors-wrapper')).toHaveCount(0)
  }

  await select.selectOption({ label: 'scf-core' })
  await page.locator('#operations-Orders-placeOrder .opblock-summary-control').click()
  const operation = page.locator('#operations-Orders-placeOrder')
  await expect(operation).toContainText('Idempotency-Key')
  await expect(operation.locator('.responses-table')).toContainText('409')
  await expect(operation.getByRole('button', { name: 'Try it out' })).toHaveCount(0)
  await page.screenshot({ path: `${SHOTS}/T613-api-docs.png` })
  // Everything is served from the same site: no CDN, no validator badge.
  expect(elsewhere).toEqual([])
})
