/**
 * ADR-066 live run: the payments client against a real asset-payments chain with a controlled asset, such as the one
 * qa/harness/asset-gateway/devkit-controls-demo.sh starts (DEVKIT_CONTROLS_DEMO.md), as a holder sees its controls.
 * The injected CIP-30 wallet is read-only: it only reports the holder's address and never signs. Skipped unless
 * PAYMENTS_LIVE_ADDRESS, PAYMENTS_LIVE_ACCOUNT, PAYMENTS_LIVE_VAULT, PAYMENTS_LIVE_OTHER, PAYMENTS_LIVE_EXPECT
 * (frozen | paused | kyc) and PAYMENTS_LIVE_CODE (the refusal the send form must show) are set; PAYMENTS_NODE_URL is
 * the chain's node and PAYMENTS_LIVE_SHOTS where the screenshots go (default test-results/live):
 *
 *   PAYMENTS_NODE_URL=http://localhost:7500 PAYMENTS_LIVE_ADDRESS=60<keyHash> PAYMENTS_LIVE_ACCOUNT=<accountId hex> \
 *     PAYMENTS_LIVE_VAULT=<vaultId> PAYMENTS_LIVE_OTHER=<another accountId> PAYMENTS_LIVE_EXPECT=frozen \
 *     PAYMENTS_LIVE_CODE=ACCOUNT_FROZEN npx playwright test e2e/controls-live.spec.ts
 */
import { expect, test, type Page } from '@playwright/test';
import { describeCode } from '../src/lib/errors';

const ADDRESS = process.env.PAYMENTS_LIVE_ADDRESS ?? '';
const ACCOUNT = process.env.PAYMENTS_LIVE_ACCOUNT ?? '';
const VAULT = process.env.PAYMENTS_LIVE_VAULT ?? '';
const OTHER = process.env.PAYMENTS_LIVE_OTHER ?? '';
const EXPECT = process.env.PAYMENTS_LIVE_EXPECT ?? '';
const CODE = process.env.PAYMENTS_LIVE_CODE ?? '';
const NAME = process.env.PAYMENTS_LIVE_NAME || EXPECT;
const SHOTS = process.env.PAYMENTS_LIVE_SHOTS ?? 'test-results/live';

test.skip(!ADDRESS || !ACCOUNT || !VAULT || !OTHER || !['frozen', 'paused', 'kyc'].includes(EXPECT) || !CODE,
  'live run: set PAYMENTS_LIVE_ADDRESS, _ACCOUNT, _VAULT, _OTHER, _EXPECT (frozen | paused | kyc) and _CODE');

function installWallet(address: string): void {
  const api = {
    getNetworkId: async () => 0, getUtxos: async () => [], getUsedAddresses: async () => [address],
    getChangeAddress: async () => address, getRewardAddresses: async () => [],
    signTx: async () => { throw { code: 2, info: 'read-only live-run wallet' }; },
    signData: async () => { throw { code: 2, info: 'read-only live-run wallet' }; },
  };
  const target = window as unknown as { cardano?: Record<string, unknown> };
  target.cardano = { ...(target.cardano ?? {}), testwallet: { name: 'Live Wallet', icon: '', apiVersion: '0.1.0',
    enable: async () => api } };
}

async function shot(page: Page, name: string): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(400);
  await page.screenshot({ path: `${SHOTS}/${name}`, fullPage: true });
}

test(`live: the holder sees ${EXPECT} and a send is blocked with ${CODE}`, async ({ page }) => {
  await page.addInitScript(installWallet, ADDRESS);
  await page.goto('/');
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-testwallet').click();
  await expect(page.getByTestId('account-id-hex')).toHaveText(ACCOUNT, { timeout: 30_000 });
  const card = page.getByTestId(`balance-${VAULT}`);
  await expect(card).toBeVisible({ timeout: 30_000 });
  if (EXPECT === 'frozen') await expect(card.getByTestId('badge-frozen')).toBeVisible();
  if (EXPECT === 'paused') await expect(card.getByTestId('restriction-notice')).toBeVisible();
  if (EXPECT === 'kyc') await expect(card.getByTestId('kyc-line')).toHaveAttribute('data-verified', 'false');
  if (EXPECT !== 'kyc') {
    await expect(card.getByTestId('escape-note')).toContainText('Ledger controls never block deposits, forced '
      + 'withdrawals or exits');
    await expect(card.getByTestId('deposits-credit')).toHaveText('The vault\'s status permits deposits.');
  }
  if (EXPECT === 'kyc') await expect(card.getByTestId('kyc-text')).toContainText('Not KYC-verified');
  await shot(page, `payments-${NAME}-dashboard.png`);
  await page.getByTestId('action-send').click();
  await page.getByTestId('transfer-vault').selectOption(VAULT);
  await page.getByTestId('transfer-to').fill(OTHER);
  await page.getByTestId('transfer-amount').fill('1');
  const refusal = page.getByTestId('controls-refusal');
  await expect(refusal).toContainText(`(${CODE})`);
  await expect(refusal).toContainText(describeCode(CODE) ?? CODE);
  await expect(refusal.getByTestId('escape-note')).toBeVisible();
  await expect(page.getByTestId('transfer-go')).toBeDisabled();
  await shot(page, `payments-${NAME}-send-blocked.png`);
});
