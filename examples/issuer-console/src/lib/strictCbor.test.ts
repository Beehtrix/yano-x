import { describe, expect, it } from 'vitest';
import { W1 } from '../test/fixtures';
import { signDataWith } from '../test/testWallet';
import { V } from '../test/vectors';
import { checkSignature } from './cose';
import { fromHex } from './hex';
import { strictDecode } from './strictCbor';

const body = fromHex(V.signed.body);

/** Rejection vectors for the rules of the ledger's StrictCbor (walletauth/internal/StrictCbor.java). */
describe('the strict COSE reader (StrictCbor rules)', () => {
  const cases: [string, string, RegExp][] = [
    ['indefinite-length map', 'bf0101ff', /indefinite length/],
    ['indefinite-length bytes', '5f4101ff', /indefinite length/],
    ['duplicate integer key', 'a201010102', /duplicate map key 1/],
    ['duplicate text key', 'a2616101616102', /duplicate map key a/],
    ['a map key that is bytes', 'a14101 01'.replace(' ', ''), /map key must be an integer or text/],
    ['a tag below the root', '81d81801', /tags are only allowed at the root/],
    ['a tag at the root when not allowed', 'd81201', /tags are only allowed at the root/],
    ['reserved additional information', '1c', /reserved additional information/],
    ['the simple value undefined', 'f7', /unsupported simple value/],
    ['a one-byte simple value', 'f820', /unsupported simple value/],
    ['trailing bytes', '0101', /trailing bytes/],
    ['invalid UTF-8', '62c328', /invalid UTF-8/],
    ['nesting deeper than 8', '818181818181818101', /nesting too deep/],
    ['an empty input', '', /input empty/],
  ];
  for (const [name, hex, error] of cases) {
    it(`refuses ${name}`, () => expect(() => strictDecode(fromHex(hex))).toThrow(error));
  }

  it('accepts what the ledger accepts: 1 and -1 as different keys, a root tag where allowed, floats opaque', () => {
    expect(strictDecode(fromHex('a20101200a')).kind).toBe('map');
    expect(strictDecode(fromHex('d81280'), true).kind).toBe('tag');
    expect(strictDecode(fromHex('f93c00'))).toEqual({ kind: 'simple', value: 25 });
    expect(() => strictDecode(fromHex(`9f${'01'.repeat(1)}ff`))).toThrow(/indefinite/);
    // 513 items is over the bound.
    expect(() => strictDecode(fromHex(`99 0200 ${'00'.repeat(512)}`.replace(/ /g, '')))).toThrow(/too many items/);
  });

  it('refuses a signature whose COSE_Key or COSE_Sign1 breaks the rules, before any other check', async () => {
    const { signature, key } = await signDataWith(W1, body);
    // A COSE_Key with kty twice.
    const doubled = `a5 01 01 01 01`.replace(/ /g, '') + key.slice(4);
    await expect(checkSignature(signature, doubled, body, 0)).rejects.toThrow(/duplicate map key/);
    // The same COSE_Sign1 with an indefinite-length unprotected header.
    const at = signature.indexOf('a058');
    const indefinite = `${signature.slice(0, at)}bfff${signature.slice(at + 2)}`;
    expect(indefinite.length).toBe(signature.length + 2);
    await expect(checkSignature(indefinite, key, body, 0)).rejects.toThrow(/indefinite length/);
    expect(strictDecode(fromHex(key)).kind).toBe('map');
  });
});

describe('text as Java decodes it (W5)', () => {
  it('keeps a leading U+FEFF, so a BOM-prefixed "address" label is not the address and is refused', async () => {
    expect(strictDecode(fromHex('64efbbbf61'))).toEqual({ kind: 'text', value: '﻿a' });
    const { signature, key } = await signDataWith(W1, body);
    // The protected header {1: -8, "address": …} with the label written as U+FEFF "address" (3 more bytes).
    const header = 'a201276761646472657373';
    const at = signature.indexOf(header);
    const length = parseInt(signature.slice(at - 2, at), 16);
    const bom = `${signature.slice(0, at - 2)}${(length + 3).toString(16).padStart(2, '0')}a201276aefbbbf`
      + `61646472657373${signature.slice(at + header.length)}`;
    await expect(checkSignature(bom, key, body, 0)).rejects.toThrow(/unexpected protected header label/);
  });
});
