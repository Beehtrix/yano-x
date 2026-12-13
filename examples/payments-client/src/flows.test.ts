import { describe, expect, it, vi } from 'vitest';
import {
  builtNotes, builtOutcome, checkVerdict, chooseAccount, claimDeposit, deposit, findDeposit, readDeposit,
  releaseDeposit, runIntent,
  readReceipt, scopesOf, transfer, unlistedTarget, withdraw, type FlowContext
} from './flows';
import { ControlsRefusal, statusRefusal, transferRefusal, withdrawalRefusal } from './lib/controls';
import { ISSUER_VECTORS } from './test/issuerVectors';
import { describeCode, errorMessage } from './lib/errors';
import { RECEIPT_VECTORS as RV } from './test/receiptVectors';
import { depositQuery, EXPIRY_GRACE_MS, intentState, receiptQuery } from './state';
import { ApiError, type AccountControlsView, type AccountKycView, type AssetControlStatus, type AssetInstructions, type DepositLookup,
  type PaymentsApi } from './lib/api';
import { bech32Encode } from './lib/bech32';
import { accountIdBech32 } from './lib/ids';
import type { ClientConfig } from './lib/config';
import { fromHex, toHex } from './lib/hex';
import { depositId, laneId } from './lib/lanes';
import { bodyFromJson, credentialFromAddress, encodeEnvelope, intentId, sessionMessage, type Action } from './lib/intents';
import { generateSessionKey, type StoredSession } from './lib/session';
import type { ConnectedWallet } from './lib/wallet';
import {
  ACCOUNT, ADA, HELD_NEWT, HELD_UNLISTED, INFO, NEWT, NEWT_LANE_ID, OPEN_ADDRESS, OPEN_DOMAIN_ID, OPEN_INFO,
  OPEN_VAULT_ID, USDM
} from './test/fixtures';

const RECIPIENT = 'ab'.repeat(28);
const proofRef = { keyHex: 'aa', valueHex: null, height: 7, proofPath: '' };
/** USDM's entry in an account's controls view (ADR-066 D9). */
function usdmControls(flags: Partial<AssetControlStatus>): AssetControlStatus {
  return { vaultId: USDM.vaultId, asset: USDM.asset, ticker: 'USDM', decimals: 6, status: 'ACTIVE', frozen: false,
    freeze: null, issuerPaused: false, canSend: true, canReceive: true, freezeProof: proofRef, ...flags };
}
const OTHER_KEY = '0e'.repeat(28);
/** An enterprise address of another key: its account is the recipient's in these tests. */
const OTHER_ADDRESS = bech32Encode('addr_test', fromHex(`60${OTHER_KEY}`));
const OTHER_ACCOUNT = credentialFromAddress(fromHex(`60${OTHER_KEY}`)).accountId;

/** A node whose encoder agrees with this client, unless told otherwise; every account but `unregistered` exists. */
function fakeApi(overrides: { encode?: 'wrong'; prepare?: 'wrong'; unregistered?: string; rotated?: string;
  controls?: Record<string, Partial<AccountControlsView>>; noControlsRoute?: boolean; topic?: string } = {}) {
  const calls = { submit: vi.fn(async () => ({ messageId: 'm' })) };
  const api = {
    chainId: INFO.chainId,
    // ADR-066: every account is unrestricted unless the test says otherwise.
    accountControls: vi.fn(async (id: string): Promise<AccountControlsView> => {
      if (overrides.noControlsRoute) throw new ApiError(404, 'UNKNOWN_ROUTE', 'no such route');
      return { chainId: INFO.chainId, accountId: id, committed: INFO.committed, held: false, hold: null,
        holdProof: proofRef, assets: [], ...overrides.controls?.[id] };
    }),
    accountKyc: vi.fn(async (id: string): Promise<AccountKycView> => {
      if (overrides.noControlsRoute) throw new ApiError(404, 'UNKNOWN_ROUTE', 'no such route');
      return { accountId: id, committed: INFO.committed, assets: [] };
    }),
    account: vi.fn(async (id: string) => ({ accountId: id, registered: id !== overrides.unregistered,
      owner: { credentialKind: 'PAYMENT_KEY', keyHash: id === overrides.rotated ? '99'.repeat(28) : OTHER_KEY },
      committed: { height: 7 } })),
    address: vi.fn(async (hex: string) => ({ accountId: credentialFromAddress(fromHex(hex)).accountId, networkMatches: true })),
    encodeIntent: async (request: { action: Action; accountId: string; authorizer: never; nonce: string;
      notAfterMs: number; body: Record<string, unknown> }) => {
      const envelope = encodeEnvelope({ domain: INFO.intentDomain, ...request, body: bodyFromJson(request.action, request.body) });
      if (overrides.encode === 'wrong') envelope[envelope.length - 1] ^= 1;
      return { envelopeHex: toHex(envelope), intentId: intentId(envelope) };
    },
    prepareMessage: async (request: { envelopeHex: string; signatureHex: string }) => {
      const body = sessionMessage(fromHex(request.envelopeHex), fromHex(request.signatureHex));
      if (overrides.prepare === 'wrong') body[0] ^= 1;
      return { topic: overrides.topic ?? INFO.intentTopic, bodyHex: toHex(body),
        intentId: intentId(fromHex(request.envelopeHex)) };
    },
    submit: calls.submit,
  };
  return { api, calls };
}

