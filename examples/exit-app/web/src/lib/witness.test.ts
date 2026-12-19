import { describe, expect, it } from 'vitest';
import { cbor, map, tag } from '../test/cborenc';
import { encodeTx, exitClaim, FAKE_VKEY, walletWitnessSet, wallet, deployment } from '../test/txfixture';
import { arrayElementSpans } from './cbor';
import { fromHex, toHex } from './hex';
import { ownershipOf } from './ownership';
import { decodeTransaction } from './txdecode';
import { mergeWitnesses, txIdOf, unexpectedSigners } from './witness';

describe('merging the wallet\'s signatures', () => {
  it('keeps the body and the builder\'s witness entries byte for byte and adds only key 0', () => {
    const { tx, txId } = encodeTx(exitClaim());
    const walletSet = cbor(map([0, tag(258, [[FAKE_VKEY, fromHex('22'.repeat(64))]])], [1, []]));
    const signed = mergeWitnesses(tx, walletSet);
    const unsignedSpans = arrayElementSpans(tx).spans;
    const signedSpans = arrayElementSpans(signed).spans;
    expect(toHex(signed.slice(...signedSpans[0]))).toBe(toHex(tx.slice(...unsignedSpans[0])));
    expect(txIdOf(signed)).toBe(txId);
    const builderEntry = toHex(tx.slice(unsignedSpans[1][0] + 1, unsignedSpans[1][1]));
    const witness = toHex(signed.slice(...signedSpans[1]));
    // {0: wallet vkeys, 5: builder redeemers}: a two-entry map; the wallet's native-script entry is not taken.
    expect(witness.startsWith('a200d90102')).toBe(true);
    expect(witness.endsWith(builderEntry)).toBe(true);
    expect(toHex(signed.slice(...signedSpans[2]))).toBe('f5');
  });

  it('refuses a builder witness set that already has key signatures', () => {
    const parts = { ...exitClaim(), witnesses: [[0, []], ...exitClaim().witnesses] as never };
    expect(() => mergeWitnesses(encodeTx(parts).tx, walletWitnessSet())).toThrow(/already has key signatures/);
  });

  it('refuses a wallet answer without signatures', () => {
    expect(() => mergeWitnesses(encodeTx(exitClaim()).tx, cbor(map()))).toThrow(/no key signature/);
  });
});

describe('the keys the wallet signed with', () => {
  const body = decodeTransaction(toHex(encodeTx(exitClaim()).tx)).body;
  const ownership = ownershipOf(wallet(), 0, deployment().plbScriptHashes);

  it('accepts the key of the spent wallet input', () => {
    expect(unexpectedSigners(walletWitnessSet(), body, ownership)).toEqual([]);
  });

  it('refuses a key the transaction does not need', () => {
    const other = walletWitnessSet(fromHex('33'.repeat(32)));
    expect(unexpectedSigners(other, body, ownership)[0]).toMatch(/does not need/);
  });
});
