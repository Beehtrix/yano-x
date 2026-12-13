import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import {
  DEPOSIT_ID, DEPOSIT_MESSAGE, DEPOSIT_RECORD, LIVE_ACCOUNT, LIVE_ADA_VAULT, MEMBER, WITHDRAW_INTENT_ID,
  WITHDRAW_MESSAGE
} from '../test/explorer-fixtures';
import { RECEIPT_VECTORS as RV } from '../test/receiptVectors';
import { ISSUER_VECTORS } from '../test/issuerVectors';
import { encode, readAll, type CborValue } from './cbor';
import { MAX_BODY_BYTES, parseMessage, type ChainMessage } from './chain';
import {
  contextOf, decodeDepositValue, decodeForcedTransferValue, decodeIssuerReceiptValue, decodeMessage, depositKeyHex,
  depositOutcome, GOVERNANCE_TOPIC, involves, ISSUER_TOPIC, KYC_TOPIC, issuerReceiptKeyHex, issuerReceiptOutcome,
  receiptOutcome, type DecodedTx
} from './explorer';
import { fromHex, toHex } from './hex';
import { encodeEnvelope, transferBody, type IntentDomain } from './intents';
import { rowView } from './txrow';

const VECTORS = fileURLToPath(new URL(
  '../../../../ledgers/asset-payments/ledger/src/test/resources/asset-payments/intent-vectors-v1.json',
  import.meta.url));
const vectors = JSON.parse(readFileSync(VECTORS, 'utf8')) as {
  domain: IntentDomain;
  intents: { name: string; action: string; accountId: string; authorizer: { kind: string; grantId?: string };
    intentId: string; messageBodyHex: string; body: Record<string, unknown> }[];
};

const CTX = contextOf({ intentTopic: 'asset-payments.intents', depositObserverId: 'deposits', payoutObserverId: 'payouts' });

function msg(topic: string, body: Uint8Array | string, height = 5, index = 0): ChainMessage {
  const bodyHex = typeof body === 'string' ? body : toHex(body);
  return { messageId: 'ab'.repeat(32), topic, sender: MEMBER, senderSeq: '1', bodyHex, size: bodyHex.length / 2,
    height, index };
}

const decode = (message: ChainMessage): DecodedTx => decodeMessage(message, CTX);
const vector = (name: string) => vectors.intents.find((entry) => entry.name === name)!;

