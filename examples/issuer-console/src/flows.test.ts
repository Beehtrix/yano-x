import { describe, expect, it, vi } from 'vitest';
import {
  accountStatus, assembleAndSubmit, compose, composeAttestation, composeProblem, forcedTransferProblem, resolveAccount,
  submitAttestation, validityBounds
} from './flows';
import { ApiError, type KnownVerifiersPage, type KycEntryView } from './lib/api';
import { errorMessage } from './lib/errors';
import { fromHex, toHex } from './lib/hex';
import { accountIdBech32 } from './lib/ids';
import { decodeBody, encodeBody, encodeCommand, ISSUER_TOPIC, type IssuerAction } from './lib/issuer';
import { issuerReceiptKeyHex, receiptState } from './lib/receipt';
import { claimsHash, confirmation, decodeAttestationBody, decodeStoredEntry, encodeAttestation, KYC_TOPIC,
  kycKeyHex } from './lib/kyc';
import { encode } from './lib/cbor';
import { findVerifier, readEntry } from './components/Verifier';
import { addSignatures, thresholdProgress } from './lib/signing';
import { CONTROLS, INFO, USDM, W1, W2 } from './test/fixtures';
import { signDataWith } from './test/testWallet';
import { V } from './test/vectors';

const A = '11'.repeat(28);
const freeze: IssuerAction = { type: 'FREEZE_ACCOUNT', account: A, reasonHash: V.reasonHash };

/** A node whose encoder agrees with the console unless told otherwise. */
function node(wrong?: 'encode' | 'assemble') {
  return {
    encode: vi.fn(async (request: { vaultId: string; commandId: string; notAfterMs: string }) => {
      const action = freeze;
      const hex = toHex(encodeBody({ domainId: V.domainId, vaultId: request.vaultId, action,
        commandId: request.commandId, notAfterMs: BigInt(request.notAfterMs) }));
      return { vaultId: request.vaultId, commandId: request.commandId, action: {},
        bodyHex: wrong === 'encode' ? hex.slice(0, -2) + '00' : hex };
    }),
    assemble: vi.fn(async (request: { bodyHex: string; signatures: { coseSign1Hex: string; coseKeyHex: string }[] }) => {
      const keys = [W1.keyHash, W2.keyHash];
      const message = toHex(encodeCommand(fromHex(request.bodyHex), request.signatures.map((entry, i) =>
        ({ keyHash: keys[i], ...entry }))));
      return { topic: ISSUER_TOPIC, bodyHex: wrong === 'assemble' ? message + '00' : message, vaultId: V.vaultId,
        commandId: decodeBody(fromHex(request.bodyHex)).commandId, signers: keys, notAfterMs: 0 };
    }),
    submit: vi.fn(async () => ({ messageId: 'ab'.repeat(32) })),
  };
}

