/**
 * The issuer console end to end in a browser, against a mocked node API (route interception) and injected CIP-30
 * test wallets that sign with the ledger tests' fixed TestWallet seeds. The mock encodes, verifies and assembles with
 * the console's own codec (whose bytes the unit tests pin to the Java contracts' vectors) and checks every signature
 * and threshold as the domain API does. No chain or node is involved.
 */
import { expect, test, type Page } from '@playwright/test';
import { encode, readAll } from '../src/lib/cbor';
import { checkSignature } from '../src/lib/cose';
import { fromHex, toHex } from '../src/lib/hex';
import { accountIdBech32 } from '../src/lib/ids';
import { decodeBody, decodeCommand, encodeBody, encodeCommand, type IssuerAction } from '../src/lib/issuer';
import { issuerReceiptKeyHex } from '../src/lib/receipt';
import { parseRequest, thresholdProgress } from '../src/lib/signing';
import { decodeAttestationBody, encodeAttestation, encodeAttestationBody, kycKeyHex } from '../src/lib/kyc';
import { CONTROLS, INFO, USDM, W1, W2, W3 } from '../src/test/fixtures';
import { signDataWith, type TestKey } from '../src/test/testWallet';
import { V } from '../src/test/vectors';

const SHOTS = 'docs/screenshots';
const CHAIN = INFO.chainId;
const BASE = `/api/v1/plugins/org.yanoproject.x.asset-payments/chains/${CHAIN}/payments/`;
const HOLDER = '11'.repeat(28);
const FROZEN = '33'.repeat(28);
const OTHER = '22'.repeat(28);
const VERIFIED = '55'.repeat(28);
/** The e2e chain: the admin (2-of-3) also holds the freezer and pauser roles; forced transfers are 2-of-2. */
const CONTROLS_E2E = { ...CONTROLS, powers: [...CONTROLS.powers, 'KYC'], roles: { ...CONTROLS.roles,
  freezer: { enabled: true, holder: null, heldByAdmin: true },
  kycManager: { enabled: true, holder: null, heldByAdmin: true } },
  kycPolicy: { requireSender: false, requireReceiver: true, verifiers: [W3.keyHash] },
  trustLabels: [...CONTROLS.trustLabels, 'KYC_POLICY'],
  kyc: { ledgerRequireSender: false, ledgerRequireReceiver: true, l1Kyc: 'NONE' } };
const VAULT = { ...USDM, controls: CONTROLS_E2E };

interface Mock {
  submitted: string[];
  frozen: Set<string>;
  /** Stored KYC entries by account: the verifier's latest seq and expiry. */
  /** The stored entry per account: KycAttestationV1.EntryV1 bytes (what the KYC view's proof value carries). */
  kyc: Map<string, { seq: number; expiresAtMs: number; claimsHash: string; entryHex: string }>;
  attestations: string[];
}

