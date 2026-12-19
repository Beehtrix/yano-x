/**
 * ADR-066 live run: the issuer console against a real asset-payments chain (no mock), such as the one
 * qa/harness/asset-gateway/devkit-controls-demo.sh starts (DEVKIT_CONTROLS_DEMO.md). The admin's first signer signs in
 * this browser with an injected CIP-30 test wallet (a fixed devnet key); the second signs "on another machine" (the
 * exported signing request, signed with that key) and the copy is merged; the console submits the command and shows
 * the ledger's receipt. Skipped unless ISSUER_LIVE_CHAIN, ISSUER_LIVE_SIGNER and ISSUER_LIVE_COSIGNER are set; run it
 * with ISSUER_NODE_URL pointing at the chain's node (the dev server proxies /api to it):
 *
 *   ISSUER_NODE_URL=http://localhost:7500 ISSUER_LIVE_CHAIN=ctl-devkit-controls-1 \
 *     ISSUER_LIVE_SIGNER="$(devkit-controls-demo.sh gw test-key admin1)" \
 *     ISSUER_LIVE_COSIGNER="$(devkit-controls-demo.sh gw test-key admin2)" npx playwright test e2e/controls-live.spec.ts
 *
 * The command is the issuer pause, which toggles (pause, then resume on the next run): the only action whose form
 * needs no further inputs. ISSUER_LIVE_SHOTS is where the screenshots go (default test-results/live).
 */
import { expect, test, type Page } from '@playwright/test';
import { fromHex } from '../src/lib/hex';
import { parseRequest } from '../src/lib/signing';
import { signDataWith, type TestKey } from '../src/test/testWallet';

const CHAIN = process.env.ISSUER_LIVE_CHAIN ?? '';
const SHOTS = process.env.ISSUER_LIVE_SHOTS ?? 'test-results/live';
const ACTION = 'pause';
const W1 = process.env.ISSUER_LIVE_SIGNER ? JSON.parse(process.env.ISSUER_LIVE_SIGNER) as TestKey : undefined;
const W2 = process.env.ISSUER_LIVE_COSIGNER ? JSON.parse(process.env.ISSUER_LIVE_COSIGNER) as TestKey : undefined;

test.skip(!CHAIN || !W1 || !W2, 'live run: set ISSUER_LIVE_CHAIN, ISSUER_LIVE_SIGNER and ISSUER_LIVE_COSIGNER');

function installTestWallets(wallets: (TestKey & { id: string; name: string })[]): void {
  const hex = (bytes: Uint8Array) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  const unhex = (text: string) => Uint8Array.from(text.match(/../g)!.map((pair) => parseInt(pair, 16)));
  const bstr = (bytes: Uint8Array) => {
    const n = bytes.length;
    const head = n < 24 ? [0x40 | n] : n < 256 ? [0x58, n] : [0x59, n >> 8, n & 0xff];
    return Uint8Array.of(...head, ...bytes);
  };
  const cat = (...parts: Uint8Array[]) => Uint8Array.from(parts.flatMap((part) => Array.from(part)));
  const target = window as unknown as { cardano?: Record<string, unknown> };
  target.cardano = target.cardano ?? {};
  for (const wallet of wallets) {
    const api = {
      getNetworkId: async () => 0,
      getUsedAddresses: async () => [wallet.address],
      getUnusedAddresses: async () => [],
      getChangeAddress: async () => wallet.address,
      getRewardAddresses: async () => [],
      signData: async (addressHex: string, payloadHex: string) => {
        const payload = unhex(payloadHex);
        const address = unhex(addressHex);
        const protectedBytes = cat(Uint8Array.of(0xa2, 0x01, 0x27, 0x67), new TextEncoder().encode('address'),
          bstr(address));
        const toSign = cat(Uint8Array.of(0x84, 0x6a), new TextEncoder().encode('Signature1'), bstr(protectedBytes),
          Uint8Array.of(0x40), bstr(payload));
        const key = await crypto.subtle.importKey('pkcs8', unhex('302e020100300506032b657004220420' + wallet.seed),
          { name: 'Ed25519' }, false, ['sign']);
        const signature = new Uint8Array(await crypto.subtle.sign({ name: 'Ed25519' }, key, toSign));
        const sign1 = cat(Uint8Array.of(0x84), bstr(protectedBytes), Uint8Array.of(0xa0), bstr(payload), bstr(signature));
        const coseKey = cat(Uint8Array.of(0xa4, 0x01, 0x01, 0x03, 0x27, 0x20, 0x06, 0x21), bstr(unhex(wallet.publicKey)));
        return { signature: hex(sign1), key: hex(coseKey) };
      },
    };
    target.cardano[wallet.id] = { name: wallet.name, icon: '', apiVersion: '0.1.0', enable: async () => api };
  }
}

async function shot(page: Page, name: string): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(400);
  await page.screenshot({ path: `${SHOTS}/${name}`, fullPage: true });
}

test(`live: a ${ACTION} composed, co-signed, submitted and its receipt shown`, async ({ page }) => {
  test.setTimeout(180_000);
  const signer = W1!;
  const cosigner = W2!;
  await page.addInitScript(installTestWallets, [{ ...signer, id: 'adminone', name: 'Signer One' }]);
  await page.goto(`/?chain=${CHAIN}`);
  await expect(page.getByTestId('chain-id')).toHaveText(CHAIN, { timeout: 30_000 });
  await expect(page.getByTestId('controls-card')).toBeVisible({ timeout: 30_000 });
  await shot(page, `issuer-01-vault-${ACTION}.png`);
  await page.getByTestId('page-command').click();
  await page.getByTestId(`tab-${ACTION}`).click();
  await page.getByTestId('reason-text').fill('Live run: incident (ADR-066 M1)');
  await shot(page, `issuer-02-compose-${ACTION}.png`);
  await page.getByTestId('compose-go').click();
  await expect(page.getByTestId('fact-domain')).toHaveText('this chain');
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-adminone').click();
  await page.getByTestId(`sign-${signer.keyHash}`).click();
  await expect(page.getByTestId(`key-${signer.keyHash}`)).toHaveAttribute('data-signed', 'true');
  await expect(page.getByTestId('submit')).toBeDisabled();
  const exported = parseRequest(await page.getByTestId('export-text').inputValue());
  const theirs = await signDataWith(cosigner, fromHex(exported.bodyHex));
  const back = JSON.stringify({ ...exported, signatures: [{ keyHash: cosigner.keyHash, coseSign1Hex: theirs.signature,
    coseKeyHex: theirs.key, label: 'co-signer (other machine)' }] });
  await page.getByTestId('import-merge').getByTestId('import-text').fill(back);
  await page.getByTestId('import-merge').getByTestId('import-go').click();
  await expect(page.getByTestId('import-result')).toContainText('Added 1 signature');
  await expect(page.getByTestId('threshold-status')).toHaveAttribute('data-met', 'true');
  await shot(page, `issuer-03-threshold-met-${ACTION}.png`);
  await page.getByTestId('submit').click();
  await expect(page.getByTestId('submitted').getByTestId('receipt-outcome'))
    .toContainText('Command applied at height', { timeout: 120_000 });
  console.log('live commandId', exported.commandId);
  await shot(page, `issuer-04-receipt-${ACTION}.png`);
  await page.reload();
  await expect(page.getByTestId('controls-card')).toBeVisible({ timeout: 30_000 });
  await shot(page, `issuer-05-vault-after-${ACTION}.png`);
});