describe('decoding intents', () => {
  const expected: Record<string, string> = {
    register: 'register', 'transfer-ada': 'transfer', 'transfer-token-max-u64': 'transfer',
    'authorize-session': 'session-authorize', 'revoke-session': 'revoke', 'request-withdrawal': 'withdraw',
    'rotate-owner': 'rotate', 'session-transfer': 'session-pay', 'claim-deposit': 'claim-deposit',
    'release-deposit': 'release-deposit',
  };
  for (const entry of vectors.intents) {
    it(`${entry.name}: the Java golden message decodes to ${expected[entry.name]} with its intent id`, () => {
      const tx = decode(msg('asset-payments.intents', entry.messageBodyHex));
      expect(tx.error).toBeUndefined();
      expect(tx.kind).toBe(expected[entry.name]);
      expect(tx.action).toBe(entry.action);
      expect(tx.intentId).toBe(entry.intentId);
      expect(tx.from).toBe(entry.accountId);
      expect(tx.authorizer).toBe(entry.authorizer.kind);
      expect(tx.domain).toEqual(vectors.domain);
    });
  }

  it('reads each action body', () => {
    const transfer = decode(msg('asset-payments.intents', vector('transfer-ada').messageBodyHex));
    expect(transfer.to).toBe(vector('transfer-ada').body.toAccount);
    expect(transfer.amount).toBe(1_500_000n);
    expect(transfer.asset).toEqual({ policyId: '', assetName: '' });
    expect(decode(msg('asset-payments.intents', vector('transfer-token-max-u64').messageBodyHex)).amount)
      .toBe((1n << 64n) - 1n);
    const session = decode(msg('asset-payments.intents', vector('authorize-session').messageBodyHex));
    expect(session.session?.actions).toEqual(['TRANSFER']);
    expect(session.session?.limits[0].perPayment).toBeGreaterThan(0n);
    expect(decode(msg('asset-payments.intents', vector('revoke-session').messageBodyHex)).grantId).toBe('a1'.repeat(32));
    const withdraw = decode(msg('asset-payments.intents', vector('request-withdrawal').messageBodyHex));
    expect(withdraw.toAddress).toBe(vector('request-withdrawal').body.recipient);
    expect(withdraw.vaultId).toBe(vector('request-withdrawal').body.vaultId);
    const pay = decode(msg('asset-payments.intents', vector('session-transfer').messageBodyHex));
    expect(pay.grantId).toBe('a1'.repeat(32));
    expect(pay.amount).toBe(250_000n);
    expect(decode(msg('asset-payments.intents', vector('rotate-owner').messageBodyHex)).newOwner?.keyHash)
      .toBe('8a95c8ed588306ea88860b54eb0c65e77dfab999789cc5e6ca008799');
  });

  it('decodes a withdrawal captured from a devnet chain', () => {
    const tx = decode(WITHDRAW_MESSAGE);
    expect(tx).toMatchObject({ kind: 'withdraw', intentId: WITHDRAW_INTENT_ID, from: LIVE_ACCOUNT,
      vaultId: LIVE_ADA_VAULT, amount: 1_000_000_000n, lovelace: 0n, authorizer: 'OWNER', key: '10:0' });
    expect(tx.toAddress).toMatch(/^00c8c476/);
    expect(involves(tx, LIVE_ACCOUNT)).toBe(true);
  });

  it('keeps the envelope of an intent whose body does not decode (the ledger rejects it as BAD_BODY)', () => {
    const envelope = encodeEnvelope({ domain: vectors.domain, action: 'TRANSFER', accountId: 'cd'.repeat(28),
      authorizer: { kind: 'SESSION', grantId: 'a1'.repeat(32) }, nonce: '00'.repeat(16), notAfterMs: 1n,
      body: encode([1, 2]) });
    const tx = decode(msg('asset-payments.intents', encode([1, 1, envelope, new Uint8Array(64)])));
    expect(tx.kind).toBe('session-pay');
    expect(tx.from).toBe('cd'.repeat(28));
    expect(tx.intentId).toMatch(/^[0-9a-f]{64}$/);
    expect(tx.error).toMatch(/TRANSFER body/);
  });

  it('decodes CLAIM_DEPOSIT and RELEASE_DEPOSIT with their deposit id (ADR-065)', () => {
    for (const [name, label] of [['claim-deposit', 'Claim deposit'], ['release-deposit', 'Release deposit']]) {
      const tx = decode(msg('asset-payments.intents', vector(name).messageBodyHex));
      expect(tx.depositId).toBe(vector(name).body.depositId);
      const row = rowView(tx, []);
      expect(row.title).toBe(label);
      expect(row.to?.title).toBe(vector(name).body.depositId);
    }
  });

  it('names the open-vault deposit reasons by their codes 16-19', () => {
    const recordWith = (reason: number) => toHex(encode([1, fromHex('d1'.repeat(32)), fromHex('e5'.repeat(32)),
      fromHex('c1'.repeat(32)), 0, 9, 9, 0, 1, reason, fromHex('cd'.repeat(28)), 25, 1_500_000, 0,
      fromHex('00'.repeat(32)), 0, 0]));
    expect([16, 17, 18, 19].map((code) => decodeDepositValue(recordWith(code)).reason))
      .toEqual(['PENDING_LISTING', 'RELEASED', 'NOT_A_TOKEN', 'DEDICATED_ASSET']);
    expect(() => decodeDepositValue(recordWith(20))).toThrow();
  });

  it('refuses a session-signed form over an owner envelope', () => {
    const envelope = encodeEnvelope({ domain: vectors.domain, action: 'TRANSFER', accountId: 'cd'.repeat(28),
      authorizer: { kind: 'OWNER' }, nonce: '00'.repeat(16), notAfterMs: 1n,
      body: transferBody({ policyId: '', assetName: '' }, 'ef'.repeat(28), 5n) });
    const tx = decode(msg('asset-payments.intents', encode([1, 1, envelope, new Uint8Array(64)])));
    expect(tx.kind).toBe('unknown');
    expect(tx.error).toMatch(/authorizer/);
  });
});