async function mockNode(page: Page): Promise<Mock> {
  const mock: Mock = { submitted: [], frozen: new Set([FROZEN]), kyc: new Map(), attestations: [] };
  const proof = (keyHex: string, valueHex: string | null) => ({ keyHex, valueHex, height: 9, proofPath: '' });
  await page.route('**/api/**', async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const body = request.postData() ? JSON.parse(request.postData()!) as Record<string, unknown> : {};
    const json = (data: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json',
      body: JSON.stringify(data) });
    const committed = { height: 9 + mock.submitted.length, stateRoot: '3c'.repeat(32) };
    if (path === '/api/v1/app-chain/chains') return json([{ chainId: CHAIN }]);
    if (path === `/api/v1/app-chain/chains/${CHAIN}/messages` && request.method() === 'POST'
      && body.topic === 'asset-payments.kyc') {
      mock.attestations.push(String(body.bodyHex));
      const statement = decodeAttestationBody(fromHex(attestationBodyOf(String(body.bodyHex))));
      const current = mock.kyc.get(statement.account);
      // The ledger keeps only a greater seq.
      if (!current || BigInt(current.seq) < statement.seq) {
        mock.kyc.set(statement.account, { seq: Number(statement.seq), expiresAtMs: Number(statement.expiresAtMs),
          claimsHash: statement.claimsHash, entryHex: toHex(encode([1, fromHex(statement.account),
            fromHex(statement.verifier), statement.seq, statement.issuedAtMs, statement.expiresAtMs,
            fromHex(statement.claimsHash)])) });
      }
      return json({ messageId: 'c1'.repeat(32) });
    }
    if (path === `/api/v1/app-chain/chains/${CHAIN}/messages` && request.method() === 'POST') {
      mock.submitted.push(String(body.bodyHex));
      const command = decodeCommand(fromHex(String(body.bodyHex)));
      if (command.body.action.type === 'FREEZE_ACCOUNT') mock.frozen.add(command.body.action.account);
      return json({ messageId: 'c0'.repeat(32) });
    }
    if (!path.startsWith(BASE)) return json({ error: 'NOT_FOUND', message: path }, 404);
    const route_ = path.slice(BASE.length);
    if (route_ === 'info') {
      return json({ ...INFO, committed, issuerMaxTtlMs: 86_400_000, vaults: [INFO.vaults[0], VAULT] });
    }
    if (route_ === 'refusal-codes') {
      return json({ refusals: { RECIPIENT_FROZEN: 'The node says: the recipient is frozen for this asset.' } });
    }
    if (route_ === `vaults/${V.vaultId}/frozen`) {
      return json({ committed, freezeEffective: true, nextBefore: null, scanned: 1, frozen: [...mock.frozen]
        .map((accountId, i) => ({ sequence: i, accountId, reasonHash: V.reasonHash, commandId: 'ab'.repeat(32),
          height: 4, proof: proof('aa', null) })) });
    }
    if (route_ === `vaults/${V.vaultId}/issuer-receipts`) {
      return json({ committed, nextBefore: null, receipts: mock.submitted.map((hex, i) => {
        const command = decodeCommand(fromHex(hex)).body;
        return { sequence: i, commandId: command.commandId, action: 0, reasonHash: V.reasonHash, outcome: 'ACCEPTED',
          reason: '', reasonText: null, height: committed.height, proof: proof('aa', null) };
      }).concat([{ sequence: 99, commandId: 'ef'.repeat(32), action: 2, reasonHash: V.reasonHash,
        outcome: 'REJECTED' as const, reason: 'RECIPIENT_FROZEN', reasonText: null, height: 5,
        proof: proof('aa', null) }] as never[]) });
    }
    if (route_ === `vaults/${V.vaultId}/controls`) {
      return json({ committed, vault: VAULT, declared: { ...CONTROLS_E2E }, controls: CONTROLS_E2E });
    }
    let match = /^accounts\/([0-9a-f]{56})\/controls$/.exec(route_);
    if (match) {
      return json({ accountId: match[1], committed, held: false, hold: null, assets: [{ vaultId: V.vaultId,
        ticker: 'USDM', frozen: mock.frozen.has(match[1]), freeze: null, issuerPaused: false,
        kycVerified: match[1] === OTHER ? mock.kyc.has(OTHER) : true,
        canSend: !mock.frozen.has(match[1]), canReceive: !mock.frozen.has(match[1]) }] });
    }
    match = /^kyc\/entries\/([0-9a-f]{56})\/([0-9a-f]{56})$/.exec(route_);
    if (match) {
      const stored = match[2] === W3.keyHash ? mock.kyc.get(match[1]) : undefined;
      if (!stored) return json({ error: 'KYC_ENTRY_NOT_FOUND', message: 'none' }, 404);
      return json({ accountId: match[1], verifier: match[2], committed, seq: stored.seq, issuedAtMs: 0,
        expiresAtMs: stored.expiresAtMs, claimsHash: stored.claimsHash, revoked: stored.expiresAtMs === 0,
        verifierKnown: true, verifierTrusted: true, trustedBy: [V.vaultId],
        proof: proof(kycKeyHex(match[1], match[2]), stored.entryHex) });
    }
    match = /^accounts\/([0-9a-f]{56})\/kyc$/.exec(route_);
    if (match) {
      const stored = mock.kyc.get(match[1]);
      return json({ accountId: match[1], committed, assets: [{ vaultId: V.vaultId, ticker: 'USDM', kycEnabled: true,
        requireSender: false, requireReceiver: true, verified: !!stored && stored.expiresAtMs > Date.now(),
        canSendByKyc: true, canReceiveByKyc: !!stored, attestations: [{ verifier: W3.keyHash,
          proof: proof('aa', stored?.entryHex ?? null), ...(stored ? { seq: stored.seq, issuedAtMs: 0, expiresAtMs: stored.expiresAtMs,
            revoked: stored.expiresAtMs === 0, validNow: stored.expiresAtMs > Date.now(),
            claimsHash: stored.claimsHash } : {}) }] }] });
    }
    if (route_ === 'kyc/verifiers') {
      // Two pages: the verifier is on the second (W4: the page follows nextBefore).
      return url.searchParams.get('before') === '7'
        ? json({ committed, nextBefore: null, verifiers: [{ sequence: 0, verifier: W3.keyHash, knownSinceHeight: 1,
          trustedBy: [V.vaultId], proof: proof('aa', '8101') }] })
        : json({ committed, nextBefore: 7, verifiers: [{ sequence: 8, verifier: 'ab'.repeat(28), knownSinceHeight: 1,
          trustedBy: [], proof: proof('aa', '8101') }] });
    }
    if (route_ === 'kyc/attestations/encode') {
      return json({ chainId: CHAIN, revocation: Number(body.expiresAtMs) === 0, bodyHex: toHex(encodeAttestationBody({
        domainId: V.domainId, account: String(body.account), verifier: String(body.verifier),
        seq: BigInt(Number(body.seq)), issuedAtMs: BigInt(Number(body.issuedAtMs)),
        expiresAtMs: BigInt(Number(body.expiresAtMs)), claimsHash: String(body.claimsHash) })) });
    }
    if (route_ === 'kyc/attestations/message') {
      const bytes = fromHex(String(body.bodyHex));
      try {
        const check = await checkSignature(String(body.coseSign1Hex), String(body.coseKeyHex), bytes, 0);
        if (check.keyHash !== decodeAttestationBody(bytes).verifier) throw new Error('not the verifier');
      } catch (error) {
        return json({ error: 'NOT_AUTHORIZED', message: (error as Error).message }, 422);
      }
      return json({ chainId: CHAIN, topic: 'asset-payments.kyc', revocation: false, bodyHex: toHex(encodeAttestation(
        bytes, fromHex(String(body.coseSign1Hex)), fromHex(String(body.coseKeyHex)))) });
    }
    match = /^accounts\/([0-9a-f]{56})$/.exec(route_);
    if (match) {
      return json({ accountId: match[1], committed, registered: true, balances: [{ vaultId: V.vaultId,
        available: '250000000', decimals: 6, ticker: 'USDM' }] });
    }
    if (route_ === 'forced-transfers') {
      return json({ committed, nextBefore: 0, scanned: 1, forcedTransfers: [{ sequence: 0, vaultId: V.vaultId,
        commandId: 'ab'.repeat(32), from: HOLDER, to: OTHER, amount: '25000000', reasonHash: V.reasonHash, height: 6,
        proof: proof('aa', null) }] });
    }
    match = /^issuer-receipts\/([0-9a-f]{64})\/([0-9a-f]{64})$/.exec(route_);
    if (match) {
      const [, vaultId, commandId] = match;
      const sent = mock.submitted.map((hex) => decodeCommand(fromHex(hex)).body)
        .find((entry) => entry.commandId === commandId);
      const key = issuerReceiptKeyHex(vaultId, commandId);
      if (!sent) return json({ vaultId, commandId, committed, found: false, proof: proof(key, null) });
      // IssuerReceiptV1: [1, vault_id, command_id, action, reason_hash / h'', outcome, reason, height].
      const value = toHex(encode([1, fromHex(vaultId), fromHex(commandId), 0, fromHex(V.reasonHash), 0, '',
        committed.height]));
      return json({ vaultId, commandId, committed, found: true, proof: proof(key, value),
        receipt: { action: 0, outcome: 'ACCEPTED', reason: '', height: committed.height } });
    }
    if (route_ === 'issuer-commands/encode') {
      const action = body.action as Record<string, unknown>;
      const parsed = { ...action, ...(action.amount ? { amount: BigInt(String(action.amount)) } : {}) } as IssuerAction;
      const bytes = encodeBody({ domainId: V.domainId, vaultId: String(body.vaultId), action: parsed,
        commandId: String(body.commandId), notAfterMs: BigInt(Number(body.notAfterMs)) });
      return json({ chainId: CHAIN, vaultId: body.vaultId, commandId: body.commandId, action, bodyHex: toHex(bytes) });
    }
    if (route_ === 'issuer-commands/message') {
      const bytes = fromHex(String(body.bodyHex));
      const decoded = decodeBody(bytes);
      const signatures = [];
      for (const entry of body.signatures as { coseSign1Hex: string; coseKeyHex: string }[]) {
        try {
          const check = await checkSignature(entry.coseSign1Hex, entry.coseKeyHex, bytes, 0);
          signatures.push({ keyHash: check.keyHash, ...entry });
        } catch (error) {
          return json({ error: 'NOT_AUTHORIZED', message: (error as Error).message }, 422);
        }
      }
      if (!thresholdProgress(decoded.action, CONTROLS_E2E, signatures.map((entry) => entry.keyHash)).met) {
        return json({ error: 'NOT_AUTHORIZED', message: 'below the threshold' }, 422);
      }
      return json({ chainId: CHAIN, topic: 'asset-payments.issuer', vaultId: decoded.vaultId,
        commandId: decoded.commandId, signers: signatures.map((entry) => entry.keyHash),
        notAfterMs: Number(decoded.notAfterMs), bodyHex: toHex(encodeCommand(bytes, signatures)) });
    }
    return json({ error: 'UNKNOWN_ROUTE', message: route_ }, 404);
  });
  return mock;
}

