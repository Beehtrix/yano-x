/**
 * The exit app end to end in a browser, against a mocked builder (route interception) and an injected fake CIP-30
 * wallet (no key material; signTx returns a canned witness set). No chain or node is involved.
 */
import { expect, test, type Page } from '@playwright/test';
import { fromHex } from '../src/lib/hex';
import { txIdOf } from '../src/lib/witness';
import { build, discovery, fakeWalletData, installFakeWallet, manifest, status } from '../src/test/scenario';

interface Mock {
  submitted: string[];
  txPolls: number;
}

/** {@code withoutSources}: the builder's L1 API does not serve txs/{hash}/cbor, so builds come without inputTxs. */
async function mockBuilder(page: Page, withoutSources = false): Promise<Mock> {
  const mock: Mock = { submitted: [], txPolls: 0 };
  await page.route('**/api/**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const body = request.postData() ? JSON.parse(request.postData()!) as Record<string, unknown> : null;
    const now = Date.now();
    const json = (data: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json',
      body: JSON.stringify(data) });
    if (path === '/api/manifest') return json(manifest());
    if (path === '/api/status') return json(status(now));
    if (path === '/api/discover') return json(discovery(now));
    if (path === '/api/build') {
      const built = build(body!.action as { claimId?: unknown; kind?: unknown }, now);
      return json(withoutSources ? { ...built, inputTxs: [] } : built);
    }
    if (path === '/api/submit') {
      mock.submitted.push(String(body!.signedTxCborHex));
      return json({ txId: txIdOf(fromHex(String(body!.signedTxCborHex))) });
    }
    if (path.startsWith('/api/tx/')) {
      mock.txPolls++;
      return json(mock.txPolls < 2 ? { confirmed: false } : { confirmed: true, slot: 4242 });
    }
    return json({ error: { code: 'NOT_FOUND', message: path } }, 404);
  });
  return mock;
}

async function open(page: Page, submitFails = false, withoutSources = false): Promise<Mock> {
  await page.addInitScript(installFakeWallet, { ...fakeWalletData(), submitFails });
  const mock = await mockBuilder(page, withoutSources);
  await page.goto('/');
  await expect(page.getByTestId('mode-banner')).toHaveAttribute('data-mode', 'NORMAL');
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-fakewallet').click();
  await expect(page.getByTestId('wallet-connected')).toContainText('Fake Wallet');
  return mock;
}

test('connect, discover, review, sign, submit and follow an exit to confirmation', async ({ page }) => {
  const mock = await open(page, true);
  const card = page.getByTestId('exit-claim-1');
  await expect(card.getByTestId('exit-amount')).toHaveText('10 ADA');
  await expect(page.getByTestId('exit-claim-later').getByTestId('exit-state')).toContainText('ready in');
  await expect(page.getByTestId('exit-deposit-1').getByTestId('exit-reason')).toContainText('load a snapshot');
  await card.getByTestId('exit-act').click();
  await expect(page.getByTestId('review-facts')).toContainText('FEDERATED_COSIGNED_WITH_ESCAPE_HATCH');
  await expect(page.getByTestId('checks').locator('[data-ok="false"]')).toHaveCount(0);
  await page.getByTestId('sheet-sign').click();
  const tx = page.getByTestId('tx-status');
  await expect(tx).toContainText('Submitted');
  await expect(tx).toHaveAttribute('data-confirmed', 'true');
  await expect(tx).toContainText('Confirmed in slot 4242');
  expect(mock.submitted).toHaveLength(1);
  expect(await page.evaluate(() => (window as unknown as { __signed: string[] }).__signed.length)).toBe(1);
});

test('without source transactions the page warns, and signs only after the user accepts', async ({ page }) => {
  const mock = await open(page, false, true);
  await page.getByTestId('exit-claim-1').getByTestId('exit-act').click();
  const warning = page.getByTestId('unverified');
  await expect(warning).toContainText('Not fully verified');
  await expect(page.getByTestId('unverified-inputs').locator('li')).toHaveCount(1);
  await expect(page.getByTestId('rule-inputs')).toHaveAttribute('data-warning', 'true');
  await expect(page.getByTestId('checks').locator('[data-ok="false"]')).toHaveCount(0);
  await expect(page.getByTestId('sheet-sign')).toBeDisabled();
  await page.getByTestId('accept-unverified').check();
  await page.getByTestId('sheet-sign').click();
  await expect(page.getByTestId('tx-status')).toHaveAttribute('data-confirmed', 'true');
  expect(await page.evaluate(() => (window as unknown as { __signed: string[] }).__signed.length)).toBe(1);
  expect(mock.txPolls).toBeGreaterThan(0);
});

test('a tampered transaction is refused and shown with the failing rule', async ({ page }) => {
  const mock = await open(page);
  await page.getByTestId('exit-claim-evil').getByTestId('exit-act').click();
  await expect(page.getByTestId('refused')).toContainText('not sent to your wallet');
  const rule = page.getByTestId('rule-outputs');
  await expect(rule).toHaveAttribute('data-ok', 'false');
  await expect(rule).toContainText('Rule 9');
  await expect(page.getByTestId('refused-rules'))
    .toContainText('Rule 9 · Every output pays you or a deployment script');
  await expect(rule).toContainText('neither yours nor a deployment script');
  await expect(page.getByTestId('sheet-sign')).toHaveCount(0);
  expect(await page.evaluate(() => (window as unknown as { __signed: string[] }).__signed.length)).toBe(0);
  expect(mock.submitted).toHaveLength(0);
});

test('works at phone width without horizontal scrolling', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await open(page);
  await expect(page.getByTestId('exit-claim-1')).toBeVisible();
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  expect(overflow).toBeLessThanOrEqual(0);
});