describe('decoding L1 observations and governance', () => {
  it('decodes a deposit observation captured from a devnet chain', () => {
    const tx = decode(DEPOSIT_MESSAGE);
    expect(tx).toMatchObject({ kind: 'deposit', observerId: 'deposits', depositId: DEPOSIT_ID, vaultId: LIVE_ADA_VAULT,
      to: LIVE_ACCOUNT, amount: 25_000_000n, lovelace: 25_000_000n, outputIndex: 0, slot: 53_388n,
      l1TxId: '3f9db60cb6b5b4d9c0f9d0f45956844d1b3ba30e5718ecee84056ec92e200d05' });
    expect(tx.from).toBeUndefined();
    expect(involves(tx, LIVE_ACCOUNT)).toBe(true);
    expect(involves(tx, 'ee'.repeat(28))).toBe(false);
  });

  it('reads a deposit claim only on the chain\'s deposit topic', () => {
    const tx = decode({ ...DEPOSIT_MESSAGE, topic: '~l1/other' });
    expect(tx.kind).toBe('observation');
    expect(tx.l1TxId).toBe('3f9db60cb6b5b4d9c0f9d0f45956844d1b3ba30e5718ecee84056ec92e200d05');
    expect(tx.depositId).toBeUndefined();
  });

  it('decodes a payout observation', () => {
    const claim = encode([1, 0, fromHex('11'.repeat(32)), fromHex(LIVE_ADA_VAULT), fromHex('22'.repeat(32)), 9,
      fromHex('33'.repeat(32)), 0, 0, 0, [fromHex('44'.repeat(32)), fromHex('55'.repeat(32))], [], []]);
    const body = encode([1, 'payouts', [0, fromHex('22'.repeat(32))], 0, 9, fromHex('33'.repeat(32)), claim]);
    const tx = decode(msg('~l1/payouts', body));
    expect(tx).toMatchObject({ kind: 'payout', vaultId: LIVE_ADA_VAULT, l1TxId: '22'.repeat(32) });
    expect(tx.payout?.claimIds).toEqual(['44'.repeat(32), '55'.repeat(32)]);
  });

  it('decodes governance commands', () => {
    expect(decode(msg(GOVERNANCE_TOPIC, encode([1, 3, [1]]))).governance).toEqual({ sequence: 3n, command: 'PAUSE' });
    expect(decode(msg(GOVERNANCE_TOPIC, encode([1, 4, [2]]))).governance?.command).toBe('RESUME');
    const status = decode(msg(GOVERNANCE_TOPIC, encode([1, 0, [0, fromHex(LIVE_ADA_VAULT), 3]])));
    expect(status).toMatchObject({ kind: 'governance', governance: { command: 'ASSET_STATUS', status: 'WIND_DOWN',
      vaultId: LIVE_ADA_VAULT } });
    expect(decode(msg(GOVERNANCE_TOPIC, encode([1, 0, [0, fromHex(LIVE_ADA_VAULT), 9]]))).kind).toBe('unknown');
  });
});