/** The body of a KycAttestationV1 message: its first seven elements, as the 7-element body. */
function attestationBodyOf(messageHex: string): string {
  const decoded = readAll(fromHex(messageHex));
  if (decoded.kind !== 'array') throw new Error('not an attestation');
  return toHex(encode(decoded.items.slice(0, 7).map((item) => (item.kind === 'uint' ? item.value
    : (item as { value: Uint8Array }).value))));
}

/** CIP-30 test wallets in the page: each signs with its fixed test seed, as the ledger tests' TestWallet does. */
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

/** A full-page screenshot for the README, from the top (the header is sticky), after transitions settle. */
async function shot(page: Page, name: string): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(250);
  await page.screenshot({ path: `${SHOTS}/${name}`, fullPage: true });
}

async function open(page: Page): Promise<Mock> {
  await page.addInitScript(installTestWallets, [{ ...W1, id: 'signerone', name: 'Signer One' },
    { ...W2, id: 'signertwo', name: 'Signer Two' }, { ...W3, id: 'verifier', name: 'Verifier Wallet' }]);
  const mock = await mockNode(page);
  await page.goto('/');
  await expect(page.getByTestId('chain-id')).toHaveText(CHAIN);
  return mock;
}

test('view a controlled vault: powers, admin and roles with their M-of-N, pause and forced transfers', async ({ page }) => {
  await open(page);
  await expect(page.getByTestId(`vault-${V.vaultId}`)).toContainText('admin 2-of-3');
  const card = page.getByTestId('controls-card');
  await expect(card.getByTestId('powers')).toContainText('Freeze accounts');
  await expect(card.getByTestId('powers')).toContainText('Force transfers');
  await expect(page.getByTestId('authority-admin').getByTestId('m-of-n')).toHaveText('2-of-3');
  await expect(page.getByTestId('authority-forcedTransfer').getByTestId('m-of-n')).toHaveText('2-of-2');
  await expect(page.getByTestId('authority-freezer')).toContainText('held by the admin');
  await expect(page.getByTestId('pause-status')).toContainText('Not paused');
  await expect(page.getByTestId('forced-0')).toContainText('25 USDM');
  await expect(page.getByTestId('forced-0').getByTestId('forced-from')).toHaveAttribute('data-bech32',
    accountIdBech32(HOLDER, 0));
  // The node's frozen list and receipts, with the node's own refusal words.
  await expect(page.getByTestId(`frozen-${FROZEN}`).getByTestId('frozen-account')).toHaveAttribute('data-hex', FROZEN);
  await expect(page.getByTestId(`listed-receipt-${'ef'.repeat(32)}`)).toContainText('Command refused: RECIPIENT_FROZEN');
  await expect(page.getByTestId(`listed-receipt-${'ef'.repeat(32)}`)).toContainText('The node says');
  await expect(page.getByTestId('kyc-l1')).toContainText('none');
  await page.getByTestId('check-account').fill(accountIdBech32(FROZEN, 0));
  await expect(page.getByTestId('account-check').getByTestId('status-frozen')).toBeVisible();
  await shot(page, '01-vault.png');
});