function context(api: unknown, review = vi.fn(async () => {})): FlowContext {
  const credential = credentialFromAddress(fromHex(ACCOUNT.addressHex));
  const wallet = { key: 'test', name: 'Test', api: { signData: vi.fn() }, quirks: [],
    signingAddress: fromHex(ACCOUNT.addressHex), changeAddress: fromHex(ACCOUNT.addressHex) } as unknown as ConnectedWallet;
  return { config: { maxDepositFeeLovelace: '2000000' } as ClientConfig, api: api as FlowContext['api'], info: INFO,
    wallet, credential, account: credential, view: undefined, review };
}

async function session(): Promise<StoredSession> {
  const key = await generateSessionKey();
  return { id: 's', chainId: INFO.chainId, accountId: ACCOUNT.accountId, grantId: '77'.repeat(32),
    publicKeyHex: toHex(key.publicKey), privateKey: key.privateKey, notAfterMs: Date.now() + 60_000, createdAtMs: 0 };
}

const body = { asset: { policyId: '', assetName: '' }, toAccount: 'ab'.repeat(28), amount: '1000000' };

describe('the intent pipeline', () => {
  it('refuses to show or sign an intent the node encodes differently', async () => {
    const { api, calls } = fakeApi({ encode: 'wrong' });
    const ctx = context(api);
    await expect(transfer(ctx, { vaultId: ADA.vaultId, to: 'ab'.repeat(28), amount: '1' }))
      .rejects.toThrow(/encodes this intent differently/);
    expect(ctx.review).not.toHaveBeenCalled();
    expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('pays with a session key without a review or a wallet prompt', async () => {
    const { api, calls } = fakeApi();
    const ctx = context(api);
    const submitted = await runIntent(ctx, 'TRANSFER', body, [], await session());
    expect(ctx.review).not.toHaveBeenCalled();
    expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
    expect(calls.submit).toHaveBeenCalledWith(INFO.intentTopic, expect.stringMatching(/^[0-9a-f]+$/));
    expect(submitted.intentId).toMatch(/^[0-9a-f]{64}$/);
  });

  it('submits to the ingress topic the node names, as a composite component has its own', async () => {
    const { api, calls } = fakeApi({ topic: 'payments.command.v1' });
    await runIntent(context(api), 'TRANSFER', body, [], await session());
    expect(calls.submit).toHaveBeenCalledWith('payments.command.v1', expect.stringMatching(/^[0-9a-f]+$/));
  });

  it('refuses to submit a prepared message that is not the signed intent', async () => {
    const { api, calls } = fakeApi({ prepare: 'wrong' });
    await expect(runIntent(context(api), 'TRANSFER', body, [], await session())).rejects.toThrow(/differs/);
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('stops at the review when the user cancels, before the wallet signs', async () => {
    const { api, calls } = fakeApi();
    const ctx = context(api, vi.fn(async () => { throw new Error('cancelled'); }));
    await expect(transfer(ctx, { vaultId: ADA.vaultId, to: 'ab'.repeat(28), amount: '2.5' })).rejects.toThrow('cancelled');
    const request = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0];
    expect(request.fields).toContainEqual(['Amount (base units)', '2500000']);
    expect(request.fields).toContainEqual(['To account', accountIdBech32(RECIPIENT, 0)]);
    expect(request.fields).toContainEqual(['To account (hex)', RECIPIENT]);
    expect(request.fields).toContainEqual(['Account', accountIdBech32(ACCOUNT.accountId, 0)]);
    expect(request.fields).toContainEqual(['Genesis id', INFO.intentDomain.genesisId]);
    expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('pays an address\'s account, showing the address and the account (bech32 and hex) in the review', async () => {
    const { api } = fakeApi();
    const ctx = context(api, vi.fn(async () => { throw new Error('cancelled'); }));
    await expect(transfer(ctx, { vaultId: ADA.vaultId, to: OTHER_ADDRESS, amount: '1' })).rejects.toThrow('cancelled');
    const request = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0];
    expect(request.fields).toContainEqual(['To address (as entered)', OTHER_ADDRESS]);
    expect(request.fields).toContainEqual(['To account', accountIdBech32(OTHER_ACCOUNT, 0)]);
    expect(request.fields).toContainEqual(['To account (hex)', OTHER_ACCOUNT]);
    // The signed body names the account by its 28 bytes.
    expect(request.bytesHex).toContain(`581c${OTHER_ACCOUNT}`);
  });

  it('refuses an unregistered recipient, a rotated-away address and another network before anything is encoded', async () => {
    for (const [overrides, to, reason] of [
      [{ unregistered: RECIPIENT }, accountIdBech32(RECIPIENT, 0), /not registered/],
      [{ rotated: OTHER_ACCOUNT }, OTHER_ADDRESS, /no longer owns/],
      [{}, accountIdBech32(RECIPIENT, 1), /mainnet account id; this ledger is on testnet/],
      [{}, `${accountIdBech32(RECIPIENT, 0).slice(0, -1)}q`, /bad checksum/],
      [{}, accountIdBech32(ACCOUNT.accountId, 0), /cannot send to itself/],
    ] as const) {
      const { api, calls } = fakeApi(overrides);
      const encode = vi.spyOn(api, 'encodeIntent');
      const ctx = context(api);
      await expect(transfer(ctx, { vaultId: ADA.vaultId, to, amount: '1' })).rejects.toThrow(reason);
      expect(encode).not.toHaveBeenCalled();
      expect(ctx.review).not.toHaveBeenCalled();
      expect(calls.submit).not.toHaveBeenCalled();
    }
  });

  it('refuses a withdrawal to an address of the other network', async () => {
    const { api } = fakeApi();
    const mainnet = bech32Encode('addr', fromHex(`61${OTHER_KEY}`));
    await expect(withdraw(context(api), { vaultId: ADA.vaultId, amount: '5', all: false, lovelace: '0', to: mainnet },
      undefined)).rejects.toThrow('This is a mainnet address; this ledger is on testnet.');
  });

  it('refuses a token withdrawal whose min-ADA would leave it payable only by Exit', async () => {
    const { api } = fakeApi();
    const to = bech32Encode('addr_test', fromHex(`60${OTHER_KEY}`));
    const input = (lovelace: string) => ({ vaultId: USDM.vaultId, amount: '5', all: false, lovelace, to });
    const review = () => vi.fn(async () => { throw new Error('reviewed'); });
    const below = context(api, review());
    await expect(withdraw(below, input('1299999'), undefined))
      .rejects.toThrow('a USDM withdrawal needs at least 1.3 ADA of min-ADA credit');
    expect(below.review).not.toHaveBeenCalled();
    // At the threshold the withdrawal goes on to the review step.
    await expect(withdraw(context(api, review()), input('1300000'), undefined)).rejects.toThrow('reviewed');
    // A node that does not report the threshold leaves the check to the ledger.
    const older = { ...context(api, review()), info: { ...INFO, minQueuedVaultLovelace: undefined } };
    await expect(withdraw(older, input('0'), undefined)).rejects.toThrow('reviewed');
  });

  it('refuses before review a transfer or withdrawal the asset controls refuse, in the ledger\'s order', async () => {
    const to = bech32Encode('addr_test', fromHex(`60${OTHER_KEY}`));
    const cases: [Record<string, Partial<AccountControlsView>>, 'send' | 'withdraw', string][] = [
      [{ [ACCOUNT.accountId]: { assets: [usdmControls({ frozen: true })] } }, 'send', 'ACCOUNT_FROZEN'],
      [{ [ACCOUNT.accountId]: { held: true } }, 'send', 'ACCOUNT_HELD'],
      [{ [OTHER_ACCOUNT]: { assets: [usdmControls({ frozen: true })] } }, 'send', 'RECIPIENT_FROZEN'],
      [{ [OTHER_ACCOUNT]: { held: true } }, 'send', 'RECIPIENT_HELD'],
      // The issuer pause comes first, as in AssetControls.transferRefusal.
      [{ [ACCOUNT.accountId]: { held: true, assets: [usdmControls({ issuerPaused: true })] } }, 'send',
        'ASSET_PAUSED_BY_ISSUER'],
      [{ [ACCOUNT.accountId]: { assets: [usdmControls({ frozen: true })] } }, 'withdraw', 'ACCOUNT_FROZEN'],
      [{ [ACCOUNT.accountId]: { held: true } }, 'withdraw', 'ACCOUNT_HELD'],
      [{ [ACCOUNT.accountId]: { assets: [usdmControls({ issuerPaused: true })] } }, 'withdraw',
        'ASSET_PAUSED_BY_ISSUER'],
    ];
    for (const [controls, action, code] of cases) {
      const { api, calls } = fakeApi({ controls });
      const encode = vi.spyOn(api, 'encodeIntent');
      const ctx = context(api);
      const run = action === 'send'
        ? transfer(ctx, { vaultId: USDM.vaultId, to: OTHER_ADDRESS, amount: '1' })
        : withdraw(ctx, { vaultId: USDM.vaultId, amount: '5', all: false, lovelace: '1300000', to }, undefined);
      const failure = await run.then(() => null, (error: unknown) => error);
      expect(failure, `${action} ${code}`).toBeInstanceOf(ControlsRefusal);
      expect((failure as ControlsRefusal).code).toBe(code);
      expect(errorMessage(failure)).toBe(`${describeCode(code)} (${code})`);
      expect(encode).not.toHaveBeenCalled();
      expect(ctx.review).not.toHaveBeenCalled();
      expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
      expect(calls.submit).not.toHaveBeenCalled();
    }
  });

  it('lets through what the controls allow: another asset, a recipient of another frozen asset, an older node', async () => {
    const review = () => vi.fn(async () => { throw new Error('reviewed'); });
    // The account is frozen for USDM only; ADA still moves.
    const frozen = fakeApi({ controls: { [ACCOUNT.accountId]: { assets: [usdmControls({ frozen: true })] } } });
    await expect(transfer(context(frozen.api, review()), { vaultId: ADA.vaultId, to: OTHER_ADDRESS, amount: '1' }))
      .rejects.toThrow('reviewed');
    // A node without the controls routes leaves the decision to the ledger.
    const older = fakeApi({ noControlsRoute: true });
    await expect(transfer(context(older.api, review()), { vaultId: USDM.vaultId, to: OTHER_ADDRESS, amount: '1' }))
      .rejects.toThrow('reviewed');
  });

  it('acts for another account given by its bech32 or hex id, on this network only', async () => {
    const credential = credentialFromAddress(fromHex(ACCOUNT.addressHex));
    const api = { account: vi.fn(async () => ({ registered: true, owner: { credentialKind: 'PAYMENT_KEY',
      keyHash: ACCOUNT.keyHash } })) } as unknown as PaymentsApi;
    expect((await chooseAccount(api, credential, accountIdBech32(RECIPIENT, 0), 0)).accountId).toBe(RECIPIENT);
    expect((await chooseAccount(api, credential, RECIPIENT, 0)).accountId).toBe(RECIPIENT);
    await expect(chooseAccount(api, credential, accountIdBech32(RECIPIENT, 1), 0)).rejects.toThrow(/mainnet account id/);
  });

  it('refuses to act for an account another credential owns', async () => {
    const { api } = fakeApi();
    const ctx = { ...context(api), view: { registered: true, owner: { credentialKind: 'PAYMENT_KEY', keyHash: '00'.repeat(28) } } } as FlowContext;
    await expect(runIntent(ctx, 'TRANSFER', body, [])).rejects.toThrow(/does not own/);
  });
});

describe('held deposits (ADR-065 D8, D9, D13)', () => {
  const cancelled = () => vi.fn(async () => { throw new Error('cancelled'); });
  const open = (api: unknown, review = cancelled()): FlowContext => ({ ...context(api, review), info: OPEN_INFO });

  it('claims a held deposit with one owner signature through the review, naming the deposit and its lane', async () => {
    const { api, calls } = fakeApi();
    const encode = vi.spyOn(api, 'encodeIntent');
    const ctx = open(api);
    await expect(claimDeposit(ctx, HELD_NEWT)).rejects.toThrow('cancelled');
    expect(encode.mock.calls[0][0]).toMatchObject({ action: 'CLAIM_DEPOSIT', body: { depositId: HELD_NEWT.depositId },
      authorizer: { kind: 'OWNER' } });
    const request = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0];
    expect(request.title).toBe('Claim held deposit');
    expect(request.fields).toContainEqual(['Deposit', '12.5 NEWT (policy e1e1e1…e1e1e1, governed @12)']);
    expect(request.fields).toContainEqual(['Asset id', `${'e1'.repeat(28)}.4e455754`]);
    expect(request.fields).toContainEqual(['Listing', 'open-vault lane, listed by governance at height 12']);
    expect(request.fields).toContainEqual(['Lane id', NEWT_LANE_ID]);
    expect(request.fields).toContainEqual(['Deposit id', HELD_NEWT.depositId]);
    expect(request.fields).toContainEqual(['L1 output', `${'c1'.repeat(32)}#0`]);
    expect(request.bytesHex).toContain('815820' + HELD_NEWT.depositId);
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('refuses a claim the ledger would reject, in exit mode, or under a lane id that is not the token\'s', async () => {
    for (const [ctxInfo, held, reason] of [
      [OPEN_INFO, HELD_UNLISTED, /LANE_NOT_LISTED/],
      [{ ...OPEN_INFO, exitMode: { frozen: true, proof: NEWT.proof! } }, HELD_NEWT, /exit mode/],
      [OPEN_INFO, { ...HELD_NEWT, laneId: 'ab'.repeat(32) }, /lane id that is not this token/],
      // W1: the id signed must be the id of the output reviewed, and a record must be known.
      [OPEN_INFO, { ...HELD_NEWT, depositId: 'ab'.repeat(32) }, /not the id of the output shown/],
      [OPEN_INFO, { ...HELD_NEWT, deposit: { ...HELD_NEWT.deposit!, outputIndex: 3 } }, /not the id of the output/],
      [OPEN_INFO, { ...HELD_NEWT, deposit: null }, /record is not known/],
    ] as const) {
      const { api, calls } = fakeApi();
      const encode = vi.spyOn(api, 'encodeIntent');
      const ctx = { ...open(api), info: ctxInfo };
      await expect(claimDeposit(ctx, held)).rejects.toThrow(reason);
      expect(encode).not.toHaveBeenCalled();
      expect(ctx.review).not.toHaveBeenCalled();
      expect(calls.submit).not.toHaveBeenCalled();
    }
  });

  it('releases an unlisted token\'s deposit and shows the L1 refund as the next step', async () => {
    const { api } = fakeApi();
    const encode = vi.spyOn(api, 'encodeIntent');
    const ctx = open(api);
    await expect(releaseDeposit(ctx, HELD_UNLISTED)).rejects.toThrow('cancelled');
    expect(encode.mock.calls[0][0]).toMatchObject({ action: 'RELEASE_DEPOSIT', body: { depositId: HELD_UNLISTED.depositId } });
    const fields = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0].fields as [string, string][];
    expect(fields).toContainEqual(['Deposit', '25 base units of an unlisted token']);
    expect(fields).toContainEqual(['Listing', 'not listed']);
    expect(fields.find(([label]) => label === 'Next step')?.[1]).toMatch(/RefundReleased.*refund key/);
    await expect(releaseDeposit(ctx, { ...HELD_UNLISTED, release: { possible: false, blockedBy: ['NOT_RELEASABLE'] } }))
      .rejects.toThrow(/NOT_RELEASABLE/);
  });

  it('targets an unlisted wallet token at the open vault under its recomputed lane id', () => {
    const token = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
    // NEWT is listed in OPEN_INFO; an unlisted token is any other.
    expect(() => unlistedTarget(OPEN_INFO, token)).toThrow(/in the registry/);
    const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const target = unlistedTarget(OPEN_INFO, other);
    expect(target.address).toBe(OPEN_ADDRESS);
    expect(target.kind).toBe('LANE');
    expect(target.status).toBe('UNLISTED');
    expect(() => unlistedTarget(INFO, other)).toThrow(/no open vault/);
  });

  it('builds an unlisted token\'s deposit by asset and refuses one the node built for another lane', async () => {
    const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const build = vi.fn(async (request: Record<string, unknown>) => ({ unsignedTxCborHex: '80', transactionId: '00',
      fee: '0', outputIndex: 0, depositId: '00', quantity: '25', outputLovelace: '0', resolution: 'UNLISTED',
      vaultId: request.asset ? 'ab'.repeat(32) : '' }));
    const ctx = open({ buildDeposit: build });
    (ctx.wallet.api as unknown as { getUtxos: () => Promise<string[]> }).getUtxos = async () => ['00'];
    await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
      .rejects.toThrow(/built a deposit for .* rather than/);
    expect(build.mock.calls[0][0]).toMatchObject({ asset: other, quantity: '25', lovelace: '1500000' });
    expect(build.mock.calls[0][0]).not.toHaveProperty('vaultId');
    // With the right lane id the client goes on to decode the transaction itself (here: refuses the bogus bytes).
    const right = { unsignedTxCborHex: '80', transactionId: '00', fee: '0', outputIndex: 0, depositId: '00',
      quantity: '25', outputLovelace: '0', resolution: 'UNLISTED', outcome: 'HELD', held: true,
      vaultId: unlistedTarget(OPEN_INFO, other).vaultId };
    build.mockImplementation(async () => right);
    await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
      .rejects.toThrow(/refusing to sign the deposit/);
    expect(ctx.review).not.toHaveBeenCalled();
    // W61: an outcome the builder cannot give, or a contradictory one, stops the flow before review or signing.
    for (const bad of [{ outcome: 'NEVER_CREDITED', held: false }, { outcome: 'CREDITED_IF_FITS', held: false },
      { outcome: 'HELD', held: false }, { outcome: 'CREDITED', held: true }, { outcome: undefined, held: undefined },
      { outcome: 'MAYBE', held: false }, { resolution: 'LANE' }, { resolution: 'DEDICATED' }]) {
      build.mockImplementation(async () => ({ ...right, ...bad }) as typeof right);
      await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
        .rejects.toThrow(/not one this client can sign for|for a UNLISTED target/);
    }
    expect(ctx.review).not.toHaveBeenCalled();
  });

  it('accepts a receipt only as its own intent id and action, once its outcome proof verifies here, on an honest node'
    + ' whose proof route fails (W63, ADR-059 D14)', async () => {
    const entry = RV.receipts[0];
    const intent = entry.intentId;
    const action = entry.receipt.action;
    const clone = <T,>(value: T): T => JSON.parse(JSON.stringify(value)) as T;
    const node = (answer: unknown) => ({ receipt: vi.fn(async () => answer),
      proof: vi.fn(async () => { throw new Error('proof route down'); }) });
    const honest = node(entry.response);
    const read = await readReceipt(honest as unknown as PaymentsApi, intent, action);
    expect(read.verified?.receipt.outcome).toBe('ACCEPTED');
    expect(honest.proof).not.toHaveBeenCalled();
    expect((await readReceipt(node({ ...RV.notIndexed, intentId: intent }) as unknown as PaymentsApi, intent, action))
      .found).toBe(false);
    const tampered = clone(entry.response);
    tampered.proof!.stateProofWireHex = tampered.proof!.stateProofWireHex.slice(0, -2);
    const composite = clone(entry.response);
    composite.source = 'payments';
    for (const other of [{ ...entry.response, intentId: '5b'.repeat(32) }, tampered, composite]) {
      await expect(readReceipt(node(other) as unknown as PaymentsApi, intent, action)).rejects.toThrow();
    }
    await expect(readReceipt(honest as unknown as PaymentsApi, intent, 'TRANSFER')).rejects.toThrow(/another action/);
    // The expected source is the chain's, never the answer's.
    await expect(readReceipt(honest as unknown as PaymentsApi, intent, action, 'payments')).rejects.toThrow();
  });

  it('states reasons as facts: no claim, release or refund advice in a reason\'s text (W64)', () => {
    for (const code of ['PENDING_LISTING', 'RELEASED', 'NOT_A_TOKEN', 'DEDICATED_ASSET', 'LANE_NOT_LISTED',
      'LANE_NOT_FUNDED', 'NEVER_CREDITED', 'MIXED_ASSETS', 'UNKNOWN_BENEFICIARY']) {
      expect(describeCode(code)).toBeTruthy();
      expect(describeCode(code)).not.toMatch(/\b(claim|release it|refund|top it up|must)\b/i);
    }
  });

  it('takes only the amount-aware builder\'s exact CREDITED as credited at admission, and HELD as held (W61)', () => {
    const dedicated = USDM;
    expect(builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'DEDICATED' }, dedicated)).toBe('CREDITED');
    expect(() => builtOutcome({ outcome: 'HELD', held: true, resolution: 'DEDICATED' }, dedicated)).toThrow();
    expect(() => builtOutcome({ outcome: 'CREDITED_IF_FITS', held: false, resolution: 'DEDICATED' }, dedicated))
      .toThrow();
    expect(builtOutcome({ outcome: 'HELD', held: true, resolution: 'LANE' }, NEWT)).toBe('HELD');
    expect(builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'LANE' }, NEWT)).toBe('CREDITED');
    expect(() => builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'UNLISTED' }, NEWT)).toThrow();
    // W66: an unlisted token is never credited at admission, whatever the node says.
    const unlisted = unlistedTarget(OPEN_INFO, { policyId: 'e3'.repeat(28), assetName: '4f4e45' });
    expect(() => builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'UNLISTED' }, unlisted))
      .toThrow(/not one this client can sign for/);
    expect(builtOutcome({ outcome: 'HELD', held: true, resolution: 'UNLISTED' }, unlisted)).toBe('HELD');
    expect(builtNotes({ outcome: 'HELD', held: true })[0][1]).not.toMatch(/claim|release|refund/i);
  });

  it('looks a deposit up under its dedicated vault and then its lane, or OpenVaultId for no single token', () => {
    expect(scopesOf(OPEN_INFO, { policyId: 'e1'.repeat(28), assetName: '4e455754' })).toEqual([NEWT_LANE_ID]);
    expect(scopesOf(OPEN_INFO, null)).toEqual([OPEN_VAULT_ID]);
    // W4: a dedicated asset sent to the open address is recorded under its lane id (DEDICATED_ASSET).
    const usdm = { policyId: USDM.asset.policyId, assetName: USDM.asset.assetName };
    expect(scopesOf(OPEN_INFO, usdm)).toEqual([USDM.vaultId, laneId(OPEN_DOMAIN_ID, usdm)]);
    expect(scopesOf({ ...OPEN_INFO, openVault: null }, usdm)).toEqual([USDM.vaultId]);
  });

  const outpoint = { txId: 'c1'.repeat(32), outputIndex: 0 };
  const newt = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
  const request = { scope: NEWT_LANE_ID, ...outpoint, asset: newt };
  const at = { height: 7, stateRoot: '3c'.repeat(32) };
  const good: DepositLookup = { found: true, depositId: HELD_NEWT.depositId, deposit: HELD_NEWT.deposit!,
    scope: { vaultId: NEWT_LANE_ID, kind: 'LANE' }, claim: HELD_NEWT.claim, release: HELD_NEWT.release,
    proof: HELD_NEWT.proof, recovery: HELD_NEWT.recovery, committed: at };
  /** A node answering {@code deposit} honestly, with a proof route that is down (never needed to display). */
  const honest = (deposit: (...args: never[]) => Promise<unknown>) => {
    const api = { deposit: vi.fn(deposit), proof: vi.fn(async () => { throw new Error('proof route down'); }) };
    return { api, typed: api as unknown as PaymentsApi };
  };

  it('shows the node\'s record when found and its id is the recomputed one, forwarding the entered unit, with no '
    + 'proof request', async () => {
    const { api, typed } = honest(async () => good);
    const read = await readDeposit(typed, OPEN_INFO, request);
    expect(read.kind).toBe('record');
    const held = read.kind === 'record' ? read.held : null;
    expect(held?.lane?.ticker).toBe('NEWT');
    expect(held?.deposit?.registeredQuantity).toBe('1250');
    expect(held?.recovery?.options[0].action).toBe('CLAIM_DEPOSIT');
    expect(api.deposit.mock.calls[0]).toEqual([NEWT_LANE_ID, outpoint.txId, 0, 'e1'.repeat(28) + '4e455754']);
    expect(api.proof).not.toHaveBeenCalled();
    // An answer for another deposit id is not this output's record.
    await expect(readDeposit(honest(async () => ({ ...good, depositId: 'ab'.repeat(32) })).typed, OPEN_INFO,
      request)).rejects.toThrow(/not the record of this output/);
  });

  it('counts found:false and 404 UNKNOWN_VAULT as a miss, and keeps any other failure an error', async () => {
    const miss = { found: false, depositId: HELD_NEWT.depositId, committed: at };
    expect(await readDeposit(honest(async () => miss).typed, OPEN_INFO, request))
      .toEqual({ kind: 'miss', committed: at });
    const unknown = honest(async () => {
      throw new ApiError(404, 'UNKNOWN_VAULT', 'no', { depositId: HELD_NEWT.depositId, committed: at });
    });
    expect((await readDeposit(unknown.typed, OPEN_INFO, request)).kind).toBe('miss');
    expect(unknown.api.proof).not.toHaveBeenCalled();
    for (const failure of [new ApiError(503, 'BUSY', 'busy'), new ApiError(404, 'CHAIN_NOT_FOUND', 'no'),
      new Error('connection reset')]) {
      await expect(readDeposit(honest(async () => { throw failure; }).typed, OPEN_INFO, request)).rejects.toBe(failure);
    }
  });

  it('scans the scopes in order: a miss moves on, the first record or any error ends the scan (W36, W50)',
    async () => {
      const usdm = { policyId: USDM.asset.policyId, assetName: USDM.asset.assetName };
      const lane = laneId(OPEN_DOMAIN_ID, usdm);
      const deposit = vi.fn(async (scope: string, txId: string, index: number) => scope === USDM.vaultId
        ? { found: false, committed: at }
        : { ...good, depositId: depositId(scope, txId, index), scope: { vaultId: scope, kind: 'LANE' as const } });
      const { api, typed } = honest(deposit as never);
      const read = await findDeposit(typed, OPEN_INFO, [USDM.vaultId, lane], outpoint.txId, 0, usdm);
      expect(read.kind === 'record' && read.held.laneId).toBe(lane);
      expect(api.deposit.mock.calls.map((call) => call[0])).toEqual([USDM.vaultId, lane]);
      expect(api.deposit.mock.calls.map((call) => call[3])).toEqual([USDM.asset.policyId + USDM.asset.assetName,
        USDM.asset.policyId + USDM.asset.assetName]);
      const busy = honest(async () => { throw new ApiError(503, 'BUSY', 'busy'); });
      await expect(findDeposit(busy.typed, OPEN_INFO, [USDM.vaultId, lane], outpoint.txId, 0, usdm)).rejects.toThrow();
      expect(busy.api.deposit).toHaveBeenCalledTimes(1);
    });

  it('takes a deposit verdict with a known outcome for the target asked, and any coded 4xx as a refusal', () => {
    const instructions = { vaultId: NEWT_LANE_ID, resolution: 'LANE', outcome: 'CREDITED_IF_FITS', held: false,
      committed: OPEN_INFO.committed, warnings: [], datumHex: '', vaultAddress: '' } as AssetInstructions;
    expect(checkVerdict({ instructions }, NEWT_LANE_ID)).toEqual({ instructions });
    for (const bad of [{ ...instructions, vaultId: OPEN_VAULT_ID }, { ...instructions, outcome: 'MAYBE' }]) {
      expect(() => checkVerdict({ instructions: bad as AssetInstructions }, NEWT_LANE_ID)).toThrow();
    }
    for (const code of ['NEVER_CREDITED', 'ACCOUNT_NOT_REGISTERED', 'SOMETHING_NEW']) {
      const refused = { refused: new ApiError(409, code, 'no') };
      expect(checkVerdict(refused, NEWT_LANE_ID)).toBe(refused);
    }
  });

  it('refuses to build an open-vault deposit whose refund address the vault cannot pay',
    async () => {
      const build = vi.fn();
      const ctx = open({ buildDeposit: build });
      const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
      const mainnet = { ...ctx, wallet: { ...ctx.wallet, changeAddress: fromHex('61' + OTHER_KEY) } };
      await expect(deposit(mainnet, { vaultId: '', amount: '1', lovelace: '0', asset: other }))
        .rejects.toThrow(/cannot refund to this wallet/);
      expect(build).not.toHaveBeenCalled();
    });
});

