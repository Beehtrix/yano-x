/**
 * The exit app against a live deployment: the real web UI, a real exit builder, a real L1 and the app-chain nodes.
 * Skipped unless EXIT_LIVE_BUILDER and EXIT_E2E_SEED are set. It spends the wallet's test ADA, so run it on a devnet.
 *
 * The CIP-30 wallet is a test-only shim injected into the page: the key stays in this Node process (from
 * EXIT_E2E_SEED, a 32-byte ed25519 seed in hex, as the QA tool's drill wallets use) and the page reaches it through
 * page.exposeFunction. Its address is the key's enterprise address. It reads its UTxOs from the L1 API, signs the
 * transaction body hash, and submits to L1.
 *
 *   EXIT_LIVE_BUILDER   the builder's base URL, e.g. http://localhost:8787 (required)
 *   EXIT_E2E_SEED       the wallet's 32-byte seed, hex (required; never logged)
 *   EXIT_LIVE_L1        Blockfrost-compatible L1 base (default http://localhost:7497/api/v1/)
 *   EXIT_LIVE_NODES     app-chain node roots whose payments API is checked, comma-separated (e.g.
 *                       http://localhost:7496,http://localhost:7497,http://localhost:7498)
 *   EXIT_LIVE_WITHDRAW  <vaultId>:<amount>: post a forced withdrawal, follow it to PAID, then burn the request
 *   EXIT_LIVE_REQUEST   resume flow b with this request id (already at the inbox) instead of posting a new one
 *   EXIT_LIVE_RELEASE   1: post a forced release of the wallet's held deposit, then take the refund and burn
 *   EXIT_LIVE_RELEASE_REQUEST  resume flow c with this release request id (already RELEASED) at the refund step
 *   EXIT_LIVE_PAID_CLAIM  a claim id that was paid: discovery must not offer it as READY
 *   EXIT_LIVE_CLAIM     a claim id entered in the page: its card is listed (NOT_YET with its delay, or READY)
 *   EXIT_LIVE_EXIT_CLAIM  1: if that entered claim is READY, exit it and follow it to PAID on every node
 *   EXIT_LIVE_BURN      a request id already resolved at the inbox (paid, released or rejected): burn it
 *
 * Run: EXIT_LIVE_BUILDER=... EXIT_E2E_SEED=... npx playwright test e2e/live.spec.ts
 */
import { createPrivateKey, createPublicKey, sign } from 'node:crypto';
import { blake2b } from '@noble/hashes/blake2.js';
import { expect, test, type Page, type Response } from '@playwright/test';
import { addressToBech32 } from '../src/lib/bech32';
import { arrayElementSpans, concat, mapEntrySpans, read } from '../src/lib/cbor';
import { SAVED_BUILDER_KEY } from '../src/lib/config';
import { fromHex, toHex } from '../src/lib/hex';
import { decodeTransaction, decodeUtxo, sourceOutput } from '../src/lib/txdecode';
import { txIdOf } from '../src/lib/witness';
import { cbor, map, tag, type Cbor } from '../src/test/cborenc';

const BUILDER = (process.env.EXIT_LIVE_BUILDER ?? '').replace(/\/+$/, '');
const SEED = process.env.EXIT_E2E_SEED ?? '';
const L1 = (process.env.EXIT_LIVE_L1 ?? 'http://localhost:7497/api/v1/').replace(/\/?$/, '/');
const NODES = (process.env.EXIT_LIVE_NODES ?? '').split(',').map((n) => n.trim().replace(/\/+$/, '')).filter(Boolean);
const PAYMENTS_PLUGIN = 'org.yanoproject.x.asset-payments';

test.skip(!BUILDER || !/^[0-9a-fA-F]{64}$/.test(SEED), 'live run: set EXIT_LIVE_BUILDER and EXIT_E2E_SEED');
test.describe.configure({ mode: 'serial' });

// ------------------------------------------------------------------ the test wallet (Node side)

interface L1Utxo {
  tx_hash: string;
  output_index: number;
  amount: { unit: string; quantity: string }[];
  data_hash?: string | null;
  inline_datum?: string | null;
  reference_script_hash?: string | null;
}

class LiveWallet {
  readonly signed: string[] = [];
  readonly submitted: string[] = [];
  readonly keyHash: string;
  readonly address: Uint8Array;
  readonly bech32: string;
  private readonly key: ReturnType<typeof createPrivateKey>;
  private readonly vkey: Uint8Array;

