import { describe, expect, it } from 'vitest';
import { V } from '../test/vectors';
import { encode } from './cbor';
import { fromHex, toHex } from './hex';
import {
  actionJson, authority, decodeBody, decodeCommand, encodeBody, encodeCommand, reasonHash, type IssuerAction
} from './issuer';

const A = '11'.repeat(28);
const B = '22'.repeat(28);
const keys = V.authority.keys;
const body = (action: IssuerAction) => toHex(encodeBody({ domainId: V.domainId, vaultId: V.vaultId, action,
  commandId: V.commandId, notAfterMs: BigInt(V.notAfterMs) }));

describe('IssuerBodyV1, byte for byte as the Java contracts encode it', () => {
  const cases: [keyof typeof V.bodies, IssuerAction][] = [
    ['FREEZE_ACCOUNT', { type: 'FREEZE_ACCOUNT', account: A, reasonHash: V.reasonHash }],
    ['UNFREEZE_ACCOUNT', { type: 'UNFREEZE_ACCOUNT', account: A }],
    ['FORCED_TRANSFER', { type: 'FORCED_TRANSFER', from: A, to: B, amount: (1n << 64n) - 1n, reasonHash: V.reasonHash }],
    ['FORCED_TRANSFER_SMALL', { type: 'FORCED_TRANSFER', from: A, to: B, amount: 25n, reasonHash: V.reasonHash }],
    // Keys given out of order are put in canonical order, as AssetControlsV1.Authority does.
    ['ROTATE_ADMIN', { type: 'ROTATE_ADMIN', newAdmin: { threshold: 2, keys: [keys[2], keys[0], keys[1]] } }],
    ['SET_ROLE', { type: 'SET_ROLE', role: 'FORCED_TRANSFER', holder: { threshold: 2, keys } }],
    ['SET_ROLE_CLEAR', { type: 'SET_ROLE', role: 'PAUSER', holder: null }],
    ['PAUSE_TRANSFERS', { type: 'PAUSE_TRANSFERS', paused: true, reasonHash: V.reasonHash }],
    ['RESUME_TRANSFERS', { type: 'PAUSE_TRANSFERS', paused: false, reasonHash: V.reasonHash }],
    // Verifiers given out of order are put in canonical order.
    ['SET_KYC_POLICY', { type: 'SET_KYC_POLICY', policy: { requireSender: true, requireReceiver: false,
      verifiers: [V.wallets[1].keyHash, V.wallets[0].keyHash] } }],
  ];
  for (const [name, action] of cases) {
    it(`encodes and decodes ${name}`, () => {
      expect(body(action)).toBe(V.bodies[name]);
      const decoded = decodeBody(fromHex(V.bodies[name]));
      expect(decoded).toMatchObject({ domainId: V.domainId, vaultId: V.vaultId, commandId: V.commandId,
        notAfterMs: BigInt(V.notAfterMs) });
      expect(toHex(encodeBody(decoded))).toBe(V.bodies[name]);
    });
  }

  it('assembles the signed command exactly as IssuerCommandV1.assemble, and decodes it back', () => {
    const signatures = V.signed.signatures.map((entry, i) => ({ keyHash: V.wallets[i].keyHash,
      coseSign1Hex: entry.coseSign1, coseKeyHex: entry.coseKey }));
    expect(toHex(encodeCommand(fromHex(V.signed.body), signatures))).toBe(V.signed.message);
    const decoded = decodeCommand(fromHex(V.signed.message));
    expect(decoded.bodyHex).toBe(V.signed.body);
    expect(decoded.signatures).toEqual(signatures);
  });

  it('refuses what the ledger refuses to decode or encode', () => {
    expect(() => authority(0, [A])).toThrow(/threshold/);
    expect(() => authority(2, [A])).toThrow(/threshold/);
    expect(() => authority(1, [A, A])).toThrow(/once/);
    expect(() => authority(1, Array.from({ length: 9 }, (_, i) => i.toString(16).padStart(2, '0').repeat(28))))
      .toThrow(/1 to 8 keys/);
    expect(() => body({ type: 'SET_KYC_POLICY', policy: { requireSender: true, requireReceiver: true,
      verifiers: [A, A] } })).toThrow(/once/);
    expect(() => encodeBody({ domainId: V.domainId, vaultId: V.vaultId, commandId: V.commandId, notAfterMs: 1n << 63n,
      action: { type: 'UNFREEZE_ACCOUNT', account: A } })).toThrow(/notAfterMs/);
    expect(() => body({ type: 'FREEZE_ACCOUNT', account: 'ab', reasonHash: V.reasonHash })).toThrow(/28 bytes/);
    // A body with keys out of canonical order, or trailing bytes, does not decode.
    const unsorted = V.bodies.ROTATE_ADMIN.replace(keys[0], 'ff'.repeat(28));
    expect(() => decodeBody(fromHex(unsorted))).toThrow(/canonical/);
    expect(() => decodeBody(fromHex(V.bodies.UNFREEZE_ACCOUNT + '00'))).toThrow();
    expect(() => decodeBody(fromHex(V.bodies.UNFREEZE_ACCOUNT.replace('8201581c', '8209581c')))).toThrow();
    const twoSignaturesOneKey = V.signed.signatures.map((entry) => ({ keyHash: V.wallets[0].keyHash,
      coseSign1Hex: entry.coseSign1, coseKeyHex: entry.coseKey }));
    expect(() => encodeCommand(fromHex(V.signed.body), twoSignaturesOneKey)).toThrow(/at most once/);
  });

  it('matches the contracts\' wire limits on the boundary vectors', () => {
    for (const [name, vector] of Object.entries(V.boundaries)) {
      if (vector.decodes) {
        expect(toHex(encodeBody(decodeBody(fromHex(vector.bodyHex)))), name).toBe(vector.bodyHex);
      } else {
        expect(() => decodeBody(fromHex(vector.bodyHex)), name).toThrow();
      }
    }
    // A zero amount decodes, as in Java; the console refuses to compose one (BAD_AMOUNT, flows.ts).
    expect(decodeBody(fromHex(V.boundaries.forcedTransferZeroAmount.bodyHex)).action).toMatchObject({ amount: 0n });
    expect(decodeBody(fromHex(V.boundaries.notAfterLongMax.bodyHex)).notAfterMs).toBe((1n << 63n) - 1n);
  });

  it('gives the node encoder the JSON ControlsJson.parseAction reads', () => {
    expect(actionJson({ type: 'FORCED_TRANSFER', from: A, to: B, amount: 25n, reasonHash: V.reasonHash }))
      .toEqual({ type: 'FORCED_TRANSFER', from: A, to: B, amount: '25', reasonHash: V.reasonHash });
    expect(actionJson({ type: 'SET_ROLE', role: 'PAUSER', holder: null })).toEqual({ type: 'SET_ROLE', role: 'PAUSER',
      holder: null });
  });

  it('hashes the reason text with blake2b-256; only the hash is in the body', () => {
    expect(reasonHash('')).toBe('0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8');
    const hash = reasonHash('Court order 2026/117');
    const bytes = body({ type: 'FREEZE_ACCOUNT', account: A, reasonHash: hash });
    expect(bytes).toContain(hash);
    expect(bytes).not.toContain(toHex(new TextEncoder().encode('Court order')));
  });

  it('enforces IssuerCommandV1\'s envelope limits both ways (W6)', () => {
    const signatures = V.signed.signatures.map((entry, i) => ({ keyHash: V.wallets[i].keyHash,
      coseSign1Hex: entry.coseSign1, coseKeyHex: entry.coseKey }));
    const body = fromHex(V.signed.body);
    // One key in two cases is still one key.
    expect(() => encodeCommand(body, [signatures[0], { ...signatures[1], keyHash: signatures[0].keyHash.toUpperCase() }]))
      .toThrow(/at most once/);
    expect(() => encodeCommand(body, [{ ...signatures[0], coseKeyHex: '' }])).toThrow(/1-4096 bytes/);
    expect(() => encodeCommand(body, [{ ...signatures[0], coseSign1Hex: '00'.repeat(4_097) }])).toThrow(/1-4096 bytes/);
    expect(encodeCommand(body, [{ ...signatures[0], coseSign1Hex: '00'.repeat(4_096) }]).length).toBeGreaterThan(4_096);
    // 16 signatures of 4,096-byte parts is over 65,536 bytes.
    const big = Array.from({ length: 16 }, (_, i) => ({ keyHash: i.toString(16).padStart(2, '0').repeat(28),
      coseSign1Hex: '00'.repeat(4_096), coseKeyHex: '00'.repeat(4_096) }));
    expect(() => encodeCommand(body, big)).toThrow(/at most 65536 bytes/);
    expect(() => decodeCommand(new Uint8Array(65_537))).toThrow(/at most 65536 bytes/);
    // The same limits when decoding: two entries for one key, an empty part.
    const spliced = (entries: string) => fromHex(`82${V.signed.body}${entries}`);
    const entry = (key: string, sign1: string, coseKey: string) => toHex(encode([fromHex(key), fromHex(sign1),
      fromHex(coseKey)]));
    expect(() => decodeCommand(spliced(`82${entry(V.wallets[0].keyHash, signatures[0].coseSign1Hex,
      signatures[0].coseKeyHex)}${entry(V.wallets[0].keyHash, signatures[1].coseSign1Hex, signatures[1].coseKeyHex)}`)))
      .toThrow(/at most once/);
    expect(() => decodeCommand(spliced(`81${entry(V.wallets[0].keyHash, signatures[0].coseSign1Hex, '')}`)))
      .toThrow(/1-4096 bytes/);
  });
});
