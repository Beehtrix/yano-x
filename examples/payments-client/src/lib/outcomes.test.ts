import { describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import { fromHex, toHex } from './hex';
import { blake2b256, exclusionShapeAccepts, verifyMpfExclusion, verifyMpfInclusion } from './mpf';
import { blockEntryKey, decodeBlockEntry, decodeOutcomeRecord, verifyListPath, verifyOutcomeProof,
  type OutcomeProofView } from './outcomes';

const proofOf = (index: number) => V.receipts[index].response.proof as OutcomeProofView;

describe('outcome proofs (shared vectors with OutcomeProofVerifier)', () => {
  it('verifies every receipt the domain API proved, under the anchored root', () => {
    for (const entry of V.receipts) {
      const verdict = verifyOutcomeProof(entry.response.proof, { source: V.source, lookupKeyHex: entry.intentId },
        V.trustedRoot);
      expect(verdict.valid, verdict.valid ? '' : verdict.reason).toBe(true);
      if (verdict.valid) {
        expect(toHex(verdict.record.lookupKey)).toBe(entry.intentId);
        expect(toHex(verdict.record.body)).toBe(entry.bodyHex);
        expect(verdict.stateHeight).toBe(V.rootHeight);
      }
    }
  });

  it('agrees with the Java verifier on every mutation', () => {
    expect(V.mutations.length).toBeGreaterThan(20);
    for (const mutation of V.mutations) {
      const verdict = verifyOutcomeProof(mutation.proof, mutation.expected, mutation.trustedRoot);
      expect(verdict.valid, `${mutation.name}: ${verdict.valid ? 'accepted' : verdict.reason}`).toBe(mutation.valid);
    }
  });

  it('gives the Java reason for each binding refusal', () => {
    const byName = new Map(V.mutations.map((m) => [m.name, m]));
    for (const name of ['expected source', 'expected lookup key', 'expected height', 'expected ordinal',
      'trusted root', 'record height', 'count', 'state proof wire', 'state height below the record',
      'block entry outcome root', 'block entry of another height']) {
      const mutation = byName.get(name)!;
      const verdict = verifyOutcomeProof(mutation.proof, mutation.expected, mutation.trustedRoot);
      expect(verdict.valid ? '' : verdict.reason, name).toBe(mutation.reason);
    }
  });

  it('accepts the inner-mismatch record generically (the receipt layer refuses it)', () => {
    const m = V.innerMismatch;
    expect(verifyOutcomeProof(m.proof, { source: V.source, lookupKeyHex: m.intentId }, m.trustedRoot).valid)
      .toBe(m.genericValid);
  });

  it('refuses malformed views without throwing', () => {
    const base = proofOf(4);
    const cases: unknown[] = [null, 7, {}, { ...base, merklePath: 'x' }, { ...base, stateHeight: '3' },
      { ...base, recordCborHex: 'zz' }, { ...base, merklePath: [{ side: 'UP', siblingHashHex: '' }] },
      { ...base, merklePath: [{ side: 'PASS_THROUGH', siblingHashHex: '00'.repeat(32) }] }];
    for (const proof of cases) {
      expect(verifyOutcomeProof(proof, { source: V.source, lookupKeyHex: V.receipts[4].intentId }, V.trustedRoot)
        .valid).toBe(false);
    }
    expect(verifyOutcomeProof(base, { source: V.source, lookupKeyHex: V.receipts[4].intentId }, V.trustedRoot,
      'jmt-blake2b256-v1').valid).toBe(false);
    expect(verifyOutcomeProof(base, { source: V.source, lookupKeyHex: V.receipts[4].intentId }, 'ab').valid)
      .toBe(false);
  });

  it('decodes records and block entries strictly, and derives the entry key from the height', () => {
    const base = proofOf(2);
    const record = decodeOutcomeRecord(fromHex(base.recordCborHex));
    expect(record.source).toBe(V.source);
    expect(record.ordinal).toBe(2);
    expect(decodeBlockEntry(fromHex(base.blockEntryCborHex)).outcomeCount).toBe(5);
    expect(() => decodeOutcomeRecord(fromHex(`${base.recordCborHex}00`))).toThrow();
    expect(() => decodeBlockEntry(fromHex(`${base.blockEntryCborHex}00`))).toThrow();
    // ADR-071 D1: "~yano/finalized-block-messages/v1/block/" || u64be(H), for 1, 2^32 and 2^63 - 1.
    const prefix = toHex(new TextEncoder().encode('~yano/finalized-block-messages/v1/block/'));
    expect(toHex(blockEntryKey(1))).toBe(`${prefix}0000000000000001`);
    expect(toHex(blockEntryKey(1n << 32n))).toBe(`${prefix}0000000100000000`);
    expect(toHex(blockEntryKey((1n << 63n) - 1n))).toBe(`${prefix}7fffffffffffffff`);
    expect(() => blockEntryKey(0)).toThrow();
    expect(() => blockEntryKey(1n << 63n)).toThrow();
  });

  it('keeps a leading U+FEFF in the source, so it never equals the source without it', () => {
    // [1, 0, "\uFEFFpayments", h'01', h''] by hand: the text is EF BB BF followed by "payments" (11 bytes).
    const bomSource = `8501006b efbbbf${toHex(new TextEncoder().encode('payments'))}410140`.replace(/ /g, '');
    const record = decodeOutcomeRecord(fromHex(bomSource));
    expect(record.source).toBe('\uFEFFpayments');
    expect(record.source).not.toBe('payments');
    expect(new TextEncoder().encode(record.source).length).toBe(11);
  });

  it('checks the path shape for every ordinal of a five-record block', () => {
    for (let i = 0; i < 5; i++) {
      const proof = proofOf(i);
      const entry = decodeBlockEntry(fromHex(proof.blockEntryCborHex));
      const path = proof.merklePath.map((s) => ({ side: s.side as 'LEFT', sibling: fromHex(s.siblingHashHex) }));
      const hash = blake2b256(fromHex(proof.recordCborHex));
      expect(verifyListPath(hash, i, 5, path, entry.outcomesRoot)).toBe(true);
      expect(verifyListPath(hash, i, 6, path, entry.outcomesRoot)).toBe(false);
      expect(verifyListPath(hash, (i + 1) % 5, 5, path, entry.outcomesRoot)).toBe(false);
    }
  });
});

describe('boundaries (E13, E21, E24)', () => {
  it('keeps entry timestamps as bigint and refuses what Java refuses', () => {
    for (const c of V.boundaries.outcomes) {
      const verdict = verifyOutcomeProof(c.proof, { source: V.source, lookupKeyHex: c.lookupKeyHex }, c.trustedRoot);
      expect(verdict.valid, `${c.name}: ${verdict.valid ? '' : verdict.reason}`).toBe(c.valid);
      if (verdict.valid) expect(typeof verdict.entry.timestampMs).toBe('bigint');
    }
    const at = V.boundaries.outcomes.find((c) => c.name === 'block time 9007199254740993')!;
    const verdict = verifyOutcomeProof(at.proof, { source: V.source, lookupKeyHex: at.lookupKeyHex }, at.trustedRoot);
    expect(verdict.valid && verdict.entry.timestampMs).toBe(9007199254740993n);
  });

  it('agrees with Java on an untagged step and on each exclusion shape rule', () => {
    for (const c of V.boundaries.mpf) {
      const root = fromHex(c.rootHex);
      const valid = c.valueHex === null ? verifyMpfExclusion(root, fromHex(c.keyHex), fromHex(c.wireHex))
        : verifyMpfInclusion(root, fromHex(c.keyHex), fromHex(c.valueHex), fromHex(c.wireHex));
      expect(valid, c.name).toBe(c.valid);
      if (c.valueHex === null) {
        // Only the shape rule tells the crafted cases from their controls: the folded root is right in both.
        expect(exclusionShapeAccepts(fromHex(c.wireHex), fromHex(c.keyHex)), c.name).toBe(c.valid);
      }
    }
  });

  it('refuses oversized fields before decoding them', () => {
    const base = proofOf(4);
    const expected = { source: V.source, lookupKeyHex: V.receipts[4].intentId };
    const steps = Array.from({ length: 21 }, () => ({ side: 'PASS_THROUGH', siblingHashHex: '' }));
    for (const proof of [{ ...base, merklePath: steps }, { ...base, stateProofWireHex: 'ab'.repeat(1024 * 1024 + 1) },
      { ...base, recordCborHex: 'ab'.repeat(17 * 1024) }, { ...base, count: 1_048_577 }, { ...base, count: 0 },
      { ...base, blockEntryCborHex: 'ab'.repeat(200) }, { ...base, stateRootHex: `${base.stateRootHex}00` },
      { ...base, merklePath: [{ side: 'LEFT', siblingHashHex: 'ab'.repeat(33) }] }]) {
      expect(verifyOutcomeProof(proof, expected, V.trustedRoot).valid).toBe(false);
    }
  });
});

describe('MPF proofs', () => {
  it('agrees with AppChainProofVerifier on inclusion and absence proofs', () => {
    for (const c of V.mpf.cases) {
      const root = fromHex(c.rootHex);
      const valid = c.valueHex === null ? verifyMpfExclusion(root, fromHex(c.keyHex), fromHex(c.wireHex))
        : verifyMpfInclusion(root, fromHex(c.keyHex), fromHex(c.valueHex), fromHex(c.wireHex));
      expect(valid, c.name).toBe(c.valid);
    }
  });

  it('verifies the block entry inclusion at the derived key and refuses its absence', () => {
    const proof = proofOf(0);
    const root = fromHex(V.trustedRoot);
    const key = blockEntryKey(decodeOutcomeRecord(fromHex(proof.recordCborHex)).height);
    const value = fromHex(proof.blockEntryCborHex);
    const wire = fromHex(proof.stateProofWireHex);
    expect(verifyMpfInclusion(root, key, value, wire)).toBe(true);
    expect(verifyMpfInclusion(root, key, value.slice(0, -1), wire)).toBe(false);
    expect(verifyMpfInclusion(root, blockEntryKey(9), value, wire)).toBe(false);
    expect(verifyMpfExclusion(root, key, wire)).toBe(false);
    // Each byte of the wire matters, and nothing throws.
    for (let i = 0; i < wire.length; i++) {
      const bad = wire.slice();
      bad[i] ^= 0x40;
      expect(verifyMpfInclusion(root, key, value, bad)).toBe(false);
    }
  });
});