test('a 2-of-3 freeze: sign in this browser, add a co-signer\'s signature from another machine, submit, receipt',
  async ({ page }) => {
    const mock = await open(page);
    await page.getByTestId('page-command').click();
    await page.getByTestId('tab-freeze').click();
    await page.getByTestId('account').fill(accountIdBech32(HOLDER, 0));
    await expect(page.getByTestId('account-account')).toHaveAttribute('data-hex', HOLDER);
    await page.getByTestId('reason-text').fill('Court order 2026/117');
    await expect(page.getByTestId('reason-hash')).toHaveText(/^[0-9a-f]{64}$/);
    await page.getByTestId('share-reason').check();
    await shot(page, '02-compose.png');
    await page.getByTestId('compose-go').click();

    // Exactly what is signed, decoded from the body bytes.
    const facts = page.getByTestId('command-facts');
    await expect(facts.getByTestId('fact-action')).toHaveText('Freeze account');
    await expect(facts.getByTestId('fact-account')).toHaveAttribute('data-bech32', accountIdBech32(HOLDER, 0));
    await expect(facts.getByTestId('fact-domain')).toHaveText('this chain');
    await expect(facts).toContainText('Court order 2026/117');
    await expect(page.getByTestId('threshold-status')).toHaveAttribute('data-met', 'false');

    // Signer one signs here with their wallet.
    await page.getByTestId('connect-wallet').click();
    await page.getByTestId('wallet-signerone').click();
    await expect(page.getByTestId('wallet-connected')).toContainText('Signer One: 1 of its keys');
    await page.getByTestId(`sign-${W1.keyHash}`).click();
    await expect(page.getByTestId(`key-${W1.keyHash}`)).toHaveAttribute('data-signed', 'true');
    await expect(page.getByTestId('authority-count')).toHaveText('1 of 2 needed');
    await expect(page.getByTestId('submit')).toBeDisabled();

    // The request goes to signer three on another machine, who signs it there and sends their copy back.
    const exported = parseRequest(await page.getByTestId('export-text').inputValue());
    expect(exported.reasonText).toBe('Court order 2026/117');
    expect(exported.signatures.map((entry) => entry.keyHash)).toEqual([W1.keyHash]);
    const theirs = await signDataWith(W3, fromHex(exported.bodyHex));
    const back = JSON.stringify({ ...exported, signatures: [{ keyHash: W3.keyHash, coseSign1Hex: theirs.signature,
      coseKeyHex: theirs.key, label: 'signer three' }] });
    await page.getByTestId('import-merge').getByTestId('import-text').fill(back);
    await page.getByTestId('import-merge').getByTestId('import-go').click();
    await expect(page.getByTestId('import-result')).toContainText('Added 1 signature');
    await expect(page.getByTestId('threshold-status')).toHaveAttribute('data-met', 'true');
    await shot(page, '03-threshold-met.png');

    // Validity defaults to an hour within the 24 h issuer window the node reports (issuerMaxTtlMs).
    const expiry = Number((await page.getByTestId('fact-expiry').textContent())?.match(/in (\d+)m/)?.[1] ?? 0);
    expect(expiry).toBeGreaterThanOrEqual(58);
    await page.getByTestId('submit').click();
    await expect(page.getByTestId('submitted').getByTestId('receipt-outcome')).toContainText('Command applied at height');
    expect(mock.submitted).toHaveLength(1);
    const command = decodeCommand(fromHex(mock.submitted[0]));
    expect(command.body.action).toEqual({ type: 'FREEZE_ACCOUNT', account: HOLDER, reasonHash: expect.any(String) });
    expect(command.signatures.map((entry) => entry.keyHash).sort()).toEqual([W1.keyHash, W3.keyHash].sort());
    await shot(page, '04-receipt.png');
  });

