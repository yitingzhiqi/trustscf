import type { Page } from '@playwright/test'
import { expect, mark, test } from './record'

/**
 * The cold-chain story in a real browser, against `make demo-web` (T605): every page once, in the order of the
 * story. The model's wording and even its advice vary, so the test asserts what must hold every time (the
 * funder confirms before anything is approved, the payout waits for the operator, the chain checks match) and
 * leaves the rest to the screenshots.
 */

const SCF_URL = process.env.TRUSTSCF_E2E_SCF_URL ?? 'http://127.0.0.1:38081'
const OPERATOR_TOKEN = process.env.TRUSTSCF_E2E_OPERATOR_TOKEN ?? ''
const SHOTS = `${process.env.TRUSTSCF_E2E_OUTPUT ?? 'test-results'}/screenshots`
const RECON_BATCH = 'BATCH-00002'
const STORY_BATCH = 'BATCH-00000'

async function shot(page: Page, name: string) {
  await page.screenshot({ path: `${SHOTS}/T605-${name}.png`, fullPage: true })
}

/** The story state the financing page keeps in sessionStorage (ids only, never a token). */
async function flowIds(page: Page) {
  return page.evaluate(() => {
    const flow = JSON.parse(sessionStorage.getItem('trustscf.financing-flow') ?? '{}')
    return {
      receivableId: flow.receivable?.id as string,
      financingId: flow.financing?.id as string,
      confirmationId: flow.confirmation?.id as string,
    }
  })
}

/** Performs the financing page's current step as the party it names, switching role first when needed. */
async function act(page: Page, title: string) {
  const action = page.getByTestId('action')
  await expect(action.getByTestId('step-title')).toHaveText(title)
  const switchButton = action.getByTestId('switch')
  if (await switchButton.isVisible()) {
    await switchButton.click()
    await expect(switchButton).toBeHidden()
  }
  await action.getByTestId('act').click()
  // The next step's title, or none once the story is done.
  await expect(action.getByTestId('step-title').filter({ hasText: new RegExp(`^${title}$`) }))
    .toHaveCount(0, { timeout: 30_000 })
  await expect(action.getByTestId('problem')).toHaveCount(0)
}

