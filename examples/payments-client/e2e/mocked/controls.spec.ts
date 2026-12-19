/**
 * ADR-066 asset controls as a holder sees them, against a mocked node API (route interception) and an injected
 * CIP-30 test wallet: the controlled asset's trust labels and authorities, the account frozen for it, the notice that
 * deposits credit and forced withdrawal and exit stay available, a forced transfer in the activity, and a send and a
 * withdrawal blocked before signing. No chain, node or DevKit is involved.
 */
import { expect, test, type Page } from '@playwright/test';
import { ACCOUNT, ADA, CONTROLLED_USDM, INFO, USDM, accountControls } from '../../src/test/fixtures';

const CHAIN = INFO.chainId;
const BASE = `/api/v1/plugins/org.yanoproject.x.asset-payments/chains/${CHAIN}/payments/`;
const OTHER = 'cd'.repeat(28);
const proof = { keyHex: 'aa', valueHex: null, height: 9, proofPath: '' };

type Flags = { frozen?: boolean; held?: boolean; kyc?: 'verified' | 'missing' };

function kycView(accountId: string, kyc: Flags['kyc']) {
  const verified = kyc === 'verified';
  return { accountId, committed: INFO.committed, assets: kyc ? [{ vaultId: USDM.vaultId, asset: USDM.asset,
    ticker: 'USDM', decimals: 6, kycEnabled: true, requireSender: true, requireReceiver: true, verified,
    canSendByKyc: verified, canReceiveByKyc: verified, attestations: [{ verifier: 'ab'.repeat(28), proof,
      ...(verified ? { seq: 3, issuedAtMs: 1_764_000_000_000, expiresAtMs: 4_102_444_800_000, revoked: false,
        validNow: true, claimsHash: 'c1'.repeat(32) } : {}) }] }] : [] };
}

async function mockNode(page: Page, flags: Flags): Promise<void> {
  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    const path = url.pathname;
    const json = (data: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json',
      body: JSON.stringify(data) });
    const committed = INFO.committed;
    if (path === '/api/v1/app-chain/chains') return json([{ chainId: CHAIN }]);
    if (!path.startsWith(BASE)) return json({ error: 'NOT_FOUND', message: path }, 404);
    const rest = path.slice(BASE.length);
    if (rest === 'info') return json({ ...INFO, vaults: [ADA, CONTROLLED_USDM] });
    if (rest === `accounts/${ACCOUNT.accountId}`) {
      return json({ accountId: ACCOUNT.accountId, committed, registered: true,
        owner: { credentialKind: 'PAYMENT_KEY', keyHash: ACCOUNT.keyHash }, proof, balances: [
          { ...ADA, available: '20000000', minAdaCredit: '0', reserved: '0', reservedMinAda: '0', proof },
          { ...CONTROLLED_USDM, available: '75000000', minAdaCredit: '1500000', reserved: '0', reservedMinAda: '0',
            proof }] });
    }
    if (rest === `accounts/${OTHER}`) {
      return json({ accountId: OTHER, committed, registered: true, owner: { credentialKind: 'PAYMENT_KEY',
        keyHash: 'ee'.repeat(28) }, proof, balances: [] });
    }
    if (rest === `accounts/${ACCOUNT.accountId}/controls`) {
      const view = accountControls(flags);
      if (flags.kyc === 'missing') view.assets[0] = { ...view.assets[0], canSend: false, canReceive: false };
      return json(view);
    }
    if (rest === `accounts/${ACCOUNT.accountId}/kyc`) return json(kycView(ACCOUNT.accountId, flags.kyc));
    if (rest === `accounts/${OTHER}/kyc`) return json(kycView(OTHER, flags.kyc ? 'verified' : undefined));
    if (rest === `accounts/${OTHER}/controls`) return json(accountControls({}, OTHER));
    if (rest.endsWith('/sessions')) return json({ grants: [], committed });
    if (rest.endsWith('/withdrawals')) return json({ withdrawals: [], nextBefore: null });
    if (rest === 'forced-transfers') {
      return json({ committed, nextBefore: 0, scanned: 1, forcedTransfers: [{ sequence: 0, vaultId: USDM.vaultId,
        asset: USDM.asset, commandId: 'ab'.repeat(32), from: ACCOUNT.accountId, to: OTHER, amount: '25000000',
        reasonHash: '5e'.repeat(32), height: 6, proof }] });
    }
    return json({ error: 'UNKNOWN_ROUTE', message: rest }, 404);
  });
}