describe('malformed and hostile input never throws', () => {
  const cases: [string, ChainMessage][] = [
    ['random bytes', msg('asset-payments.intents', 'ff00ff00')],
    ['a truncated message', msg('asset-payments.intents', WITHDRAW_MESSAGE.bodyHex.slice(0, 200))],
    ['trailing bytes', msg('asset-payments.intents', `${WITHDRAW_MESSAGE.bodyHex}00`)],
    ['an empty body', msg('asset-payments.intents', '')],
    ['an array claiming 2^64 items', msg('asset-payments.intents', '9bffffffffffffffff00')],
    ['a string running past the input', msg('~l1/deposits', '5bffffffffffffffff')],
    ['invalid UTF-8 text', msg(GOVERNANCE_TOPIC, '8301628080')],
    ['an unknown message form', msg('asset-payments.intents', encode([1, 7, new Uint8Array(1), new Uint8Array(1)]))],
    ['another version', msg(GOVERNANCE_TOPIC, encode([2, 0, [1]]))],
    ['a topic this ledger does not read', msg('orders', encode([1]))],
  ];
  for (const [name, message] of cases) {
    it(`${name} is an unknown message with a reason`, () => {
      const tx = decode(message);
      expect(tx.kind).toBe('unknown');
      expect(tx.error).toBeTruthy();
      expect(tx.size).toBe(message.size);
    });
  }

  it('refuses CBOR nested deeper than the bound', () => {
    let value: CborValue = 1;
    for (let i = 0; i < 20; i++) value = [value];
    const tx = decode(msg(GOVERNANCE_TOPIC, encode(value)));
    expect(tx.kind).toBe('unknown');
    expect(tx.error).toMatch(/nested too deeply/);
  });

  it('does not decode an oversized body and keeps its size', () => {
    const big = parseMessage({ messageId: 'ab'.repeat(32), topic: 'asset-payments.intents', bodyHex: '00'.repeat(MAX_BODY_BYTES + 1),
      height: 1, index: 0 });
    expect(big.bodyHex).toBe('');
    expect(big.size).toBe(MAX_BODY_BYTES + 1);
    const tx = decode(big);
    expect(tx.kind).toBe('unknown');
    expect(tx.size).toBe(MAX_BODY_BYTES + 1);
  });

  it('keeps a malformed node entry as an unknown message', () => {
    const entry = parseMessage({ messageId: 42, topic: { evil: true }, bodyHex: 'zz' }, { height: 3, index: 1 });
    expect(entry.malformed).toMatch(/message id.*topic.*body/);
    const tx = decode(entry);
    expect(tx).toMatchObject({ kind: 'unknown', height: 3, index: 1, topic: '' });
    expect(tx.error).toMatch(/malformed/);
  });
});

describe('outcomes bound to the message', () => {
  // ADR-059 D14 (r28): receipts are outcome records; the fixtures are the domain API's real answers
  // (receipt-proof-vectors-v1.json), proved under a real MPF root.
  const accepted = RV.receipts.find((e) => e.receipt.outcome === 'ACCEPTED')!;
  const rejected = RV.receipts.find((e) => e.receipt.outcome === 'REJECTED')!;
  const clone = <T,>(value: T): T => JSON.parse(JSON.stringify(value)) as T;

  it('binds the receipt to the message\'s block: an earlier decision is a replay, a later one inconsistent (E14)', () => {
    const height = accepted.receipt.height;
    expect(receiptOutcome(accepted.intentId, height + 3, accepted.response, RV.source))
      .toMatchObject({ state: 'replayed', code: 'REPLAY' });
    expect(receiptOutcome(accepted.intentId, height + 3, accepted.response, RV.source).text).toMatch(/changed nothing/);
    expect(receiptOutcome(accepted.intentId, height - 1, accepted.response, RV.source).state).toBe('inconsistent');
  });

  it('reads an accepted receipt from its verified outcome record', () => {
    const outcome = receiptOutcome(accepted.intentId, accepted.receipt.height, accepted.response, RV.source);
    expect(outcome.state).toBe('accepted');
    expect(outcome.fact).toBeUndefined();
    expect(outcome.receipt?.check.receipt.intentId).toBe(accepted.intentId);
    expect(outcome.receipt?.check.root.kind).toBe('anchored');
  });

  it('refuses an answer for another intent or source, a tampered proof, or a view that disagrees', () => {
    const other = 'cd'.repeat(32);
    expect(receiptOutcome(other, 1, accepted.response, RV.source).text).toMatch(/another intent/);
    expect(receiptOutcome(accepted.intentId, 1, accepted.response, 'payments').state).toBe('inconsistent');
    const lying = clone(accepted.response);
    lying.receipt!.outcome = 'REJECTED';
    lying.receipt!.reason = 'X';
    expect(receiptOutcome(accepted.intentId, 1, lying, RV.source).state).toBe('inconsistent');
    const tampered = clone(accepted.response);
    tampered.proof!.count += 1;
    expect(receiptOutcome(accepted.intentId, 1, tampered, RV.source).text).toMatch(/does not verify/);
    expect(receiptOutcome(accepted.intentId, 1, { found: 'yes' }, RV.source).state).toBe('inconsistent');
  });

  it('reports a rejection with its readable reason, from the verified body', () => {
    const outcome = receiptOutcome(rejected.intentId, rejected.receipt.height, rejected.response, RV.source);
    expect(outcome).toMatchObject({ state: 'rejected', code: rejected.receipt.reason });
    expect(outcome.text.length).toBeGreaterThan(5);
  });

  it('waits for a view behind the block, and says NOT_INDEXED is not an authenticated absence', () => {
    const absent = RV.notIndexed;
    const height = absent.committed.height;
    expect(receiptOutcome(absent.intentId, height + 1, absent, RV.source).state).toBe('pending');
    const none = receiptOutcome(absent.intentId, height, absent, RV.source);
    // E15: an unindexed outcome is unavailable here, never "no receipt" or "not executed".
    expect(none).toMatchObject({ state: 'unknown', code: 'NOT_INDEXED', used: false });
    expect(none.text).toMatch(/not proof that none exists/);
    // A status the receipt route does not answer is inconsistent, never read as a decision.
    expect(receiptOutcome(absent.intentId, height, { ...absent, status: 'UNKNOWN_STATUS' }, RV.source).state)
      .toBe('inconsistent');
  });

  it('reads a deposit record from its value, bound to the claim\'s deposit id', () => {
    const outcome = depositOutcome(DEPOSIT_ID, 1, DEPOSIT_RECORD);
    expect(outcome).toMatchObject({ state: 'uncredited', code: 'UNKNOWN_BENEFICIARY' });
    expect(outcome.fact?.keyHex).toBe(depositKeyHex(DEPOSIT_ID));
    expect(depositOutcome('ee'.repeat(32), 1, DEPOSIT_RECORD).state).toBe('inconsistent');
    expect(depositOutcome(DEPOSIT_ID, 1, { ...DEPOSIT_RECORD, deposit: { ...DEPOSIT_RECORD.deposit, status: 'CREDITED' } })
      .state).toBe('inconsistent');
  });
});

