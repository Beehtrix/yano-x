// @vitest-environment jsdom
import { afterEach, describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import { encode } from './cbor';
import { fromHex, toHex } from './hex';
import { claimReserved, decodeClaimLeaf, depositShaped, envelopeMismatch, holds, loadSavedProofs, MAX_SAVED_BYTES,
  namesKey, paysKey, storeSavedProofs, supersedes, type ProofEnvelope, type SavedProofs } from './proofsave';

const present = V.mpf.cases.filter((c) => c.valid && c.valueHex !== null);
const absent = V.mpf.cases.filter((c) => c.valid && c.valueHex === null);
const HOLDER = 'ab'.repeat(28);

function envelope(c: (typeof V.mpf.cases)[number]): ProofEnvelope {
  return { key: c.keyHex, presence: c.valueHex === null ? 'ABSENT' : 'PRESENT', valueHex: c.valueHex,
    committedHeight: V.rootHeight, stateRoot: c.rootHex, proofWireHex: c.wireHex };
}

function saved(height: number, root: string, complete: boolean, frozen = false, keys = 1): SavedProofs {
  const proofs: Record<string, ProofEnvelope> = {};
  for (let i = 0; i < keys; i++) proofs[`0${i}`] = envelope(present[0]);
  return { version: 1, mode: 'ANCHORED', height, stateRoot: root, proofs, claims: {}, requests: {},
    source: 'payments-client', chainId: 'c', accountIds: ['a'], frozen, complete, anchor: {}, savedAtMs: 0, notes: [] };
}

afterEach(() => localStorage.clear());

describe('exit proof saving: the pure rules', () => {
  it('recognises deposit-shaped datums (Plutus constructor 0) and datums naming the holder', () => {
    expect(depositShaped(`d8799f581c${HOLDER}ff`)).toBe(true);
    expect(depositShaped('d87980')).toBe(true);
    expect(depositShaped('d866820080')).toBe(true);
    expect(depositShaped('d87a80')).toBe(false);
    expect(depositShaped('d866820180')).toBe(false);
    expect(depositShaped(null)).toBe(false);
    expect(depositShaped('zz')).toBe(false);
    expect(namesKey(`d8799f581c${HOLDER}ff`, [HOLDER])).toBe(true);
    expect(namesKey(`d8799f581c${'cd'.repeat(28)}ff`, [HOLDER])).toBe(false);
  });

  it('treats a vault as held only while one of its amounts is non-zero (P5-1)', () => {
    expect(holds({ available: '0', minAdaCredit: '0', reserved: '0', reservedMinAda: '0' })).toBe(false);
    for (const field of ['available', 'minAdaCredit', 'reserved', 'reservedMinAda']) {
      expect(holds({ available: '0', minAdaCredit: '0', reserved: '0', reservedMinAda: '0', [field]: '1' }), field)
        .toBe(true);
    }
  });

  it('matches claims to the holder\'s key as UserExits.paysKey does, and reads their status', () => {
    const enterprise = fromHex(`60${HOLDER}`);
    expect(paysKey(enterprise, HOLDER, 0)).toBe(true);
    expect(paysKey(enterprise, HOLDER, 1)).toBe(false);
    expect(paysKey(fromHex(`70${HOLDER}`), HOLDER, 0)).toBe(false);
    expect(paysKey(fromHex(`00${HOLDER}${'11'.repeat(28)}`), HOLDER, 0)).toBe(true);
    const id = '66'.repeat(32);
    const leaf = toHex(encode([1, fromHex(id), fromHex('77'.repeat(32)), 0, [5], 0, enterprise, 9, 10]));
    expect(decodeClaimLeaf(leaf)).toMatchObject({ claimId: id, vaultId: '77'.repeat(32) });
    expect(claimReserved(toHex(encode([1, fromHex(id), 0, 9, new Uint8Array(0), 0])), id)).toBe(true);
    expect(claimReserved(toHex(encode([1, fromHex(id), 1, 9, fromHex('aa'.repeat(32)), 11])), id)).toBe(false);
    expect(claimReserved(toHex(encode([1, fromHex('67'.repeat(32)), 0, 9, new Uint8Array(0), 0])), id)).toBe(false);
  });

  it('binds each envelope to its key, the target height and root, bounded before decoding (E21)', () => {
    const target = { height: V.rootHeight, stateRoot: V.trustedRoot };
    const good = envelope(present[0]);
    expect(envelopeMismatch(good, present[0].keyHex, target)).toBeNull();
    expect(envelopeMismatch(good, present[1].keyHex, target)).toMatch(/another key/);
    expect(envelopeMismatch({ ...good, committedHeight: 1 }, good.key, target)).toMatch(/height/);
    expect(envelopeMismatch({ ...good, stateRoot: '00'.repeat(32) }, good.key, target)).toMatch(/another root/);
    expect(envelopeMismatch({ ...good, presence: 'ABSENT' }, good.key, target)).toMatch(/absence proof fails/);
    expect(envelopeMismatch(envelope(absent[0]), absent[0].keyHex, target)).toBeNull();
    expect(envelopeMismatch({ ...good, proofWireHex: 'ab'.repeat(1024 * 1024 + 1) }, good.key, target))
      .toMatch(/malformed/);
    expect(envelopeMismatch({ ...good, valueHex: 'XY' }, good.key, target)).toMatch(/malformed/);
  });
});

describe('exit proof saving: which set is kept (E9, E10, P5-7)', () => {
  const A = 'aa'.repeat(32);
  const B = 'bb'.repeat(32);

  it('compares height and root, and never replaces a frozen set', () => {
    expect(supersedes(saved(10, A, true), null)).toBe(true);
    expect(supersedes(saved(11, B, true), saved(10, A, true))).toBe(true);
    expect(supersedes(saved(10, B, true), saved(10, A, true))).toBe(true);
    expect(supersedes(saved(10, A, true), saved(10, A, true))).toBe(false);
    expect(supersedes(saved(10, A, true, false, 2), saved(10, A, true))).toBe(true);
    expect(supersedes(saved(9, B, true), saved(10, A, true))).toBe(false);
    expect(supersedes(saved(20, B, true), saved(10, A, true, true))).toBe(false);
    expect(supersedes(saved(10, A, true, true, 2), saved(10, A, true, true))).toBe(true);
  });

  it('keeps a partial set apart: it never replaces the last complete one, and a complete one clears it', () => {
    storeSavedProofs(saved(10, A, true), 'a');
    storeSavedProofs(saved(11, B, false), 'a');
    let stored = loadSavedProofs('c', 'a');
    expect(stored.complete?.height).toBe(10);
    expect(stored.partial?.height).toBe(11);
    storeSavedProofs(saved(11, B, true), 'a');
    stored = loadSavedProofs('c', 'a');
    expect(stored.complete?.height).toBe(11);
    expect(stored.partial).toBeNull();
  });

  it('never lets a late, older run overwrite a newer stored set', () => {
    expect(storeSavedProofs(saved(11, B, true), 'a')).toBe(true);
    expect(storeSavedProofs(saved(10, A, true), 'a')).toBe(false);
    expect(loadSavedProofs('c', 'a').complete?.height).toBe(11);
    expect(storeSavedProofs(saved(11, B, true), 'a')).toBe(false);
    expect(storeSavedProofs(saved(11, B, true, false, 3), 'a')).toBe(true);
    storeSavedProofs(saved(12, A, true, true), 'a');
    expect(storeSavedProofs(saved(13, B, false), 'a')).toBe(false);
  });

  it('refuses a set larger than the browser keeps (the caller keeps it in memory and offers Export)', () => {
    // Enough copies of one proof to pass the limit, whatever the vectors' proof size.
    const keys = Math.ceil(MAX_SAVED_BYTES / JSON.stringify(envelope(present[0])).length) + 1;
    expect(() => storeSavedProofs(saved(12, A, true, false, keys), 'a')).toThrow(/more than this browser keeps/);
  });
});