test('a co-signer opens a request, sees what it signs and adds their signature', async ({ page }) => {
  await open(page);
  const body = encodeBody({ domainId: V.domainId, vaultId: V.vaultId, commandId: 'cd'.repeat(32),
    notAfterMs: BigInt(Date.now() + 300_000), action: { type: 'PAUSE_TRANSFERS', paused: true,
      reasonHash: V.reasonHash } });
  const request = { format: 'yano-x/issuer-signing-request', version: 1, chainId: CHAIN, domainId: V.domainId,
    addressNetworkId: 0, vaultId: V.vaultId, commandId: 'cd'.repeat(32), notAfterMs: Number(decodeBody(body).notAfterMs),
    bodyHex: toHex(body), signatures: [] };
  await page.getByTestId('page-command').click();
  await page.getByTestId('import-open').getByTestId('import-text').fill(JSON.stringify(request));
  await page.getByTestId('import-open').getByTestId('import-go').click();
  await expect(page.getByTestId('fact-action')).toHaveText('Pause transfers');
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-signertwo').click();
  await page.getByTestId(`sign-${W2.keyHash}`).click();
  await expect(page.getByTestId(`key-${W2.keyHash}`)).toHaveAttribute('data-signed', 'true');
  const copy = parseRequest(await page.getByTestId('export-text').inputValue());
  expect(copy.signatures.map((entry) => entry.keyHash)).toEqual([W2.keyHash]);
});