// ------------------------------------------------------------------ ADR-066 issuer commands and controls records

const issuerVectors = ISSUER_VECTORS;

describe('decoding issuer commands (ADR-066 D3), from the Java contracts\' vectors', () => {
  const v = issuerVectors;
  it('decodes the signed FreezeAccount message with its signers and the frozen account', () => {
    const tx = decode(msg(ISSUER_TOPIC, v.signed.message));
    expect(tx.kind).toBe('issuer');
    expect(tx.error).toBeUndefined();
    expect(tx.issuer).toMatchObject({ action: 'FREEZE_ACCOUNT', vaultId: v.vaultId, commandId: v.commandId,
      domainId: v.domainId, account: '11'.repeat(28), reasonHash: v.reasonHash, notAfterMs: BigInt(v.notAfterMs),
      signers: [v.wallets[0].keyHash, v.wallets[1].keyHash] });
    expect(involves(tx, '11'.repeat(28))).toBe(true);
    expect(rowView(tx, []).extra).toMatch(/^freeze for vault/);
  });

  it('decodes every action body: a forced transfer moves from → to, a role, a rotation, a pause', () => {
    const body = (name: keyof typeof v.bodies) => {
      const signed = v.signed.message;
      // Splice the body vector into the signed message's envelope: [body, signatures].
      const head = signed.slice(0, 2);
      const rest = signed.slice(2 + v.signed.body.length);
      return decode(msg(ISSUER_TOPIC, head + v.bodies[name] + rest));
    };
    const forced = body('FORCED_TRANSFER');
    expect(forced).toMatchObject({ kind: 'forced-transfer', from: '11'.repeat(28), to: '22'.repeat(28),
      amount: (1n << 64n) - 1n, vaultId: v.vaultId });
    expect(involves(forced, '22'.repeat(28))).toBe(true);
    expect(body('SET_ROLE').issuer).toMatchObject({ action: 'SET_ROLE', role: 'FORCED_TRANSFER',
      holder: { threshold: 2, keys: v.authority.keys } });
    expect(body('SET_ROLE_CLEAR').issuer).toMatchObject({ role: 'PAUSER', holder: null });
    expect(body('ROTATE_ADMIN').issuer?.newAdmin).toEqual({ threshold: 2, keys: v.authority.keys });
    expect(body('PAUSE_TRANSFERS').issuer).toMatchObject({ paused: true, reasonHash: v.reasonHash });
    expect(body('RESUME_TRANSFERS').issuer?.paused).toBe(false);
    expect(body('UNFREEZE_ACCOUNT').issuer).toMatchObject({ action: 'UNFREEZE_ACCOUNT', account: '11'.repeat(28) });
  });

  it('reports a malformed issuer command as unknown, with the reason', () => {
    const tx = decode(msg(ISSUER_TOPIC, toHex(encode([1, 2]))));
    expect(tx.kind).toBe('unknown');
    expect(tx.error).toBeTruthy();
  });

  it('binds an issuer receipt to its command and reads the outcome from the proven value', () => {
    const view = (valueHex: string | null, key = issuerReceiptKeyHex(v.vaultId, v.commandId), found = !!valueHex) => ({
      committed: { height: 50, stateRoot: '3c'.repeat(32) }, found,
      proof: { keyHex: key, valueHex, height: 50, proofPath: '' } });
    expect(decodeIssuerReceiptValue(v.issuerReceipt)).toMatchObject({ action: 'FORCED_TRANSFER', outcome: 'REJECTED',
      reasonHash: v.reasonHash, reason: 'RECIPIENT_FROZEN', height: 43 });
    expect(decodeIssuerReceiptValue(v.issuerReceiptAccepted)).toMatchObject({ action: 'SET_ROLE', reasonHash: null,
      outcome: 'ACCEPTED', height: 44 });
    const rejected = issuerReceiptOutcome(v.vaultId, v.commandId, 40, view(v.issuerReceipt));
    expect(rejected).toMatchObject({ state: 'rejected', code: 'RECIPIENT_FROZEN' });
    expect(rejected.text).toMatch(/frozen the recipient/);
    expect(issuerReceiptOutcome(v.vaultId, v.commandId, 40, view(v.issuerReceiptAccepted)).state).toBe('accepted');
    expect(issuerReceiptOutcome(v.vaultId, v.commandId, 40, view(null)).state).toBe('none');
    expect(issuerReceiptOutcome(v.vaultId, v.commandId, 60, view(null)).state).toBe('pending');
    expect(issuerReceiptOutcome(v.vaultId, v.commandId, 40, view(v.issuerReceipt, depositKeyHex('00'.repeat(32))))
      .state).toBe('inconsistent');
    expect(issuerReceiptOutcome('00'.repeat(32), v.commandId, 40, view(v.issuerReceipt,
      issuerReceiptKeyHex('00'.repeat(32), v.commandId))).state).toBe('inconsistent');
  });

  it('decodes a ForcedTransferRecordV1', () => {
    expect(decodeForcedTransferValue(v.forcedTransferRecord)).toEqual({ vaultId: v.vaultId, commandId: v.commandId,
      from: '11'.repeat(28), to: '22'.repeat(28), amount: 25n, reasonHash: v.reasonHash, height: 42 });
  });

  it('decodes the issuer\'s SET_KYC_POLICY and shows governance actions of up to six fields', () => {
    const head = v.signed.message.slice(0, 2);
    const rest = v.signed.message.slice(2 + v.signed.body.length);
    expect(decode(msg(ISSUER_TOPIC, head + v.bodies.SET_KYC_POLICY + rest)).issuer?.action).toBe('SET_KYC_POLICY');
    // ASSET_REWIRE: [5, params_policy, [tx_id, index], transfer, third_party, unfracking].
    const rewire = decode(msg(GOVERNANCE_TOPIC, encode([1, 9, [5, fromHex('aa'.repeat(28)),
      [fromHex('bb'.repeat(32)), 0], fromHex('cc'.repeat(28)), fromHex('dd'.repeat(28)), fromHex('ee'.repeat(28))]])));
    expect(rewire.error).toBeUndefined();
    expect(rewire.governance).toMatchObject({ command: 'OTHER', code: 5 });
    const register = decode(msg(GOVERNANCE_TOPIC, encode([1, 10, [6, [fromHex('aa'.repeat(28)), fromHex('4e')],
      'NEWT', 2]])));
    expect(register.governance).toMatchObject({ command: 'OTHER', code: 6 });
  });

  it('decodes the members\' account hold, resume and controls relaxation (governance 7-9)', () => {
    const hold = decode(msg(GOVERNANCE_TOPIC, encode([1, 4, [7, fromHex('11'.repeat(28)), fromHex('5e'.repeat(32))]])));
    expect(hold.governance).toMatchObject({ command: 'ACCOUNT_HOLD', accountId: '11'.repeat(28), sequence: 4n });
    expect(involves(hold, '11'.repeat(28))).toBe(true);
    expect(decode(msg(GOVERNANCE_TOPIC, encode([1, 5, [8, fromHex('11'.repeat(28))]]))).governance?.command)
      .toBe('ACCOUNT_RESUME');
    const relax = decode(msg(GOVERNANCE_TOPIC, encode([1, 6, [9, fromHex(v.vaultId), 2]])));
    expect(relax.governance).toMatchObject({ command: 'ASSET_CONTROLS_RELAX', powers: ['FORCED_TRANSFER'] });
    expect(rowView(relax, []).to?.text).toMatch(/remove FORCED_TRANSFER/);
  });
});