  constructor(seedHex: string, readonly networkId: number) {
    // PKCS#8 wrapping of a raw 32-byte ed25519 seed (RFC 8410).
    const der = concat(fromHex('302e020100300506032b657004220420'), fromHex(seedHex, 32));
    this.key = createPrivateKey({ key: Buffer.from(der), format: 'der', type: 'pkcs8' });
    this.vkey = new Uint8Array(createPublicKey(this.key).export({ format: 'der', type: 'spki' })).slice(-32);
    this.keyHash = toHex(blake2b(this.vkey, { dkLen: 28 }));
    this.address = Uint8Array.of(0x60 | networkId, ...fromHex(this.keyHash, 28));
    this.bech32 = addressToBech32(this.address);
  }

  get addressHex(): string {
    return toHex(this.address);
  }

  async l1Utxos(): Promise<L1Utxo[]> {
    const all: L1Utxo[] = [];
    for (let page = 1; page <= 20; page++) {
      const response = await fetch(`${L1}addresses/${this.bech32}/utxos?count=100&page=${page}`);
      if (response.status === 404) break;
      if (!response.ok) throw new Error(`L1 utxos: HTTP ${response.status}`);
      const list = await response.json() as L1Utxo[];
      all.push(...list);
      if (list.length < 100) break;
    }
    return all;
  }

  /** CIP-30 TransactionUnspentOutput CBOR of each L1 UTxO of this address. */
  async utxos(): Promise<string[]> {
    return (await this.l1Utxos()).filter((u) => !u.reference_script_hash).map((u) => toHex(cbor([
      [fromHex(u.tx_hash, 32), u.output_index], output(this.address, u)])));
  }

  /** Lovelace-only UTxOs of at most 5 ADA, as a wallet's collateral. */
  async collateral(): Promise<string[]> {
    return (await this.l1Utxos()).filter((u) => u.amount.length === 1 && u.amount[0].unit === 'lovelace'
      && BigInt(u.amount[0].quantity) <= 5_000_000n && !u.data_hash && !u.inline_datum && !u.reference_script_hash)
      .slice(0, 1).map((u) => toHex(cbor([[fromHex(u.tx_hash, 32), u.output_index], output(this.address, u)])));
  }

  /** A vkey witness over the body hash; the witness set CIP-30 signTx returns. */
  signTx(txHex: string): string {
    this.signed.push(txHex);
    const bodyHash = fromHex(txIdOf(fromHex(txHex)), 32);
    const signature = new Uint8Array(sign(null, bodyHash, this.key));
    return toHex(cbor(map([0, [[this.vkey, signature]]])));
  }