describe('intent state from its receipt read (A29)', () => {
  const item = { intentId: '5a'.repeat(32), action: 'CLAIM_DEPOSIT' as const, title: 't', fields: [],
    notAfterMs: 1_000, kind: 'intent' as const, id: 'i', createdAtMs: 0 };
  const absence = { ...RV.notIndexed, intentId: item.intentId };
  const late = 1_000 + EXPIRY_GRACE_MS + 1;

  it('is expired only on an absence read after expiry and grace; a failed read is unavailable', () => {
    expect(intentState(item, { data: absence, dataUpdatedAt: late }, late + 1).state).toBe('expired');
    // An absence read before the deadline proves nothing about after it.
    expect(intentState(item, { data: absence, dataUpdatedAt: 500 }, late + 1).state).toBe('pending');
    // Nothing verified yet, or the check failing: never expired.
    expect(intentState(item, {}, late + 1).state).toBe('pending');
    expect(intentState(item, { isError: true }, late + 1).state).toBe('unavailable');
    expect(intentState(item, { data: absence, isError: true, dataUpdatedAt: late }, late + 1).state)
      .toBe('unavailable');
  });
});

describe('an honest node whose proof route is down', () => {
  const down = vi.fn(async () => { throw new Error('proof route down'); });

  it('still shows a tracked deposit\'s record and an intent\'s receipt; Verify is the only proof request', async () => {
    const item = { vaultId: NEWT_LANE_ID, txId: 'c1'.repeat(32), outputIndex: 0, label: '12.5 NEWT',
      submittedAtMs: 0, kind: 'deposit' as const, id: 'd', createdAtMs: 0 };
    const api = { chainId: 'c', proof: down, deposit: vi.fn(async () => ({ found: true,
      depositId: HELD_NEWT.depositId, deposit: HELD_NEWT.deposit, proof: HELD_NEWT.proof, recovery: HELD_NEWT.recovery,
      scope: { vaultId: NEWT_LANE_ID, kind: 'LANE' }, committed: OPEN_INFO.committed })),
    receipt: vi.fn(async () => RV.receipts[0].response) } as unknown as PaymentsApi;
    const tracked = await depositQuery(api, OPEN_INFO, item).queryFn();
    expect(tracked.found).toBe(true);
    expect(tracked.deposit?.reason).toBe('PENDING_LISTING');
    const intent = { intentId: RV.receipts[0].intentId, action: 'REGISTER_ACCOUNT' as const, title: 't', fields: [],
      notAfterMs: 0, kind: 'intent' as const, id: 'i', createdAtMs: 0 };
    const receipt = await receiptQuery(api, intent).queryFn();
    expect(intentState(intent, { data: receipt }, 1).state).toBe('accepted');
    expect(down).not.toHaveBeenCalled();
  });
});