describe('decoding KYC attestations (ADR-066 D6a), from the Java vector', () => {
  const v = issuerVectors;

  it('decodes the signed KycAttestationV1: account, verifier, seq, dates and claims hash', () => {
    const tx = decode(msg(KYC_TOPIC, v.kyc.message));
    expect(tx.kind).toBe('kyc');
    expect(tx.error).toBeUndefined();
    expect(tx.kyc).toMatchObject({ domainId: v.domainId, account: '11'.repeat(28), verifier: v.wallets[2].keyHash,
      seq: 7n, issuedAtMs: 1_764_000_000_000n, expiresAtMs: 1_800_000_000_000n, claimsHash: 'c1'.repeat(32),
      revocation: false, signerAddress: v.wallets[2].address });
    expect(involves(tx, '11'.repeat(28))).toBe(true);
    const row = rowView(tx, []);
    expect(row.title).toBe('KYC attestation');
    expect(row.extra).toBe('seq 7, until 2027-01-15');
  });

  it('applies KycAttestationV1\'s bounds: longs for seq and times, 1-4,096-byte COSE parts (X2)', () => {
    const message = readAll(fromHex(v.kyc.message));
    if (message.kind !== 'array') throw new Error('vector');
    const value = (item: (typeof message.items)[number]) => (item.kind === 'uint' ? item.value
      : (item as { value: Uint8Array }).value);
    const with_ = (index: number, replacement: CborValue) => toHex(encode(message.items.map((item, i) =>
      (i === index ? replacement : value(item)))));
    expect(decode(msg(KYC_TOPIC, with_(3, (1n << 63n) - 1n))).kind).toBe('kyc');
    expect(decode(msg(KYC_TOPIC, with_(3, 1n << 63n))).error).toMatch(/seq is above 2\^63-1/);
    expect(decode(msg(KYC_TOPIC, with_(5, 1n << 63n))).error).toMatch(/expiresAtMs is above/);
    expect(decode(msg(KYC_TOPIC, with_(8, new Uint8Array(0)))).error).toMatch(/COSE_Key is 1 to 4,096 bytes/);
    expect(decode(msg(KYC_TOPIC, with_(8, new Uint8Array(4_097)))).error).toMatch(/COSE_Key is 1 to 4,096 bytes/);
  });

  it('flags a revocation, and a signature over other bytes than the attestation', () => {
    // The revocation body's seven elements with the attestation's signature: the payload is not this body.
    const spliced = `89${v.kyc.revocationBody.slice(2)}${v.kyc.message.slice(v.kyc.body.length)}`;
    const tx = decode(msg(KYC_TOPIC, spliced));
    expect(tx.kyc?.revocation).toBe(true);
    expect(tx.error).toMatch(/covers other bytes/);
    expect(rowView(tx, []).title).toBe('KYC revocation');
  });
});