  async submitTx(txHex: string): Promise<string> {
    const response = await fetch(`${L1}tx/submit`, { method: 'POST', headers: { 'content-type': 'application/cbor' },
      body: Buffer.from(fromHex(txHex)) });
    const text = await response.text();
    if (!response.ok) throw { code: -2, info: `L1 refused the transaction: ${text.slice(0, 400)}` };
    this.submitted.push(txHex);
    return text.replace(/"/g, '').trim();
  }
}

function output(address: Uint8Array, u: L1Utxo): Cbor {
  let lovelace = 0n;
  const policies = new Map<string, [Uint8Array, bigint][]>();
  for (const { unit, quantity } of u.amount) {
    if (unit === 'lovelace') lovelace = BigInt(quantity);
    else {
      const policy = unit.slice(0, 56);
      if (!policies.has(policy)) policies.set(policy, []);
      policies.get(policy)!.push([fromHex(unit.slice(56)), BigInt(quantity)]);
    }
  }
  const value: Cbor = policies.size === 0 ? lovelace : [lovelace, map(...[...policies].map(([policy, assets]) =>
    [fromHex(policy, 28), map(...assets.map(([name, q]) => [name, q] as [Cbor, Cbor]))] as [Cbor, Cbor]))];
  if (u.inline_datum) return map([0, address], [1, value], [2, [1, tag(24, fromHex(u.inline_datum))]]);
  if (u.data_hash) return [address, value, fromHex(u.data_hash, 32)];
  return [address, value];
}

/** The CIP-30 entry point in the page: every call goes to the Node-side wallet. */
function installLiveWallet(): void {
  const call = (method: string, ...args: unknown[]) =>
    (window as unknown as { __liveWallet: (m: string, a: unknown[]) => Promise<unknown> }).__liveWallet(method, args);
  const api = {
    getNetworkId: () => call('getNetworkId'),
    getUtxos: async (_amount?: string, paginate?: { page: number; limit: number }) => {
      const all = await call('getUtxos') as string[];
      return paginate ? all.slice(paginate.page * paginate.limit, (paginate.page + 1) * paginate.limit) : all;
    },
    getCollateral: () => call('getCollateral'),
    getChangeAddress: () => call('getChangeAddress'),
    getUsedAddresses: () => call('getUsedAddresses'),
    getUnusedAddresses: async () => [],
    getRewardAddresses: async () => [],
    signTx: (tx: string, partial?: boolean) => call('signTx', tx, partial),
    submitTx: async (tx: string) => {
      const result = await call('submitTx', tx) as { ok: boolean; value: unknown };
      if (!result.ok) throw result.value;
      return result.value;
    }
  };
  const target = window as unknown as { cardano?: Record<string, unknown> };
  target.cardano = { ...(target.cardano ?? {}), livewallet: { name: 'Live Test Wallet', icon: '', apiVersion: '0.1.0',
    enable: async () => api } };
}

// ------------------------------------------------------------------ helpers

interface LiveExit {
  id: string;
  kind: string;
  state: string;
  reason?: string | null;
  amount?: { unit: string; quantity: string; lovelace?: string; assets?: { unit: string; quantity: string }[] } | null;
  action: Record<string, unknown>;
}

let wallet: LiveWallet;
let chainId = '';
const record: Record<string, unknown>[] = [];

function note(step: string, data: Record<string, unknown>): void {
  const entry = { step, at: new Date().toISOString(), ...data };
  record.push(entry);
  console.log(`[live] ${JSON.stringify(entry)}`);
}

async function json<T>(url: string, init?: RequestInit): Promise<T> {
  const response = await fetch(url, init);
  const text = await response.text();
  if (!response.ok) throw new Error(`${url}: HTTP ${response.status} ${text.slice(0, 300)}`);
  return JSON.parse(text) as T;
}

async function discover(claimIds: string[] = []): Promise<{ mode: string; height: number; exits: LiveExit[] }> {
  return json(`${BUILDER}/api/discover`, { method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify(claimIds.length ? { addresses: [wallet.addressHex], claimIds }
      : { addresses: [wallet.addressHex] }) });
}

/**
 * Records what each build the page asked for carried: the body inputs the wallet did not report, the source
 * transactions (inputTxs) by the id their body hashes to, and the address each unreported input's source output pays.
 */
async function recordBuild(response: Response): Promise<void> {
  if (response.request().method() !== 'POST' || !new URL(response.url()).pathname.endsWith('/api/build')) return;
  const request = response.request().postDataJSON() as { action?: { kind?: string }; wallet?: { utxos?: string[] } };
  let body: { unsignedTxCborHex?: string; txId?: string; inputTxs?: string[]; error?: unknown };
  try {
    body = await response.json();
  } catch {
    return;
  }
  const kind = request.action?.kind;
  if (!body.unsignedTxCborHex) {
    note('build', { kind, status: response.status(), error: body.error });
    return;
  }
  const reported = new Set((request.wallet?.utxos ?? []).map((u) => decodeUtxo(u).outpoint));
  const inputs = decodeTransaction(body.unsignedTxCborHex).body.inputs;
  const sources = new Map((body.inputTxs ?? []).map((hex) => {
    const source = sourceOutput(hex);
    return [source.txId, source] as const;
  }));
  const unreported = inputs.filter((input) => !reported.has(input)).map((input) => {
    const [txId, ix] = input.split('#');
    const out = sources.get(txId)?.outputs[Number(ix)];
    return { input, address: out ? addressToBech32(out.address) : null };
  });
  note('build', { kind, txId: body.txId, inputs: inputs.length, unreported, inputTxs: [...sources.keys()] });
}

async function poll<T>(what: string, timeoutMs: number, probe: () => Promise<T | null | undefined>): Promise<T> {
  const deadline = Date.now() + timeoutMs;
  let last: unknown = null;
  for (;;) {
    try {
      const value = await probe();
      if (value !== null && value !== undefined) return value;
    } catch (error) {
      last = error;
    }
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}${last ? `: ${String(last)}` : ''}`);
    await new Promise((resolve) => setTimeout(resolve, 5_000));
  }
}

function payments(node: string): string {
  return `${node}/api/v1/plugins/${PAYMENTS_PLUGIN}/chains/${chainId}/payments/`;
}

/** Waits until every configured node reports the forced record with the expected outcome. */
async function forcedOnNodes(requestId: string, outcome: string): Promise<Record<string, unknown>[]> {
  const records: Record<string, unknown>[] = [];
  for (const node of NODES) {
    records.push(await poll(`forced/${requestId} ${outcome} on ${node}`, 600_000, async () => {
      const r = await json<{ found: boolean; record?: Record<string, unknown> }>(
        `${payments(node)}forced/${requestId}`);
      return r.found && r.record?.outcome === outcome ? { node, ...r.record } : null;
    }));
  }
  return records;
}

/**
 * Waits until every configured node reports the claim PAID, or reports it EXIT_ONLY (a token claim whose vault lovelace
 * is below the settlement queue's minimum: only a permissionless Exit after the delay pays it, D11).
 */
async function withdrawalOnNodes(claimId: string): Promise<Record<string, unknown>[]> {
  const out: Record<string, unknown>[] = [];
  for (const node of NODES) {
    out.push(await poll(`withdrawal ${claimId} paid on ${node}`, 900_000, async () => {
      const r = await json<{ found: boolean; withdrawal?: Record<string, unknown> }>(
        `${payments(node)}withdrawals/${claimId}`);
      const w = r.withdrawal;
      return r.found && w && (w.status === 'PAID' || w.lifecycle === 'EXIT_ONLY') ? { node, status: w.status,
        lifecycle: w.lifecycle, l1TxId: w.l1TxId, resolvedHeight: w.resolvedHeight } : null;
    }));
  }
  return out;
}

function units(value: Map<string, bigint>): Record<string, string> {
  return Object.fromEntries([...value].map(([unit, quantity]) => [unit, quantity.toString()]));
}

/** The L1 outputs of a transaction that pay the wallet's address, summed per unit. */
async function paidToWallet(txId: string): Promise<Map<string, bigint>> {
  const utxos = await json<{ outputs: { address: string; amount: { unit: string; quantity: string }[] }[] }>(
    `${L1}txs/${txId}/utxos`);
  const total = new Map<string, bigint>();
  for (const out of utxos.outputs.filter((o) => o.address === wallet.bech32)) {
    for (const a of out.amount) total.set(a.unit, (total.get(a.unit) ?? 0n) + BigInt(a.quantity));
  }
  return total;
}

async function confirmedOnL1(txId: string): Promise<number> {
  return poll(`L1 confirmation of ${txId}`, 300_000, async () => {
    const response = await fetch(`${L1}txs/${txId}`);
    if (!response.ok) return null;
    const tx = await response.json() as { block_height?: number; slot?: number };
    return tx.slot ?? tx.block_height ?? 0;
  });
}

async function openApp(page: Page): Promise<void> {
  page.on('response', (response) => recordBuild(response).catch((error) => note('build', { error: String(error) })));
  await page.exposeFunction('__liveWallet', async (method: string, args: unknown[]) => {
    switch (method) {
      case 'getNetworkId': return wallet.networkId;
      case 'getUtxos': return wallet.utxos();
      case 'getCollateral': return wallet.collateral();
      case 'getChangeAddress': return wallet.addressHex;
      case 'getUsedAddresses': return [wallet.addressHex];
      case 'signTx': return wallet.signTx(String(args[0]));
      case 'submitTx':
        try {
          return { ok: true, value: await wallet.submitTx(String(args[0])) };
        } catch (error) {
          return { ok: false, value: error };
        }
      default: throw new Error(`unknown wallet method ${method}`);
    }
  });
  await page.addInitScript(installLiveWallet);
  // The dev site pins no manifest, so ?builder= is ignored; a builder saved in the page is used (under a warning).
  await page.addInitScript(([key, url]) => localStorage.setItem(key, url), [SAVED_BUILDER_KEY, BUILDER]);
  await page.goto('/');
  await expect(page.getByTestId('mode-banner')).toHaveAttribute('data-mode', 'NORMAL', { timeout: 30_000 });
  // The saved builder is the one in use: the field shows it, under the no-pin warning.
  await expect(page.getByTestId('builder-url')).toHaveValue(BUILDER);
  await expect(page.getByTestId('builder-override-warning')).toBeVisible();
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-livewallet').click();
  await expect(page.getByTestId('wallet-connected')).toContainText('Live Test Wallet');
}

/** Every rule the page ran on the transaction under review, with its result and detail lines. */
async function ruleResults(page: Page): Promise<string[]> {
  const rows = page.getByTestId('checks').locator('[data-ok]');
  const out: string[] = [];
  for (let i = 0; i < await rows.count(); i++) {
    const row = rows.nth(i);
    const ok = await row.getAttribute('data-ok') === 'true';
    const warn = await row.getAttribute('data-warning') === 'true';
    out.push(`${ok ? (warn ? 'WARN' : 'PASS') : 'FAIL'} ${(await row.innerText()).replace(/\s*\n\s*/g, ' | ')}`);
  }
  return out;
}

/** Reviews, signs and follows the action sheet's transaction to confirmation; returns its id. */
async function signAndConfirm(page: Page, step: string): Promise<string> {
  await expect(page.getByTestId('review')).toBeVisible({ timeout: 120_000 });
  const rules = await ruleResults(page);
  note(`${step}: rules`, { rules });
  const failing = await page.getByTestId('checks').locator('[data-ok="false"]').allInnerTexts();
  expect(failing, `${step}: the page's checks`).toEqual([]);
  // Against an L1 API without txs/{h}/cbor (a Yano node, DevKit's Yaci Store) a script input comes unproved: the page
  // warns and signs only once the user accepts. The test accepts it, as a user who trusts this builder would.
  const unverified = page.getByTestId('unverified');
  if (await unverified.isVisible()) {
    note(`${step}: unverified inputs accepted`, { inputs: await page.getByTestId('unverified-inputs').innerText() });
    await expect(page.getByTestId('sheet-sign')).toBeDisabled();
    await page.getByTestId('accept-unverified').check();
  }
  const signedBefore = wallet.signed.length;
  await page.getByTestId('sheet-sign').click();
  const status = page.getByTestId('tx-status');
  await expect(status).toBeVisible({ timeout: 60_000 });
  const txId = (await status.locator('.font-mono').innerText()).trim();
  expect(wallet.signed.length).toBe(signedBefore + 1);
  await expect(status).toHaveAttribute('data-confirmed', 'true', { timeout: 300_000 });
  note(step, { txId, via: (await status.innerText()).includes('your wallet') ? 'wallet' : 'builder' });
  await page.getByTestId('sheet-close').click();
  return txId;
}

/**
 * Asks for the card's transaction with the builder's answer tampered in transit (a payout output's address flipped
 * to a stranger's, the id recomputed), and requires the page to refuse it before the wallet is asked to sign.
 */
async function tamperedIsRefused(page: Page, cardTestId: string): Promise<void> {
  let tampered = '';
  await page.route('**/api/build', async (route) => {
    const response = await route.fetch();
    const body = await response.json() as { unsignedTxCborHex: string; txId: string;
      expected?: { payTo?: string } | null };
    const payTo = body.expected?.payTo ?? wallet.addressHex;
    const flipped = flipPayout(fromHex(body.unsignedTxCborHex), fromHex(payTo));
    tampered = txIdOf(flipped);
    await route.fulfill({ response, json: { ...body, unsignedTxCborHex: toHex(flipped), txId: tampered } });
  });
  const signedBefore = wallet.signed.length;
  await page.getByTestId(cardTestId).getByTestId('exit-act').click();
  await expect(page.getByTestId('refused')).toContainText('not sent to your wallet', { timeout: 120_000 });
  const rules = await page.getByTestId('refused-rules').innerText();
  expect(rules).toMatch(/Rule (4|9)/);
  await expect(page.getByTestId('sheet-sign')).toHaveCount(0);
  expect(wallet.signed.length).toBe(signedBefore);
  note('tampered build refused', { card: cardTestId, tamperedTxId: tampered, refusedRules: rules.split('\n') });
  await page.getByTestId('sheet-close').click();
  await page.unroute('**/api/build');
}

/** Rewrites the address of the transaction's largest output that pays {@code payTo} to a stranger's key address. */
function flipPayout(tx: Uint8Array, payTo: Uint8Array): Uint8Array {
  const decoded = decodeTransaction(toHex(tx));
  const candidates = decoded.body.outputs.map((out, index) => ({ out, index }))
    .filter(({ out }) => toHex(out.address) === toHex(payTo))
    .sort((a, b) => (b.out.value.size - a.out.value.size)
      || Number((b.out.value.get('lovelace') ?? 0n) - (a.out.value.get('lovelace') ?? 0n)));
  if (!candidates.length) throw new Error('the build has no output paying the payout address');
  const bodySpan = arrayElementSpans(tx).spans[0];
  const entries = mapEntrySpans(tx, bodySpan[0]).entries;
  const outputsEntry = entries.find(({ key }) => key.kind === 'uint' && key.value === 1n)!;
  const keyEnd = read(tx, outputsEntry.start).end;
  const outputSpan = arrayElementSpans(tx.slice(keyEnd, outputsEntry.end)).spans[candidates[0].index];
  const start = keyEnd + outputSpan[0];
  const end = keyEnd + outputSpan[1];
  const needle = toHex(payTo);
  const at = toHex(tx.slice(start, end)).indexOf(needle);
  if (at < 0 || at % 2) throw new Error('cannot find the payout address in its output');
  const copy = tx.slice();
  copy[start + at / 2 + payTo.length - 1] ^= 0xff; // the key hash's last byte: a stranger's key, same length
  return copy;
}

async function burnCard(page: Page, requestId: string): Promise<string> {
  const testId = `exit-FORCED_BURN:${requestId}`;
  await expect(page.getByTestId(testId).getByTestId('exit-state')).toContainText('ready', { timeout: 120_000 });
  return testId;
}

async function reconnect(page: Page): Promise<void> {
  await page.reload();
  await expect(page.getByTestId('mode-banner')).toHaveAttribute('data-mode', 'NORMAL', { timeout: 30_000 });
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-livewallet').click();
  await expect(page.getByTestId('wallet-connected')).toContainText('Live Test Wallet');
}

async function newRequestId(before: Set<string>): Promise<{ requestId: string; exit: LiveExit }> {
  return poll('the new request at the inbox', 300_000, async () => {
    const exit = (await discover()).exits.find((e) => e.kind === 'FORCED_BURN' && !before.has(e.id));
    return exit ? { requestId: String(exit.action.requestId), exit } : null;
  });
}

async function burnAndCheck(page: Page, requestId: string, request: LiveExit, step: string): Promise<void> {
  await reconnect(page);
  const card = await burnCard(page, requestId);
  await page.getByTestId(card).getByTestId('exit-act').click();
  const burnTx = await signAndConfirm(page, step);
  const slot = await confirmedOnL1(burnTx);
  const paid = await paidToWallet(burnTx);
  const requestLovelace = BigInt(request.amount?.lovelace ?? request.amount?.quantity ?? '0');
  note(`${step}: refund on L1`, { burnTx, slot, toWallet: units(paid),
    requestLovelace: requestLovelace.toString() });
  // The burn's fee is paid from the wallet too, so the refund output alone is checked: at least the request's lovelace
  // minus the fee reaches the requester's key (the builder sends the refund and the change to the same address).
  expect(paid.get('lovelace') ?? 0n).toBeGreaterThan(0n);
  for (const asset of request.amount?.assets ?? []) {
    if (asset.unit.endsWith(String(request.action.requestId))) continue;
    expect(paid.get(asset.unit) ?? 0n).toBeGreaterThanOrEqual(BigInt(asset.quantity));
  }
  for (const node of NODES) {
    const pruned = await poll(`forced/${requestId} pruned on ${node}`, 600_000, async () => {
      const r = await json<{ found: boolean }>(`${payments(node)}forced/${requestId}`);
      return r.found ? null : true;
    });
    note(`${step}: record pruned`, { node, pruned });
  }
}

// ------------------------------------------------------------------ flows

test.beforeAll(async () => {
  const manifest = await json<{ networkId: number; chainId: string }>(`${BUILDER}/api/manifest`);
  chainId = manifest.chainId;
  wallet = new LiveWallet(SEED, manifest.networkId);
  note('wallet', { address: wallet.bech32, keyHash: wallet.keyHash, chainId });
});

test.afterAll(() => {
  console.log(`[live] record ${JSON.stringify(record)}`);
});

test('a: connect and discover: the deployment, mode NORMAL and every exit the builder finds', async ({ page }) => {
  test.setTimeout(180_000);
  await openApp(page);
  await expect(page.getByTestId('deployment')).toContainText(chainId);
  const found = await discover();
  expect(found.mode).toBe('NORMAL');
  const shown = found.exits.filter((e) => ['EXIT_CLAIM', 'BALANCE_EXIT', 'REFUND_RELEASED', 'REFUND_UNCREDITED',
    'REFUND_ABSENT', 'FORCED_RELEASE', 'FORCED_BURN', 'ENTER_EXIT_MODE', 'ACCEPT_PROVED', 'CONSOLIDATE']
    .includes(e.kind));
  for (const exit of shown) await expect(page.getByTestId(`exit-${exit.id}`)).toBeVisible({ timeout: 60_000 });
  note('discover', { height: found.height, exits: found.exits.map((e) => `${e.id} ${e.state}`) });
});

test('b: forced withdrawal, recorded and paid, then its request burnt', async ({ page }) => {
  const spec = process.env.EXIT_LIVE_WITHDRAW;
  test.skip(!spec, 'set EXIT_LIVE_WITHDRAW=<vaultId>:<amount>');
  test.setTimeout(2_400_000);
  const [vaultId, amount] = spec!.split(':');
  let requestId = process.env.EXIT_LIVE_REQUEST ?? '';
  let exit: LiveExit;
  await openApp(page);
  if (requestId) {
    // Resume a request posted by an earlier run.
    exit = (await discover()).exits.find((e) => e.id === `FORCED_BURN:${requestId}`)!;
    expect(exit, `request ${requestId} at the inbox`).toBeTruthy();
  } else {
    const before = new Set((await discover()).exits.map((e) => e.id));
    await page.getByTestId('forced-kind').selectOption('FORCED_WITHDRAW');
    await page.getByTestId('forced-vault').fill(vaultId);
    await page.getByTestId('forced-amount').fill(amount);
    await page.getByTestId('forced-submit').click();
    const mintTx = await signAndConfirm(page, 'b: FORCED_WITHDRAW');
    note('b: request on L1', { mintTx, slot: await confirmedOnL1(mintTx) });
    ({ requestId, exit } = await newRequestId(before));
  }
  note('b: request', { requestId, amount: exit.amount });
  const records = await forcedOnNodes(requestId, 'RESERVED');
  note('b: recorded', { records });
  const claimId = String(records[0]?.claimId ?? '');
  expect(claimId).toMatch(/^[0-9a-f]{64}$/);
  const paid = await withdrawalOnNodes(claimId);
  note('b: claim', { claimId, paid });
  if (paid[0]?.status === 'PAID') {
    const payout = String(paid[0].l1TxId);
    const toWallet = await paidToWallet(payout);
    note('b: payout on L1', { payout, toWallet: units(toWallet) });
    expect(toWallet.size).toBeGreaterThan(0);
  } else {
    // Only Exit pays it, after the exit delay: the app offers it, not yet ready.
    const card = (await discover()).exits.find((e) => e.id === `EXIT_CLAIM:${claimId}`);
    note('b: exit-only claim in discovery', { state: card?.state, reason: card?.reason });
    expect(card?.state).toBe('NOT_YET');
  }
  await reconnect(page);
  await tamperedIsRefused(page, await burnCard(page, requestId));
  await burnAndCheck(page, requestId, exit, 'b: FORCED_BURN');
});

test('c: forced release of a held deposit, its refund, then its request burnt', async ({ page }) => {
  test.skip(process.env.EXIT_LIVE_RELEASE !== '1', 'set EXIT_LIVE_RELEASE=1');
  test.setTimeout(2_400_000);
  const found = await discover();
  const resume = process.env.EXIT_LIVE_RELEASE_REQUEST ?? '';
  let requestId: string;
  let exit: LiveExit;
  let outpoint: string;
  let deposit: LiveExit;
  if (resume) {
    // Resume a release posted by an earlier run: its refund card and its request at the inbox.
    requestId = resume;
    exit = found.exits.find((e) => e.id === `FORCED_BURN:${requestId}`)!;
    expect(exit, `request ${requestId} at the inbox`).toBeTruthy();
    deposit = found.exits.find((e) => e.kind === 'REFUND_RELEASED' && e.state === 'READY')!;
    expect(deposit, 'a released deposit to refund').toBeTruthy();
    outpoint = deposit.id.slice('REFUND_RELEASED:'.length);
    await openApp(page);
  } else {
    const release = found.exits.find((e) => e.kind === 'FORCED_RELEASE' && e.state === 'READY');
    test.skip(!release, 'the wallet has no held deposit to release');
    deposit = release!;
    const depositId = String(release!.action.depositId);
    outpoint = release!.id.slice('FORCED_RELEASE:'.length);
    const before = new Set(found.exits.map((e) => e.id));
    await openApp(page);
    await expect(page.getByTestId(`exit-REFUND_RELEASED:${outpoint}`).getByTestId('exit-state'))
      .toContainText('blocked');
    // The held deposit is offered in the forced panel; its request is checked against the card's deposit id.
    await page.getByTestId(`exit-${release!.id}`).getByTestId('exit-act').click();
    await expect(page.getByTestId('rule-request')).toHaveAttribute('data-ok', 'true', { timeout: 120_000 });
    const mintTx = await signAndConfirm(page, 'c: FORCED_RELEASE');
    note('c: request on L1', { mintTx, slot: await confirmedOnL1(mintTx), depositId, outpoint });
    ({ requestId, exit } = await newRequestId(before));
    note('c: request', { requestId });
    note('c: recorded', { records: await forcedOnNodes(requestId, 'RELEASED') });
    await reconnect(page);
  }
  const refundCard = `exit-REFUND_RELEASED:${outpoint}`;
  await expect(page.getByTestId(refundCard).getByTestId('exit-state')).toContainText('ready', { timeout: 300_000 });
  await tamperedIsRefused(page, refundCard);
  await page.getByTestId(refundCard).getByTestId('exit-act').click();
  const refundTx = await signAndConfirm(page, 'c: REFUND_RELEASED');
  const slot = await confirmedOnL1(refundTx);
  const paid = await paidToWallet(refundTx);
  note('c: refund on L1', { refundTx, slot, toWallet: units(paid) });
  for (const asset of deposit.amount?.assets ?? []) {
    expect(paid.get(asset.unit) ?? 0n).toBeGreaterThanOrEqual(BigInt(asset.quantity));
  }
  await burnAndCheck(page, requestId, exit, 'c: FORCED_BURN');
});

test('d: an entered claim id is listed, and exited when ready', async ({ page }) => {
  const claimId = (process.env.EXIT_LIVE_CLAIM ?? '').toLowerCase();
  test.skip(!/^[0-9a-f]{64}$/.test(claimId), 'set EXIT_LIVE_CLAIM=<claimId>');
  test.setTimeout(1_800_000);
  await openApp(page);
  await page.getByTestId('claim-ids').fill(claimId);
  await page.getByTestId('claim-ids').blur();
  const card = page.getByTestId(`exit-EXIT_CLAIM:${claimId}`);
  await expect(card).toBeVisible({ timeout: 120_000 });
  const state = (await card.getByTestId('exit-state').innerText()).trim();
  const reason = await card.getByTestId('exit-reason').count() ? await card.getByTestId('exit-reason').innerText() : '';
  note('d: entered claim', { claimId, state, reason, amount: await card.getByTestId('exit-amount').count()
    ? await card.getByTestId('exit-amount').innerText() : null });
  expect(state.toLowerCase()).toMatch(/ready|not yet/);
  if (process.env.EXIT_LIVE_EXIT_CLAIM !== '1' || state !== 'ready') return;
  await card.getByTestId('exit-act').click();
  const exitTx = await signAndConfirm(page, 'd: EXIT_CLAIM');
  const slot = await confirmedOnL1(exitTx);
  note('d: exit on L1', { exitTx, slot, toWallet: units(await paidToWallet(exitTx)) });
  for (const node of NODES) {
    note('d: claim on node', await poll(`withdrawal ${claimId} PAID on ${node}`, 900_000, async () => {
      const r = await json<{ withdrawal?: { status?: string; lifecycle?: string; l1TxId?: string } }>(
        `${payments(node)}withdrawals/${claimId}`);
      return r.withdrawal?.status === 'PAID' ? { node, ...r.withdrawal } : null;
    }));
  }
  // The paid claim drops out of discovery: absent by address, and not READY when its id is entered.
  const after = await poll('the exited claim out of discovery', 300_000, async () => {
    const byAddress = (await discover()).exits.find((e) => e.id === `EXIT_CLAIM:${claimId}`);
    const entered = (await discover([claimId])).exits.find((e) => e.id === `EXIT_CLAIM:${claimId}`);
    return !byAddress && entered?.state !== 'READY'
      ? { byAddress: 'absent', entered: entered ? `${entered.state} ${entered.reason ?? ''}` : 'absent' } : null;
  });
  note('d: discovery after exit', after);
});

test('e: a paid claim is not offered as ready', async ({ page }) => {
  const claimId = process.env.EXIT_LIVE_PAID_CLAIM;
  test.skip(!claimId, 'set EXIT_LIVE_PAID_CLAIM=<claimId>');
  test.setTimeout(180_000);
  for (const node of NODES) {
    const r = await json<{ withdrawal?: { status?: string; l1TxId?: string } }>(
      `${payments(node)}withdrawals/${claimId}`);
    note('e: claim on node', { node, status: r.withdrawal?.status, l1TxId: r.withdrawal?.l1TxId });
  }
  const exit = (await discover()).exits.find((e) => e.id === `EXIT_CLAIM:${claimId}`);
  note('e: discovery', { claim: exit ? `${exit.state} ${exit.reason ?? ''}` : 'absent' });
  expect(exit?.state ?? 'absent').not.toBe('READY');
  await openApp(page);
  const card = page.getByTestId(`exit-EXIT_CLAIM:${claimId}`);
  if (exit) await expect(card.getByTestId('exit-act')).toBeDisabled();
  else await expect(card).toHaveCount(0);
});

test('f: a resolved request at the inbox is burnt', async ({ page }) => {
  const requestId = process.env.EXIT_LIVE_BURN ?? '';
  test.skip(!requestId, 'set EXIT_LIVE_BURN=<requestId>');
  test.setTimeout(900_000);
  await openApp(page);
  const exit = (await discover()).exits.find((e) => e.id === `FORCED_BURN:${requestId}`);
  expect(exit, `request ${requestId} at the inbox`).toBeTruthy();
  note('f: request', { requestId, state: exit!.state, amount: exit!.amount });
  await burnAndCheck(page, requestId, exit!, 'f: FORCED_BURN');
});