describe('the pre-check against the domain API\'s real answers (IssuerVectorsTest responses)', () => {
  const r = ISSUER_VECTORS.responses;
  const usdm = r.info.vaults.find((vault) => vault.ticker === 'USDM')!;
  const eurc = r.info.vaults.find((vault) => vault.ticker === 'EURC')!;
  const alice = credentialFromAddress(fromHex(ISSUER_VECTORS.wallets[0].address));

  function realApi(views: Partial<Record<'aliceControls' | 'bobControls' | 'aliceKyc' | 'bobKyc', unknown>> = {}) {
    const all = { ...r, ...views } as typeof r;
    const pick = (id: string, a: unknown, b: unknown) => (id === r.aliceAccountId ? a : b);
    return {
      ...fakeApi().api,
      accountControls: vi.fn(async (id: string) => pick(id, all.aliceControls, all.bobControls)),
      accountKyc: vi.fn(async (id: string) => pick(id, all.aliceKyc, all.bobKyc)),
    };
  }

  function realContext(api: unknown) {
    return { ...context(api), info: { ...INFO, vaults: r.info.vaults }, credential: alice, account: alice };
  }

  it('reads the issuer pause from payments/info (transfersEnabled false)', async () => {
    expect(usdm.transfersEnabled).toBe(false);
    const failure = await transfer(realContext(realApi()), { vaultId: usdm.vaultId, to: r.bobAccountId, amount: '1' })
      .then(() => null, (error: unknown) => error);
    expect((failure as ControlsRefusal).code).toBe('ASSET_PAUSED_BY_ISSUER');
  });

  it('checks the members\' status where each Java handler does (W7)', async () => {
    // The stranger is not registered; everyone else is.
    const api = () => ({ ...realApi(), account: vi.fn(async (id: string) => ({ accountId: id,
      registered: id !== 'cd'.repeat(28), owner: { credentialKind: 'PAYMENT_KEY', keyHash: 'ee'.repeat(28) },
      committed: { height: 7 } })) });
    const at = (status: string) => ({ ...realContext(api()), info: { ...INFO, vaults: r.info.vaults.map((vault) =>
      vault.vaultId === eurc.vaultId ? { ...vault, status } : vault) } });
    const code = (run: Promise<unknown>) => run.then(() => null, (error: unknown) => (error as ControlsRefusal).code
      ?? (error as Error).message);
    const stranger = accountIdBech32('cd'.repeat(28), 0);
    // A transfer: the members' status before the recipient (an unregistered one here) ...
    expect(await code(transfer(at('TRANSFERS_PAUSED'), { vaultId: eurc.vaultId, to: stranger, amount: '1' })))
      .toBe('TRANSFERS_PAUSED');
    expect(await code(transfer(at('ISSUER_HOLD'), { vaultId: eurc.vaultId, to: stranger, amount: '1' })))
      .toBe('TRANSFERS_PAUSED');
    // ... but the issuer pause after it, as AssetControls runs after the recipient check.
    expect(await code(transfer(realContext(api()), { vaultId: usdm.vaultId, to: stranger, amount: '1' })))
      .toMatch(/not registered/);
    // A withdrawal: RETIRED, then ISSUER_HOLD, before the controls (alice is KYC-unverified on EURC: never gates it).
    const to = bech32Encode('addr_test', fromHex(`60${OTHER_KEY}`));
    const input = { vaultId: eurc.vaultId, amount: '1', all: false, lovelace: '1300000', to };
    expect(await code(withdraw(at('RETIRED'), input, undefined))).toBe('ASSET_RETIRED');
    expect(await code(withdraw(at('ISSUER_HOLD'), input, undefined))).toBe('ASSET_HELD');
    // TRANSFERS_PAUSED and WIND_DOWN never stop a withdrawal at this point.
    const review = vi.fn(async () => { throw new Error('reviewed'); });
    expect(await code(withdraw({ ...at('TRANSFERS_PAUSED'), review }, input, undefined))).toBe('reviewed');
    expect(statusRefusal({ status: 'WIND_DOWN' }, 'withdraw')).toBeNull();
    // The controls come before the amount checks, as in Java: a frozen account's too-small ADA withdrawal reads
    // ACCOUNT_FROZEN, not the minimum.
    const frozenApi = { ...api(), accountControls: vi.fn(async (id: string) => ({ ...r.aliceControls, accountId: id,
      assets: [{ ...r.aliceControls.assets[0], vaultId: ADA.vaultId, frozen: true, issuerPaused: false }] })) };
    const ada = { ...realContext(frozenApi), info: { ...INFO, vaults: [...r.info.vaults, ADA] } };
    expect(await code(withdraw(ada, { vaultId: ADA.vaultId, amount: '0.5', all: false, lovelace: '0', to }, undefined)))
      .toBe('ACCOUNT_FROZEN');
    expect(statusRefusal({ status: 'DEPOSITS_PAUSED' }, 'transfer')).toBeNull();
  });

  it('refuses a sender without the KYC the asset requires, from accounts/{id}/kyc', async () => {
    // Alice holds V2's attestation, which EURC does not trust.
    expect(eurc.transfersEnabled).toBe(true);
    const failure = await transfer(realContext(realApi()), { vaultId: eurc.vaultId, to: r.bobAccountId, amount: '1' })
      .then(() => null, (error: unknown) => error);
    expect((failure as ControlsRefusal).code).toBe('KYC_REQUIRED');
    expect(errorMessage(failure)).toMatch(/KYC attestation.*\(KYC_REQUIRED\)$/);
  });

  it('maps a recipient without KYC to RECIPIENT_KYC_REQUIRED, and keeps KYC out of withdrawals', () => {
    // Alice on USDM with the pause lifted: verified by V2. Bob: no attestation, and USDM requires one to receive.
    const lifted = { ...r.aliceControls, assets: r.aliceControls.assets.map((asset) => asset.vaultId === usdm.vaultId
      ? { ...asset, issuerPaused: false, transfersEnabled: true, canSend: true, canReceive: true } : asset) };
    const bob = { ...r.bobControls, assets: r.bobControls.assets.map((asset) => ({ ...asset, issuerPaused: false })) };
    expect(transferRefusal(lifted, bob, usdm.vaultId, { senderKyc: r.aliceKyc, recipientKyc: r.bobKyc }))
      .toBe('RECIPIENT_KYC_REQUIRED');
    // Without the KYC views, canReceive (which the node computes with KYC) says the same.
    expect(transferRefusal(lifted, bob, usdm.vaultId)).toBe('RECIPIENT_KYC_REQUIRED');
    expect(withdrawalRefusal(r.bobControls, eurc.vaultId, eurc)).toBeNull();
    expect(withdrawalRefusal(r.aliceControls, usdm.vaultId, usdm)).toBe('ASSET_PAUSED_BY_ISSUER');
  });
});
