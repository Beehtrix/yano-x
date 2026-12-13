/**
 * Puts the wallet's key signatures into the builder's transaction without touching anything else (A6). The body
 * bytes stay exactly as built (the transaction id is their hash) and the builder's witness-set entries (redeemers,
 * datums, scripts) are copied byte for byte, since the script data hash in the body commits to them. Only key 0
 * (vkey witnesses) is taken from the wallet's signTx result.
 *
 * Adapted from examples/payments-client/src/lib/tx.ts (assembleSignedTx), which only fills an empty witness set.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { arrayElementSpans, concat, head, mapEntrySpans, read, type Item } from './cbor';
import { paymentKeyHash } from './address';
import { equalBytes, toHex } from './hex';
import type { Ownership } from './ownership';
import type { TxBody } from './txdecode';

function vkeyEntry(walletWitnessSet: Uint8Array): { bytes: Uint8Array; vkeys: Uint8Array[] } {
  const parsed = read(walletWitnessSet, 0);
  if (parsed.end !== walletWitnessSet.length || parsed.item.kind !== 'map') {
    throw new Error('the wallet returned something other than a witness set');
  }
  const spans = mapEntrySpans(walletWitnessSet).entries;
  const index = spans.findIndex(({ key }) => key.kind === 'uint' && key.value === 0n);
  if (index < 0) throw new Error('the wallet returned no key signature');
  let list: Item = parsed.item.entries[index][1];
  if (list.kind === 'tag' && list.tag === 258n) list = list.item;
  if (list.kind !== 'array' || list.items.length === 0) throw new Error('the wallet returned no key signature');
  const vkeys = list.items.map((witness) => {
    if (witness.kind !== 'array' || witness.items.length !== 2 || witness.items[0].kind !== 'bytes'
      || witness.items[0].value.length !== 32 || witness.items[1].kind !== 'bytes'
      || witness.items[1].value.length !== 64) {
      throw new Error('the wallet returned a malformed key signature');
    }
    return witness.items[0].value;
  });
  return { bytes: walletWitnessSet.slice(spans[index].start, spans[index].end), vkeys };
}

/**
 * A7: the keys the wallet signed with are keys of the wallet inputs (and collateral) the transaction spends, or its
 * required signers. Returns the problems, empty when every key is expected.
 */
export function unexpectedSigners(walletWitnessSet: Uint8Array, body: TxBody, ownership: Ownership): string[] {
  const allowed = new Set<string>(body.requiredSigners);
  for (const input of [...body.inputs, ...body.collateral]) {
    const out = ownership.utxos.get(input);
    const key = out ? paymentKeyHash(out.address) : null;
    if (key) allowed.add(key);
  }
  return vkeyEntry(walletWitnessSet).vkeys
    .map((vkey) => toHex(blake2b(vkey, { dkLen: 28 })))
    .filter((hash) => !allowed.has(hash))
    .map((hash) => `the wallet signed with key ${hash}, which this transaction does not need`);
}

export function mergeWitnesses(unsignedTx: Uint8Array, walletWitnessSet: Uint8Array): Uint8Array {
  const { headerEnd, spans } = arrayElementSpans(unsignedTx);
  if (spans.length !== 4) throw new Error('a transaction is a 4-element array');
  const [start, end] = spans[1];
  const builder = mapEntrySpans(unsignedTx, start);
  if (builder.end !== end) throw new Error('the builder\'s witness set is malformed');
  for (const { key } of builder.entries) {
    if (key.kind === 'uint' && key.value <= 2n) {
      throw new Error('the builder\'s witness set already has key signatures, native scripts or bootstrap witnesses');
    }
  }
  const vkeys = vkeyEntry(walletWitnessSet).bytes;
  const entries = builder.entries.map((entry) => unsignedTx.slice(entry.start, entry.end));
  const witnessSet = concat(head(5, BigInt(entries.length + 1)), vkeys, ...entries);
  const signed = concat(unsignedTx.slice(0, headerEnd), unsignedTx.slice(spans[0][0], spans[0][1]), witnessSet,
    unsignedTx.slice(end));
  const after = arrayElementSpans(signed).spans[0];
  if (!equalBytes(signed.slice(after[0], after[1]), unsignedTx.slice(spans[0][0], spans[0][1]))) {
    throw new Error('the body changed while adding signatures');
  }
  return signed;
}

/** blake2b-256 of the body of a (signed or unsigned) transaction. */
export function txIdOf(tx: Uint8Array): string {
  const [start, end] = arrayElementSpans(tx).spans[0];
  return toHex(blake2b(tx.slice(start, end), { dkLen: 32 }));
}