test('a forced transfer warns, shows the destination\'s status and blocks a frozen destination', async ({ page }) => {
  await open(page);
  await page.getByTestId('page-command').click();
  await page.getByTestId('tab-forced').click();
  await expect(page.getByTestId('forced-warning')).toContainText('without the holder\'s signature');
  await page.getByTestId('forced-from').fill(accountIdBech32(HOLDER, 0));
  await page.getByTestId('forced-to').fill(accountIdBech32(FROZEN, 0));
  await page.getByTestId('forced-amount').fill('10');
  await expect(page.getByTestId('compose').getByTestId('status-frozen')).toBeVisible();
  await expect(page.getByTestId('compose-refusal')).toContainText('RECIPIENT_FROZEN');
  await expect(page.getByTestId('compose-go')).toBeDisabled();
  await shot(page, '05-forced-transfer-blocked.png');
  // OTHER holds no KYC attestation, which a forced transfer's destination needs on a KYC asset (D5).
  await page.getByTestId('forced-to').fill(accountIdBech32(OTHER, 0));
  await expect(page.getByTestId('compose-refusal')).toContainText('RECIPIENT_KYC_REQUIRED');
  await page.getByTestId('forced-to').fill(accountIdBech32(VERIFIED, 0));
  await expect(page.getByTestId('compose-refusal')).toHaveCount(0);
  await page.getByTestId('compose-go').click();
  await expect(page.getByTestId('fact-amount')).toContainText('10 USDM');
  await expect(page.getByTestId('fact-amount')).toContainText('10000000 base units');
  await expect(page.getByTestId('fact-to')).toHaveAttribute('data-hex', VERIFIED);
  // Forced transfers need the 2-of-2 role holder or the 2-of-3 admin.
  await expect(page.getByTestId('path-0')).toContainText('Role holder (2-of-2)');
  await expect(page.getByTestId('path-1')).toContainText('Issuer admin (2-of-3)');
});

test('a rotation needs both admins', async ({ page }) => {
  await open(page);
  await page.getByTestId('page-command').click();
  await page.getByTestId('tab-rotate').click();
  await page.getByTestId('admin-threshold').fill('1');
  await page.getByTestId('admin-keys').fill(`${W1.keyHash}\n${'44'.repeat(28)}`);
  await expect(page.getByTestId('compose-problem')).toContainText('THRESHOLD_TOO_LOW');
  await page.getByTestId('admin-threshold').fill('2');
  await page.getByTestId('compose-go').click();
  await expect(page.getByTestId('path-0')).toContainText('Current admin and new admin');
  await expect(page.getByTestId('path-0').getByTestId('authority-count')).toHaveCount(2);
});

