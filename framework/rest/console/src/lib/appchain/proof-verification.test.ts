import { describe, expect, it } from 'vitest';
import { assessProofBinding, parseProofEnvelope } from './proof-verification';

const proof = {
  key: '00',
  chainId: 'orders',
  committedHeight: 7,
  stateRoot: '11'.repeat(32),
  proofWireHex: '8200',
  valueHex: ''
};

describe('proof envelope verification model', () => {
  it('accepts bounded inclusion and exclusion envelopes', () => {
    expect(parseProofEnvelope(JSON.stringify(proof))).toEqual(proof);
    const { valueHex: ignored, ...exclusion } = proof;
    expect(ignored).toBe('');
    expect(parseProofEnvelope(JSON.stringify(exclusion)).valueHex).toBeUndefined();
  });

  it('rejects malformed identity and unbounded wire before verification', () => {
    expect(() => parseProofEnvelope(JSON.stringify({ ...proof, key: 'AA' }))).toThrow('key');
    expect(() => parseProofEnvelope(JSON.stringify({ ...proof, stateRoot: '00' }))).toThrow('root');
    expect(() => parseProofEnvelope(JSON.stringify({
      ...proof, proofWireHex: '00'.repeat(1024 * 1024 + 1)
    }))).toThrow('bounded');
  });

  it('accepts finality certificate schemes 0 and 1 only (ADR-068 D5)', () => {
    const signatures = [{ signer: '22'.repeat(32), signature: '33'.repeat(64) }];
    const two = [...signatures, { signer: '44'.repeat(32), signature: '33'.repeat(64) }];
    const block = { view: 2 };
    expect(parseProofEnvelope(JSON.stringify({
      ...proof, block, finalityCertificate: { scheme: 1, view: 3, signatures: two }
    })).finalityCertificate?.signatures).toHaveLength(2);
    for (const [envelopeBlock, finalityCertificate] of [
      [block, { scheme: 1, view: 3, signatures: [...two].reverse() }],
      [block, { scheme: 1, view: 3, signatures: [two[0], two[0]] }],
      [{}, { scheme: 1, view: 3, signatures }],
      [{ view: '2' }, { scheme: 1, view: 3, signatures }],
      [block, { scheme: 0, signatures: [{ signer: '22', signature: '33'.repeat(64) }] }],
      [block, { scheme: 0, signatures: [{ signer: '22'.repeat(32), signature: '33'.repeat(63) }] }],
      [block, { scheme: 0, signatures: [] }],
      [block, { scheme: 0, signatures: Array.from({ length: 33 }, () => signatures[0]) }]
    ] as const) {
      expect(() => parseProofEnvelope(JSON.stringify({ ...proof, block: envelopeBlock, finalityCertificate })))
        .toThrow('certificate');
    }
    expect(parseProofEnvelope(JSON.stringify({
      ...proof, block, finalityCertificate: { scheme: 0, signatures }
    })).finalityCertificate?.scheme).toBe(0);
    expect(parseProofEnvelope(JSON.stringify({
      ...proof, block, finalityCertificate: { scheme: 1, view: 3, signatures }
    })).finalityCertificate?.view).toBe(3);
    for (const finalityCertificate of [
      { scheme: 2, signatures },
      { scheme: '1', view: 3, signatures },
      { signatures },
      { scheme: 0, view: 3, signatures },
      { scheme: 1, signatures },
      { scheme: 1, view: 2, signatures },
      { scheme: 1, view: 0, signatures }
    ]) {
      expect(() => parseProofEnvelope(JSON.stringify({ ...proof, block, finalityCertificate })))
        .toThrow('certificate');
    }
  });

  it('keeps mathematical verification separate from root and height binding', () => {
    expect(assessProofBinding(proof, proof.stateRoot, 7))
      .toEqual({ rootMatches: true, heightMatches: true });
    expect(assessProofBinding(proof, '22'.repeat(32), 8))
      .toEqual({ rootMatches: false, heightMatches: false });
    expect(assessProofBinding(proof, proof.stateRoot))
      .toEqual({ rootMatches: true, heightMatches: undefined });
  });
});