test('the cold-chain story in the browser', async ({ page, request }) => {
  test.skip(!OPERATOR_TOKEN, 'TRUSTSCF_E2E_OPERATOR_TOKEN is set by make demo-web-smoke')

  await test.step('log in as the buyer', async () => {
    await page.goto('/')
    await expect(page).toHaveURL(/\/login/)
    await shot(page, 'login')
    await page.locator('[data-persona="BUYER"]').click()
    await expect(page.getByText('BUYER-0001')).toBeVisible()
  })

  await test.step('order, shipment, receipt and confirmation; the wrong party gets 403', async () => {
    await page.goto('/financing')
    const action = page.getByTestId('action')
    await page.getByTestId('restart').click()
    await act(page, '下单')
    // Shipping is the supplier's: the buyer is refused by scf-core, not by the page.
    await expect(action.getByTestId('step-title')).toHaveText('发货')
    await action.getByTestId('try-anyway').click()
    await expect(action.getByTestId('problem')).toContainText('403')
    await shot(page, 'financing-forbidden')
    await act(page, '发货')
    await act(page, '收货')
    await act(page, '确权')
    await act(page, '申请融资')
    await expect(action.getByTestId('step-title')).toHaveText('审批')
    await expect(action.getByTestId('agent-hint')).toBeVisible()
  })

  await test.step('the risk agent reviews; only the funder\'s confirmation approves', async () => {
    await page.getByTestId('action').getByTestId('switch').click()
    await expect(page.getByText('FUNDER-0001')).toBeVisible()
    const { receivableId, financingId } = await flowIds(page)
    await page.goto('/risk-agent')
    await expect(page.getByTestId('financing-id')).toHaveValue(financingId)
    await expect(page.getByTestId('receivable-id')).toHaveValue(receivableId)
    await page.getByTestId('review').click()
    await expect(page.getByTestId('waiting')).toBeVisible()
    const proposal = page.getByTestId('proposal')
    await expect(proposal).toBeVisible({ timeout: 5 * 60_000 })
    await expect(proposal.getByTestId('proposal-status')).toHaveText('待资金方确认')
    await expect(page.getByTestId('step').first()).toBeVisible()
    // Whatever the advice, the funder decides; a reason covers overriding it or deciding a manual review.
    await proposal.getByTestId('reason').fill('冒烟测试：资金方已核对依据')
    await proposal.getByTestId('approve').click()
    const dialog = page.locator('.el-message-box')
    await expect(dialog).toBeVisible()
    await shot(page, 'risk-confirm-dialog')
    // Cancelling sends nothing: the proposal is still waiting.
    await dialog.getByRole('button', { name: '取消' }).click()
    await expect(proposal.getByTestId('proposal-status')).toHaveText('待资金方确认')
    await proposal.getByTestId('approve').click()
    await dialog.getByRole('button', { name: '确认批准' }).click()
    await expect(proposal.getByTestId('decided')).toBeVisible({ timeout: 60_000 })
    await shot(page, 'risk-approved')
  })

  await test.step('payout: the funder prepares it, an operator confirms it outside the browser, then settle', async () => {
    await page.goto('/financing')
    await act(page, '确认放款')
    const action = page.getByTestId('action')
    await expect(action.getByTestId('step-title')).toHaveText('运维复核')
    await expect(action.getByTestId('operator-command')).toContainText('/internal/')
    await shot(page, 'financing-operator')
    const { receivableId, financingId, confirmationId } = await flowIds(page)
    // What the operator runs inside the network: scf-core directly, never through gateway-edge.
    const confirmed = await request.post(
      `${SCF_URL}/api/scf/internal/receivables/${receivableId}/financings/${financingId}/disbursement-confirmation`,
      {
        headers: { Authorization: `Bearer ${OPERATOR_TOKEN}`, 'Idempotency-Key': crypto.randomUUID() },
        data: { confirmationId },
      },
    )
    expect(confirmed.status()).toBe(200)
    mark('operator-confirmation')
    await action.getByTestId('refresh').click()
    await act(page, '结清')
    await expect(page.getByText('融资已结清')).toBeVisible()
    await shot(page, 'financing-done')
  })

  await test.step('device page: the original readings still hash to the root on chain', async () => {
    await page.goto('/iot')
    await page.getByTestId('batch-id').fill(STORY_BATCH)
    await page.getByTestId('load').click()
    const windows = page.getByTestId('windows')
    await expect(windows.getByTestId('verify').first()).toBeVisible()
    await windows.getByTestId('verify').first().click()
    await expect(windows.getByTestId('verify-result').first()).toHaveText('原文与链上一致')
    await shot(page, 'iot-match')
  })

  await test.step('reconciliation: the prepared batch shows its findings; the story batch is reconciled', async () => {
    await page.goto('/reconcile')
    const batch = page.getByTestId('batch-no')
    await batch.fill(RECON_BATCH)
    await page.getByTestId('load').click()
    await expect(page.getByTestId('discrepancies')).toBeVisible()
    await expect(page.getByTestId('matrix').locator('.flagged').first()).toBeVisible()
    await shot(page, 'reconcile-findings')
    // The story's order and receipt reach reconcile through Kafka: wait until they are there.
    await batch.fill(STORY_BATCH)
    await expect(async () => {
      await page.getByTestId('load').click()
      await expect(page.getByTestId('run')).toBeEnabled({ timeout: 2_000 })
    }).toPass({ timeout: 90_000 })
    await page.getByTestId('run').click()
    await expect(page.getByTestId('discrepancy-count')).toBeVisible()
  })

  await test.step('document Q&A: an answer with citations that open the original', async () => {
    await page.goto('/knowledge')
    await page.getByTestId('example-0').click()
    await page.getByTestId('ask').click()
    const answer = page.getByTestId('answer').or(page.getByTestId('refusal'))
    await expect(answer.first()).toBeVisible({ timeout: 3 * 60_000 })
    await expect(page.getByTestId('answer')).toBeVisible()
    await expect(page.getByTestId('citation').first()).toBeVisible()
    await shot(page, 'knowledge-answer')
  })

  await test.step('overview: all seven stages of the shipment are done', async () => {
    await page.goto('/')
    const timeline = page.getByTestId('timeline')
    for (const stage of ['ship', 'anchor', 'receive', 'confirm', 'finance', 'settle', 'reconcile']) {
      await expect(timeline.getByTestId(`stage-${stage}`)).toHaveAttribute('data-state', 'done', { timeout: 60_000 })
    }
    await shot(page, 'overview-done')
    // The token lives in sessionStorage only (ADR-0031).
    expect(await page.evaluate(() => localStorage.length)).toBe(0)
  })
})