test('the KYC policy and the known verifiers are shown; a policy is composed with its two flags', async ({ page }) => {
  await open(page);
  await expect(page.getByTestId('kyc-policy')).toContainText('to receive: required');
  await expect(page.getByTestId('kyc-policy-verifier')).toHaveText(W3.keyHash);
  await page.getByTestId('known-verifiers').getByRole('button', { name: 'Older' }).click();
  await expect(page.getByTestId(`verifier-${W3.keyHash}`).getByTestId('verifier-trust')).toHaveText('trusted by USDM');
  await page.getByTestId('page-command').click();
  await page.getByTestId('tab-kyc').click();
  await page.getByTestId('kyc-require-sender').check();
  await page.getByTestId('kyc-verifiers').fill(`${W3.keyHash}\n${W2.keyHash}`);
  await page.getByTestId('compose-go').click();
  await expect(page.getByTestId('fact-action')).toHaveText('Set KYC policy');
  await expect(page.getByTestId('path-0')).toContainText('Issuer admin (2-of-3)');
});

test('a verifier attests an account: the record is hashed locally, signed, checked and submitted', async ({ page }) => {
  const mock = await open(page);
  await page.getByTestId('page-verifier').click();
  await page.getByTestId('verifier-connect').click();
  await page.getByTestId('wallet-verifier').click();
  await expect(page.getByTestId('verifier-status')).toContainText('known verifier');
  await page.getByTestId('verifier-account').fill(accountIdBech32(OTHER, 0));
  await expect(page.getByTestId('verifier-stored')).toContainText('Nothing stored');
  await page.getByTestId('verifier-notes').fill('Passport 123 checked by case officer 7');
  await expect(page.getByTestId('claims-hash')).toHaveText(/^[0-9a-f]{64}$/);
  await expect(page.getByTestId('claims')).toContainText('No personal data goes on the ledger');
  await page.getByTestId('verifier-encode').click();
  await expect(page.getByTestId('attestation-facts')).toContainText('Attestation');
  await shot(page, '06-verifier.png');
  // W2: changing a signed field drops the reviewed body; encoding again brings it back.
  await page.getByTestId('verifier-notes').fill('Passport 123 checked by case officer 7.');
  await expect(page.getByTestId('attestation-review')).toHaveCount(0);
  await page.getByTestId('verifier-notes').fill('Passport 123 checked by case officer 7');
  await page.getByTestId('verifier-encode').click();
  await page.getByTestId('verifier-sign').click();
  await page.getByTestId('verifier-submit').click();
  await expect(page.getByTestId('verifier-submitted')).toHaveAttribute('data-state', 'recorded');
  await expect(page.getByTestId('verifier-submitted')).toContainText('Recorded as signed: seq 1');
  expect(mock.attestations).toHaveLength(1);
  const attestationHash = await page.getByTestId('claims-hash').textContent();

  // U9: a revocation in the same page session gets its own review, signature, submission and status.
  await expect(page.getByTestId('verifier-stored')).toContainText('seq 1');
  await page.getByTestId('kind-revoke').check();
  await page.getByTestId('verifier-notes').fill('Revoked: document expired');
  await page.getByTestId('verifier-encode').click();
  await expect(page.getByTestId('verifier-submitted')).toHaveCount(0);
  await expect(page.getByTestId('attestation-facts')).toContainText('Revocation');
  await expect(page.getByTestId('attestation-facts')).toContainText('revoked (0)');
  await page.getByTestId('verifier-sign').click();
  await page.getByTestId('verifier-submit').click();
  await expect(page.getByTestId('verifier-submitted')).toContainText('Revocation seq 2');
  await expect(page.getByTestId('verifier-submitted')).toHaveAttribute('data-state', 'recorded');
  expect(mock.attestations).toHaveLength(2);
  expect(mock.kyc.get(OTHER)?.expiresAtMs).toBe(0);
  expect(mock.kyc.get(OTHER)?.claimsHash).not.toBe(attestationHash);
  // The free text never left the browser: only its hash is in what was submitted.
  expect(mock.attestations[0]).not.toContain(toHex(new TextEncoder().encode('Passport')));
  expect(mock.attestations[1]).not.toContain(toHex(new TextEncoder().encode('Revoked')));
});
