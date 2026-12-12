/**
 * The payments reference client against the DevKit gateway demo (../devkit-demo.sh) with Yaci DevKit's CIP-30 wallet:
 * register, deposit 25 ADA into the real vault until CREDITED, withdraw 5 ADA and follow the claim RESERVED ->
 * SETTLING -> PAID with its L1 payout transaction. Run it from this directory (see ../DEVKIT_DEMO.md) with a client dev
 * server at PAYMENTS_CLIENT_URL proxying to the demo's node A. It prints the deposit and payout transaction ids.
 */
import { expect, test, type Page } from '@playwright/test';

const DEVKIT = process.env.DEVKIT_WALLET_URL ?? 'http://localhost:10000';
const PAGE = `/?devkit=${encodeURIComponent(`${DEVKIT}/wallet-sdk.js`)}`;
const ACCOUNT = process.env.DEVKIT_ACCOUNT ?? '0';

async function activeAccount(id: string): Promise<void> {
  const response = await fetch(`${DEVKIT}/api/v1/wallet/active-account`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ accountId: id })
  });
  expect(response.ok).toBeTruthy();
}

async function available(page: Page): Promise<number> {
  await page.getByTestId('refresh').click();
  const balance = page.getByTestId('balances').locator('[data-testid^="balance-"]').first();
  return Number(await balance.getByTestId('available').textContent());
}

test('deposit into the real vault, withdraw, and see the L1 payout', async ({ page }, testInfo) => {
  test.setTimeout(20 * 60_000);
  await activeAccount(ACCOUNT);
  await page.goto(PAGE);
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-yacidevkit').click();
  // The account id is shown as hex or, in newer clients, as a bech32 acct_ id.
  await expect(page.getByTestId('account-id')).toHaveText(/^([0-9a-f]{56}|acct_test1[0-9a-z]+)$/);

  const registration = page.getByTestId('registration');
  await expect(registration).toBeVisible();
  if (!(await registration.textContent())!.startsWith('Registered')) {
    await page.getByTestId('register').click();
    await page.getByTestId('review-sign').click();
    await expect(registration).toHaveText(/^Registered/, { timeout: 120_000 });
  }
  // ADR-072 D8: once registered, the Ledger tab's Gateway block shows the gateway ready and the manifest digest the
  // node serves (MANIFEST_DIGEST, the digest of the ceremony's manifest file, when given).
  await page.getByTestId('tab-ledger').click();
  await expect(page.getByTestId('gateway-ready')).toHaveText('ready');
  if (process.env.MANIFEST_DIGEST) {
    await expect(page.getByTestId('manifest-digest')).toContainText(process.env.MANIFEST_DIGEST);
  }

  const before = await available(page);
  await page.getByTestId('action-deposit').click();
  await page.getByTestId('deposit-amount').fill('25');
  await page.getByTestId('deposit-go').click();
  await expect(page.getByTestId('review-fields')).toContainText('25000000');
  await page.getByTestId('review-sign').click();
  await expect(page.getByTestId('deposit-state')).toHaveText(/^CREDITED 25 ADA/, { timeout: 300_000 });
  console.log(`DEPOSIT ${(await page.getByTestId('deposit-sheet').getByTestId('deposit-tx').textContent())?.replace(/\s+/g, ' ')}`);
  await page.getByTestId('modal-close').click();
  await expect.poll(() => available(page), { timeout: 120_000 }).toBe(before + 25);

  // The claims an earlier run left, so the new withdrawal's card is the one not among them.
  await page.getByTestId('tab-withdrawals').click();
  const cards = page.getByTestId('withdrawals').locator('[data-testid^="withdrawal-"]');
  await page.waitForTimeout(2_000);
  const earlier = new Set(await cards.evaluateAll((nodes) => nodes.map((node) => node.getAttribute('data-testid'))));
  await page.getByTestId('action-withdraw').click();
  await page.getByTestId('withdraw-amount').fill('5');
  await page.getByTestId('withdraw-go').click();
  await page.getByTestId('review-sign').click();
  const withdrawnAt = Date.now();
  await page.getByTestId('tab-withdrawals').click();
  let id: string | undefined;
  await expect.poll(async () => {
    await page.getByTestId('refresh').click().catch(() => {});
    const ids = await cards.evaluateAll((nodes) => nodes.map((node) => node.getAttribute('data-testid')));
    id = ids.find((candidate) => candidate && !earlier.has(candidate)) ?? undefined;
    return id;
  }, { timeout: 120_000 }).toBeTruthy();
  const claim = page.getByTestId(id!);
  const lifecycle = claim.getByTestId('lifecycle');
  const seen: string[] = [];
  const deadline = Date.now() + 15 * 60_000;
  while (Date.now() < deadline) {
    await page.getByTestId('refresh').click().catch(() => {});
    const state = (await lifecycle.textContent({ timeout: 10_000 }).catch(() => null))?.trim();
    if (state && seen[seen.length - 1] !== state) {
      seen.push(state);
      console.log(`CLAIM ${state} after ${Math.round((Date.now() - withdrawnAt) / 1000)} s`);
    }
    if (state === 'PAID' || state === 'PAID_MISMATCH') break;
    await page.waitForTimeout(3_000);
  }
  expect(seen[seen.length - 1]).toBe('PAID');
  console.log(`CLAIM ${(await claim.getAttribute('data-testid'))} ${(await claim.textContent())?.replace(/\s+/g, ' ')}`);
  await page.screenshot({ path: testInfo.outputPath('paid.png'), fullPage: true });
});