describe('composing a command', () => {
  it('encodes here, cross-checks the node, and binds a fresh command id and an expiry within the TTL', async () => {
    const api = node();
    const request = await compose(api, INFO, { vault: USDM, action: freeze, validityMs: 300_000,
      reasonText: 'case 42', shareReason: false }, 1_000_000);
    const body = decodeBody(fromHex(request.bodyHex));
    expect(body).toMatchObject({ domainId: V.domainId, vaultId: V.vaultId, notAfterMs: 1_300_000n, action: freeze });
    expect(request.commandId).toMatch(/^[0-9a-f]{64}$/);
    expect(api.encode.mock.calls[0][0]).toMatchObject({ commandId: request.commandId, notAfterMs: '1300000' });
    expect(request.reasonText).toBeUndefined();
    const again = await compose(api, INFO, { vault: USDM, action: freeze, validityMs: 300_000 });
    expect(again.commandId).not.toBe(request.commandId);
  });

  it('derives the validity bounds from the issuer TTL when the node reports it, else the intents\' TTL', () => {
    expect(validityBounds(INFO)).toEqual({ minMs: 60_000, maxMs: 570_000, defaultMs: 570_000 });
    expect(validityBounds({ ...INFO, issuerMaxTtlMs: 86_400_000 })).toEqual({ minMs: 60_000, maxMs: 86_370_000,
      defaultMs: 3_600_000 });
    expect(validityBounds({ ...INFO, maxIntentTtlMs: 40_000 })).toEqual({ minMs: 36_000, maxMs: 36_000,
      defaultMs: 36_000 });
  });

  it('surfaces the encoder\'s OUT_OF_RANGE (422) and malformed-number (400) answers in plain words', async () => {
    const answer = (status: number, code: string) => ({ encode: async () => {
      throw new ApiError(status, code, 'notAfterMs is 0..2^63-1');
    } });
    const out = await compose(answer(422, 'OUT_OF_RANGE'), INFO, { vault: USDM, action: freeze, validityMs: 300_000 })
      .then(() => null, (error: unknown) => error);
    expect(errorMessage(out)).toMatch(/^A value is larger than the ledger stores.*\(OUT_OF_RANGE: /);
    const bad = await compose(answer(400, 'INVALID_NOTAFTERMS'), INFO, { vault: USDM, action: freeze,
      validityMs: 300_000 }).then(() => null, (error: unknown) => error);
    expect(errorMessage(bad)).toMatch(/malformed value.*\(INVALID_NOTAFTERMS: /);
  });

  it('refuses to sign what the node encodes differently, or a validity beyond the TTL', async () => {
    await expect(compose(node('encode'), INFO, { vault: USDM, action: freeze, validityMs: 300_000 }))
      .rejects.toThrow(/encodes this command differently/);
    await expect(compose(node(), INFO, { vault: USDM, action: freeze, validityMs: 600_000 }))
      .rejects.toThrow(/validity/);

  });

  it('refuses, before signing, what the ledger would refuse for certain', () => {
    const relaxed = { ...USDM, controls: { ...CONTROLS, powers: ['FREEZE'] } };
    expect(composeProblem(INFO, relaxed, { type: 'PAUSE_TRANSFERS', paused: true, reasonHash: V.reasonHash }))
      .toMatch(/ISSUER_POWER_ABSENT/);
    expect(composeProblem(INFO, relaxed, { type: 'SET_ROLE', role: 'PAUSER', holder: null }))
      .toMatch(/ISSUER_POWER_ABSENT/);
    expect(composeProblem(INFO, USDM, { type: 'ROTATE_ADMIN', newAdmin: { threshold: 1, keys: [A] } }))
      .toMatch(/THRESHOLD_TOO_LOW/);
    expect(composeProblem(INFO, USDM, { type: 'SET_ROLE', role: 'FORCED_TRANSFER', holder: { threshold: 1,
      keys: [A] } })).toMatch(/THRESHOLD_TOO_LOW/);
    expect(composeProblem(INFO, relaxed, { type: 'ROTATE_ADMIN', newAdmin: { threshold: 1, keys: [A] } })).toBeNull();
    expect(composeProblem({ ...INFO, exitMode: { frozen: true } }, USDM, freeze)).toMatch(/EXIT_MODE/);
    expect(composeProblem(INFO, { ...USDM, controls: undefined }, freeze)).toMatch(/NO_CONTROLS/);
    expect(composeProblem(INFO, USDM, { type: 'FORCED_TRANSFER', from: A, to: A, amount: 1n,
      reasonHash: V.reasonHash })).toMatch(/SELF_TRANSFER/);
    expect(composeProblem(INFO, USDM, { type: 'FORCED_TRANSFER', from: A, to: '22'.repeat(28), amount: 0n,
      reasonHash: V.reasonHash })).toMatch(/BAD_AMOUNT/);
    const kyc = { ...USDM, controls: { ...CONTROLS, powers: [...CONTROLS.powers, 'KYC'] } };
    expect(composeProblem(INFO, kyc, { type: 'SET_KYC_POLICY', policy: { requireSender: true, requireReceiver: false,
      verifiers: [A] } })).toBeNull();
    expect(composeProblem(INFO, USDM, { type: 'SET_KYC_POLICY', policy: { requireSender: true,
      requireReceiver: false, verifiers: [] } })).toMatch(/ISSUER_POWER_ABSENT/);
  });
});

describe('assembling and submitting', () => {
  async function ready() {
    const api = node();
    let request = await compose(api, INFO, { vault: USDM, action: freeze, validityMs: 300_000 });
    const body = fromHex(request.bodyHex);
    const entries = await Promise.all([W1, W2].map(async (key) => {
      const result = await signDataWith(key, body);
      return { keyHash: key.keyHash, coseSign1Hex: result.signature, coseKeyHex: result.key };
    }));
    request = (await addSignatures(request, entries, 0)).request;
    return { api, request, progress: thresholdProgress(freeze, CONTROLS, [W1.keyHash, W2.keyHash]) };
  }

  it('submits the message the node assembled when it equals the local assembly', async () => {
    const { api, request, progress } = await ready();
    const submitted = await assembleAndSubmit(api, request, progress);
    expect(api.submit).toHaveBeenCalledWith(ISSUER_TOPIC, submitted.messageHex);
    expect(submitted.messageId).toBe('ab'.repeat(32));
  });

  it('refuses a differing assembly, a missing threshold and an expired command', async () => {
    const { request, progress } = await ready();
    const wrong = node('assemble');
    await expect(assembleAndSubmit(wrong, request, progress)).rejects.toThrow(/different message/);
    expect(wrong.submit).not.toHaveBeenCalled();
    await expect(assembleAndSubmit(node(), request, thresholdProgress(freeze, CONTROLS, [W1.keyHash])))
      .rejects.toThrow(/threshold/);
    await expect(assembleAndSubmit(node(), request, progress, request.notAfterMs + 1)).rejects.toThrow(/expired/);
  });
});

describe('the receipt and the accounts', () => {
  const view = (valueHex: string | null, key = issuerReceiptKeyHex(V.vaultId, V.commandId)) => ({ vaultId: V.vaultId,
    commandId: V.commandId, committed: { height: 9, stateRoot: '' }, found: !!valueHex,
    proof: { keyHex: key, valueHex, height: 9, proofPath: '' } });

  it('reads the outcome from the proven issuer receipt, and no receipt as final only after expiry', () => {
    expect(receiptState(view(V.issuerReceipt), V.vaultId, V.commandId, 0, 0))
      .toEqual({ state: 'rejected', code: 'RECIPIENT_FROZEN', height: 43 });
    expect(receiptState(view(V.issuerReceiptAccepted), V.vaultId, V.commandId, 0, 0))
      .toEqual({ state: 'accepted', height: 44 });
    expect(receiptState(view(null), V.vaultId, V.commandId, 1_000, 1_000).state).toBe('pending');
    expect(receiptState(view(null), V.vaultId, V.commandId, 1_000, 40_000).state).toBe('none');
    expect(receiptState(view(V.issuerReceipt, 'aa'), V.vaultId, V.commandId, 0, 0).state).toBe('inconsistent');
  });

  it('resolves an account id or an address, and pre-checks a forced transfer\'s accounts', () => {
    expect(resolveAccount(accountIdBech32(A, 0), 0)).toEqual({ accountId: A });
    expect(resolveAccount(A, 0)).toEqual({ accountId: A });
    expect(() => resolveAccount(accountIdBech32(A, 1), 0)).toThrow(/mainnet/);
    const controls = (flags: { held?: boolean; frozen?: boolean; kyc?: boolean | null } = {}) => ({ accountId: A,
      committed: INFO.committed, held: !!flags.held, hold: null, assets: [{ vaultId: V.vaultId, ticker: 'USDM',
        frozen: !!flags.frozen, freeze: null, issuerPaused: false, kycVerified: flags.kyc ?? null, canSend: true,
        canReceive: true }] });
    const account = (available: string, registered = true) => ({ accountId: A, committed: INFO.committed, registered,
      balances: available ? [{ vaultId: V.vaultId, available, decimals: 6, ticker: 'USDM' }] : [] });
    // V6: nothing is derived until both reads are in.
    expect(accountStatus(V.vaultId, account('100'), undefined)).toBeNull();
    expect(accountStatus(V.vaultId, undefined, controls())).toBeNull();
    const from = accountStatus(V.vaultId, account('100'), controls())!;
    const to = (flags: { held?: boolean; frozen?: boolean; kyc?: boolean | null } = {}, registered = true,
                available = '') => accountStatus(V.vaultId, account(available, registered), controls(flags))!;
    expect(forcedTransferProblem(50n, from, to())).toBeNull();
    expect(forcedTransferProblem(0n, from, to())).toBe('BAD_AMOUNT');
    expect(forcedTransferProblem(101n, from, to())).toBe('INSUFFICIENT_BALANCE');
    expect(forcedTransferProblem(1n, from, to({ frozen: true }))).toBe('RECIPIENT_FROZEN');
    expect(forcedTransferProblem(1n, from, to({ held: true }))).toBe('RECIPIENT_HELD');
    expect(forcedTransferProblem(1n, from, to({ kyc: false }))).toBe('RECIPIENT_KYC_REQUIRED');
    expect(forcedTransferProblem(1n, from, to({ kyc: true }))).toBeNull();
    expect(forcedTransferProblem(1n, from, to({}, false))).toBe('UNKNOWN_RECIPIENT');
    expect(forcedTransferProblem(1n, from, to({}, true, ((1n << 64n) - 1n).toString()))).toBe('BALANCE_OVERFLOW');
  });
});

describe('KYC attestations (ADR-066 D6a), byte for byte as KycAttestationV1', () => {
  const W3 = V.wallets[2];
  const body = decodeAttestationBody(fromHex(V.kyc.body));

  it('encodes the body and assembles the message the Java vectors pin, signed by the verifier', async () => {
    expect(body).toMatchObject({ domainId: V.domainId, account: '11'.repeat(28), verifier: W3.keyHash, seq: 7n });
    const api = { encodeAttestation: vi.fn(async () => ({ bodyHex: V.kyc.body, revocation: false })) };
    expect(toHex(await composeAttestation(api, body))).toBe(V.kyc.body);
    const signed = await signDataWith(W3, fromHex(V.kyc.body));
    expect(signed.signature).toBe(V.kyc.signature.coseSign1);
    expect(toHex(encodeAttestation(fromHex(V.kyc.body), fromHex(signed.signature), fromHex(signed.key))))
      .toBe(V.kyc.message);
    expect(decodeAttestationBody(fromHex(V.kyc.revocationBody)).expiresAtMs).toBe(0n);
  });

  it('refuses another encoding, another signer and a differing assembly; submits on asset-payments.kyc', async () => {
    await expect(composeAttestation({ encodeAttestation: async () => ({ bodyHex: V.kyc.revocationBody,
      revocation: true }) }, body)).rejects.toThrow(/differently/);
    const wrongSigner = await signDataWith(V.wallets[0], fromHex(V.kyc.body));
    const api = { assembleAttestation: vi.fn(async () => ({ topic: KYC_TOPIC, bodyHex: V.kyc.message,
      revocation: false })), submit: vi.fn(async () => ({ messageId: 'cd'.repeat(32) })) };
    await expect(submitAttestation(api, fromHex(V.kyc.body), { coseSign1Hex: wrongSigner.signature,
      coseKeyHex: wrongSigner.key }, 0)).rejects.toThrow(/not signed by its verifier/);
    const mine = await signDataWith(W3, fromHex(V.kyc.body));
    const submitted = await submitAttestation(api, fromHex(V.kyc.body), { coseSign1Hex: mine.signature,
      coseKeyHex: mine.key }, 0);
    expect(api.submit).toHaveBeenCalledWith(KYC_TOPIC, V.kyc.message);
    expect(submitted.messageHex).toBe(V.kyc.message);
    const differing = { ...api, assembleAttestation: async () => ({ topic: KYC_TOPIC, bodyHex: V.kyc.message + '00',
      revocation: false }) };
    await expect(submitAttestation(differing, fromHex(V.kyc.body), { coseSign1Hex: mine.signature,
      coseKeyHex: mine.key }, 0)).rejects.toThrow(/different message/);
  });

  it('hashes the verifier\'s record locally: only the hash is in the body', () => {
    expect(claimsHash('')).toBe('0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8');
    expect(claimsHash(new TextEncoder().encode('passport checked'))).toBe(claimsHash('passport checked'));
  });
});

describe('the verifier page\'s reads (U9, W1, W3, W4)', () => {
  const W3 = V.wallets[2];
  const entryHex = (seq: bigint, expires: bigint, claims = 'c1'.repeat(32)) => toHex(encode([1,
    fromHex('11'.repeat(28)), fromHex(W3.keyHash), seq, 1_764_000_000_000n, expires, fromHex(claims)]));
  const statement = decodeAttestationBody(fromHex(V.kyc.body));

  it('finds the selected verifier past the first page, and tells absent from unreadable', async () => {
    const pages = [{ verifiers: [{ verifier: 'aa'.repeat(28), knownSinceHeight: 1, trustedBy: [] }], nextBefore: 5 },
      { verifiers: [{ verifier: W3.keyHash, knownSinceHeight: 2, trustedBy: ['v'] }], nextBefore: null }];
    const api = { kycVerifiers: vi.fn(async (before = 0): Promise<KnownVerifiersPage> => pages[before === 0 ? 0 : 1]) };
    expect((await findVerifier(api, W3.keyHash))?.knownSinceHeight).toBe(2);
    expect(api.kycVerifiers).toHaveBeenCalledWith(5);
    expect(await findVerifier(api, 'bb'.repeat(28))).toBeNull();
    await expect(findVerifier({ kycVerifiers: async () => { throw new Error('down'); } }, W3.keyHash))
      .rejects.toThrow('down');
    // W4: the cursor is followed to its end, however many pages (here 100).
    const many = { kycVerifiers: vi.fn(async (before = 0): Promise<KnownVerifiersPage> => {
      const page = before === 0 ? 100 : before;
      return page === 1 ? { verifiers: [{ verifier: W3.keyHash, knownSinceHeight: 9, trustedBy: [] }], nextBefore: null }
        : { verifiers: [{ verifier: 'aa'.repeat(28), knownSinceHeight: 1, trustedBy: [] }], nextBefore: page - 1 };
    }) };
    expect((await findVerifier(many, W3.keyHash))?.knownSinceHeight).toBe(9);
    expect(many.kycVerifiers).toHaveBeenCalledTimes(100);
    const stuck = { kycVerifiers: async (): Promise<KnownVerifiersPage> => ({ verifiers: [], nextBefore: 5 }) };
    await expect(findVerifier(stuck, W3.keyHash)).rejects.toThrow(/does not advance/);
  });

  it('reads one pair\'s entry from kyc/entries: bigint seq, 404 as nothing stored, other failures as failed reads',
    async () => {
      const big = (1n << 60n) + 1n;
      const view = (seq: bigint, key = kycKeyHex('11'.repeat(28), W3.keyHash)) => ({ accountId: '11'.repeat(28),
        verifier: W3.keyHash, committed: { height: 3, stateRoot: '' }, seq: Number(seq), issuedAtMs: 0, expiresAtMs: 5,
        claimsHash: 'c1'.repeat(32), revoked: false, verifierKnown: true, verifierTrusted: false, trustedBy: [],
        proof: { keyHex: key, valueHex: entryHex(seq, 5n), height: 3, proofPath: '' } });
      const read = (answer: () => Promise<KycEntryView>) => readEntry({ kycEntry: answer }, '11'.repeat(28), W3.keyHash);
      const found = await read(async () => view(big));
      // Served whether or not an asset trusts the verifier now; seq exact past 2^53.
      expect(found.entry!.seq).toBe(big);
      expect(found.entry!.seq + 1n).toBe(big + 1n);
      expect(found.view!.verifierTrusted).toBe(false);
      expect(await read(async () => { throw new ApiError(404, 'KYC_ENTRY_NOT_FOUND', 'none'); }))
        .toEqual({ entry: null, view: null });
      // A 404 for another reason (an older node without the route) is a failed read, never "nothing stored".
      await expect(read(async () => { throw new ApiError(404, 'UNKNOWN_ROUTE', 'no route'); })).rejects.toThrow();
      await expect(read(async () => { throw new Error('down'); })).rejects.toThrow('down');
      await expect(read(async () => view(1n, kycKeyHex('22'.repeat(28), W3.keyHash)))).rejects.toThrow(/another pair/);
    });

  it('confirms only the statement as signed; a different or later one supersedes it', () => {
    const exact = decodeStoredEntry(toHex(encode([1, fromHex(statement.account), fromHex(statement.verifier),
      statement.seq, statement.issuedAtMs, statement.expiresAtMs, fromHex(statement.claimsHash)])));
    expect(confirmation(statement, exact)).toEqual({ state: 'recorded' });
    expect(confirmation(statement, null)).toEqual({ state: 'waiting', storedSeq: null });
    expect(confirmation(statement, { ...exact, seq: statement.seq - 1n })).toMatchObject({ state: 'waiting' });
    expect(confirmation(statement, { ...exact, seq: statement.seq + 1n })).toMatchObject({ state: 'superseded',
      text: expect.stringMatching(/later statement/) });
    expect(confirmation(statement, { ...exact, claimsHash: '00'.repeat(32) })).toMatchObject({ state: 'superseded',
      text: expect.stringMatching(/different statement/) });
  });

  it('declares a missing receipt final only from the committed block time (W12)', () => {
    const view = { vaultId: V.vaultId, commandId: V.commandId, committed: { height: 9, stateRoot: '' }, found: false,
      proof: { keyHex: issuerReceiptKeyHex(V.vaultId, V.commandId), valueHex: null, height: 9, proofPath: '' } };
    expect(receiptState(view, V.vaultId, V.commandId, 1_000, null)).toMatchObject({ state: 'pending',
      text: 'No receipt at height 9 yet.' });
    expect(receiptState(view, V.vaultId, V.commandId, 1_000, 1_000).state).toBe('pending');
    expect(receiptState(view, V.vaultId, V.commandId, 1_000, 1_001).state).toBe('none');
  });
});