function installWallet(address: string): void {
  const api = {
    getNetworkId: async () => 0,
    getUtxos: async () => [],
    getUsedAddresses: async () => [address],
    getChangeAddress: async () => address,
    getRewardAddresses: async () => [],
    signTx: async () => { throw { code: 2, info: 'not in this test' }; },
    signData: async () => { throw { code: 2, info: 'not in this test' }; },
  };
  const target = window as unknown as { cardano?: Record<string, unknown> };
  target.cardano = { ...(target.cardano ?? {}), testwallet: { name: 'Test Wallet', icon: '', apiVersion: '0.1.0',
    enable: async () => api } };
}

async function open(page: Page, flags: Flags): Promise<void> {
  await page.addInitScript(installWallet, ACCOUNT.addressHex);
  await mockNode(page, flags);
  await page.goto('/');
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-testwallet').click();
  await expect(page.getByTestId('account-id-hex')).toHaveText(ACCOUNT.accountId);
}

async function shot(page: Page, name: string): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(250);
  await page.screenshot({ path: `docs/screenshots/${name}`, fullPage: true });
}

test('a frozen account sees why, what still works, the issuer\'s authorities and the forced transfer', async ({ page }) => {
  await open(page, { frozen: true, kyc: 'verified' });
  const card = page.getByTestId(`balance-${USDM.vaultId}`);
  await expect(card.getByTestId('badge-frozen')).toBeVisible();
  await expect(card.getByTestId('label-ISSUER_CONTROLLED')).toBeVisible();
  await expect(card.getByTestId('control-labels')).toContainText('Issuer can force transfers');
  await expect(card.getByTestId('restriction-notice')).toContainText('frozen this account for this asset');
  await expect(card.getByTestId('escape-note')).toContainText('never block deposits');
  await expect(card.getByTestId('cip113-exit-note')).toContainText('issuer\'s own rules');
  await expect(card.getByTestId('kyc-line')).toHaveAttribute('data-verified', 'true');
  await expect(card.getByTestId('exit-app-link')).toHaveAttribute('href', /exit-app/);
  await card.getByTestId('issuer-controls').locator('summary').click();
  await expect(card.getByTestId('issuer-controls').getByTestId('m-of-n').first()).toHaveText('2-of-3');
  // ADA is not controlled: no badge, no notice.
  await expect(page.getByTestId(`balance-${ADA.vaultId}`).getByTestId('restriction-notice')).toHaveCount(0);
  await expect(page.getByTestId('forced-transfers').getByTestId('forced-amount')).toHaveText('−25 USDM');
  await shot(page, 'controls-dashboard.png');

  await page.getByTestId('action-send').click();
  await page.getByTestId('transfer-vault').selectOption(USDM.vaultId);
  await expect(page.getByTestId('controls-refusal')).toContainText('ACCOUNT_FROZEN');
  await expect(page.getByTestId('controls-refusal').getByTestId('escape-note')).toBeVisible();
  await page.getByTestId('transfer-to').fill(OTHER);
  await page.getByTestId('transfer-amount').fill('1');
  await expect(page.getByTestId('transfer-go')).toBeDisabled();
  await shot(page, 'controls-send-blocked.png');
  await page.getByTestId('modal-close').click();

  await page.getByTestId('action-withdraw').click();
  await page.getByTestId('withdraw-vault').selectOption(USDM.vaultId);
  await expect(page.getByTestId('controls-refusal')).toContainText('ACCOUNT_FROZEN');
  await expect(page.getByTestId('withdraw-go')).toBeDisabled();
});

test('a held account sees the members\' hold for every asset', async ({ page }) => {
  await open(page, { held: true });
  await expect(page.getByTestId('account-held')).toContainText('members have put this account on hold');
  await expect(page.getByTestId(`balance-${USDM.vaultId}`).getByTestId('badge-held')).toBeVisible();
  await page.getByTestId('action-send').click();
  await page.getByTestId('transfer-vault').selectOption(ADA.vaultId);
  await expect(page.getByTestId('controls-refusal')).toContainText('ACCOUNT_HELD');
});

test('an account without the KYC an asset requires is told so and cannot send it', async ({ page }) => {
  await open(page, { kyc: 'missing' });
  const card = page.getByTestId(`balance-${USDM.vaultId}`);
  await expect(card.getByTestId('kyc-text')).toHaveText('Not KYC-verified: needed to send and receive this asset');
  await page.getByTestId('action-send').click();
  await page.getByTestId('transfer-vault').selectOption(USDM.vaultId);
  await expect(page.getByTestId('controls-refusal')).toContainText('KYC_REQUIRED');
  await expect(page.getByTestId('transfer-go')).toBeDisabled();
  await shot(page, 'controls-kyc-required.png');
  // KYC never gates a withdrawal.
  await page.getByTestId('modal-close').click();
  await page.getByTestId('action-withdraw').click();
  await page.getByTestId('withdraw-vault').selectOption(USDM.vaultId);
  await expect(page.getByTestId('controls-refusal')).toHaveCount(0);
});
