/**
 * Decodes a Conway transaction as this page needs it to check what a builder returned: every body field that moves
 * value or asks for a signature. It reads the exact bytes (no re-encoding) and keeps the body's byte span, whose
 * blake2b-256 is the transaction id. Field and output shapes follow the Conway CDDL; the decoding style (strict
 * shapes, refusing repeated map keys) follows examples/payments-client/src/lib/deposit.ts.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { arrayElementSpans, firstElementSpan, read, readAll, type Item } from './cbor';
import { fromHex, toHex } from './hex';
import { emptyValue, LOVELACE, unitOf, type Value } from './value';

export class DecodeError extends Error {}

function fail(reason: string): never {
  throw new DecodeError(reason);
}

export type MapItem = Extract<Item, { kind: 'map' }>;

export interface TxOut {
  address: Uint8Array;
  value: Value;
  datum: { kind: 'hash' | 'inline'; bytes: Uint8Array } | null;
  /** The reference script's bytes (inside #6.24), or null. */
  scriptRef: Uint8Array | null;
  format: 'legacy' | 'post-alonzo';
}

export interface Withdrawal {
  rewardAddress: Uint8Array;
  amount: bigint;
}

export interface MintEntry {
  policyId: string;
  assetName: string;
  quantity: bigint;
}

export interface TxBody {
  inputs: string[];
  outputs: TxOut[];
  fee: bigint;
  ttl: bigint | null;
  validityStart: bigint | null;
  certificates: number;
  withdrawals: Withdrawal[];
  auxiliaryDataHash: string | null;
  mint: MintEntry[];
  scriptDataHash: string | null;
  collateral: string[];
  requiredSigners: string[];
  networkId: number | null;
  collateralReturn: TxOut | null;
  totalCollateral: bigint | null;
  referenceInputs: string[];
  votingProcedures: boolean;
  proposalProcedures: boolean;
  treasury: bigint | null;
  donation: bigint | null;
  /** Body keys this decoder does not know. */
  unknownKeys: string[];
}

/** A redeemer's pointer: its purpose tag (0 spend, 1 mint, 2 cert, 3 reward, 4 vote, 5 propose) and index. */
export interface RedeemerPointer {
  tag: number;
  index: number;
}

export interface DecodedTx {
  bodyBytes: Uint8Array;
  body: TxBody;
  witnessSetBytes: Uint8Array;
  /** The builder's redeemers (witness-set key 5), in either Conway form. */
  redeemers: RedeemerPointer[];
  isValid: boolean;
  auxiliaryData: boolean;
}

export const SPEND = 0;

function pointer(tag: Item | undefined, index: Item | undefined, what: string): RedeemerPointer {
  const t = uint(tag, `${what} tag`);
  const i = uint(index, `${what} index`);
  if (t > 5n) fail(`${what} has an unknown tag`);
  if (i > 0xffffffffn) fail(`${what} index is too large`);
  return { tag: Number(t), index: Number(i) };
}

/**
 * The witness set's redeemers: the legacy list [[tag, index, data, ex_units], ...] or the Conway map
 * {[tag, index] => [data, ex_units]}. A repeated pointer is refused.
 */
export function decodeRedeemers(witnessSet: Item): RedeemerPointer[] {
  const item = entry(witnessSet, 5n);
  if (item === undefined) return [];
  const out: RedeemerPointer[] = [];
  if (item.kind === 'array') {
    item.items.forEach((r, i) => {
      if (r.kind !== 'array' || r.items.length !== 4) fail(`redeemer ${i} is not [tag, index, data, ex_units]`);
      out.push(pointer(r.items[0], r.items[1], `redeemer ${i}`));
    });
  } else if (item.kind === 'map') {
    item.entries.forEach(([key, value], i) => {
      if (key.kind !== 'array' || key.items.length !== 2) fail(`redeemer ${i} key is not [tag, index]`);
      if (value.kind !== 'array' || value.items.length !== 2) fail(`redeemer ${i} is not [data, ex_units]`);
      out.push(pointer(key.items[0], key.items[1], `redeemer ${i}`));
    });
  } else {
    fail('the redeemers are neither a list nor a map');
  }
  const seen = new Set<string>();
  for (const { tag, index } of out) {
    const id = `${tag}:${index}`;
    if (seen.has(id)) fail('two redeemers have the same purpose and index');
    seen.add(id);
  }
  return out;
}

/** The ledger's input order (by transaction id bytes, then index): what a spend redeemer's index refers to. */
export function sortedInputs(inputs: string[]): string[] {
  const key = (outpoint: string) => {
    const [tx, ix] = outpoint.split('#');
    return { tx, ix: Number(ix) };
  };
  return [...inputs].sort((a, b) => {
    const x = key(a);
    const y = key(b);
    return x.tx < y.tx ? -1 : x.tx > y.tx ? 1 : x.ix - y.ix;
  });
}

export function uint(item: Item | undefined, what: string): bigint {
  if (!item || item.kind !== 'uint') fail(`${what} is not an unsigned integer`);
  return item.value;
}

function int(item: Item | undefined, what: string): bigint {
  if (!item || (item.kind !== 'uint' && item.kind !== 'nint')) fail(`${what} is not an integer`);
  return item.value;
}

export function bytes(item: Item | undefined, what: string, length?: number): Uint8Array {
  if (!item || item.kind !== 'bytes') fail(`${what} is not a byte string`);
  if (length !== undefined && item.value.length !== length) fail(`${what} is not ${length} bytes`);
  return item.value;
}

/** Refuses a map that repeats a key: a lookup reads only the first copy, so a second would go unchecked. */
export function uniqueKeys(map: MapItem, what: string): void {
  const seen = new Set<string>();
  for (const [key] of map.entries) {
    let id: string;
    if (key.kind === 'uint') id = `u${key.value}`;
    else if (key.kind === 'nint') id = `n${key.value}`;
    else if (key.kind === 'bytes') id = `b${toHex(key.value)}`;
    else fail(`${what} has a key that is neither an integer nor bytes`);
    if (seen.has(id)) fail(`${what} repeats a key`);
    seen.add(id);
  }
}

export function entry(map: Item, key: bigint): Item | undefined {
  if (map.kind !== 'map') return undefined;
  return map.entries.find(([k]) => k.kind === 'uint' && k.value === key)?.[1];
}

function asMap(item: Item | undefined, what: string): MapItem {
  if (!item || item.kind !== 'map') fail(`${what} is not a map`);
  uniqueKeys(item, what);
  return item;
}

/** A Conway set: a plain array or the same array under tag 258. */
function setItems(item: Item | undefined, what: string): Item[] {
  if (item === undefined) return [];
  const inner = item.kind === 'tag' && item.tag === 258n ? item.item : item;
  if (inner.kind !== 'array') fail(`${what} is not a list`);
  return inner.items;
}

export function outpoint(item: Item, what: string): string {
  if (item.kind !== 'array' || item.items.length !== 2) fail(`${what} is not [tx_id, index]`);
  return `${toHex(bytes(item.items[0], `${what} tx id`, 32))}#${uint(item.items[1], `${what} index`)}`;
}

function multiAsset(item: Item, what: string, signed: boolean): MintEntry[] {
  const policies = asMap(item, what);
  const out: MintEntry[] = [];
  for (const [policy, names] of policies.entries) {
    const policyId = toHex(bytes(policy, `${what} policy id`, 28));
    const assets = asMap(names, what);
    for (const [name, quantity] of assets.entries) {
      const assetName = bytes(name, `${what} asset name`);
      if (assetName.length > 32) fail(`${what} has an asset name longer than 32 bytes`);
      out.push({ policyId, assetName: toHex(assetName),
        quantity: signed ? int(quantity, `${what} quantity`) : uint(quantity, `${what} quantity`) });
    }
  }
  return out;
}

export function decodeValue(item: Item | undefined, what: string): Value {
  const value = emptyValue();
  if (item?.kind === 'uint') {
    if (item.value > 0n) value.set(LOVELACE, item.value);
    return value;
  }
  if (!item || item.kind !== 'array' || item.items.length !== 2) fail(`${what} is malformed`);
  const coin = uint(item.items[0], `${what} lovelace`);
  if (coin > 0n) value.set(LOVELACE, coin);
  for (const asset of multiAsset(item.items[1], `${what} multi-asset`, false)) {
    const unit = unitOf(asset.policyId, asset.assetName);
    const total = (value.get(unit) ?? 0n) + asset.quantity;
    if (total !== 0n) value.set(unit, total);
  }
  return value;
}

export function decodeOutput(item: Item, what: string): TxOut {
  if (item.kind === 'array') {
    if (item.items.length < 2 || item.items.length > 3) fail(`${what} is malformed`);
    return {
      address: bytes(item.items[0], `${what} address`),
      value: decodeValue(item.items[1], `${what} value`),
      datum: item.items.length === 3 ? { kind: 'hash', bytes: bytes(item.items[2], `${what} datum hash`, 32) } : null,
      scriptRef: null,
      format: 'legacy'
    };
  }
  const fields = asMap(item, what);
  for (const [key] of fields.entries) {
    if (key.kind !== 'uint' || key.value > 3n) fail(`${what} has an unknown field`);
  }
  let datum: TxOut['datum'] = null;
  const option = entry(fields, 2n);
  if (option) {
    if (option.kind !== 'array' || option.items.length !== 2) fail(`${what} has a malformed datum option`);
    const kind = uint(option.items[0], `${what} datum option`);
    const body = option.items[1];
    if (kind === 0n) datum = { kind: 'hash', bytes: bytes(body, `${what} datum hash`, 32) };
    else if (kind === 1n && body.kind === 'tag' && body.tag === 24n) {
      datum = { kind: 'inline', bytes: bytes(body.item, `${what} inline datum`) };
    } else fail(`${what} has a malformed datum option`);
  }
  let scriptRef: Uint8Array | null = null;
  const script = entry(fields, 3n);
  if (script) {
    if (script.kind !== 'tag' || script.tag !== 24n) fail(`${what} has a malformed script reference`);
    scriptRef = bytes(script.item, `${what} script reference`);
  }
  return {
    address: bytes(entry(fields, 0n), `${what} address`),
    value: decodeValue(entry(fields, 1n), `${what} value`),
    datum, scriptRef, format: 'post-alonzo'
  };
}

const KNOWN_KEYS = new Set([0, 1, 2, 3, 4, 5, 7, 8, 9, 11, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22].map(BigInt));

export function decodeBody(bodyBytes: Uint8Array): TxBody {
  const body = asMap(readAll(bodyBytes), 'the body');
  const unknownKeys: string[] = [];
  for (const [key] of body.entries) {
    if (key.kind !== 'uint' || !KNOWN_KEYS.has(key.value)) unknownKeys.push(key.kind === 'uint' ? `${key.value}` : '?');
  }
  const inputs = setItems(entry(body, 0n), 'the inputs').map((item, i) => outpoint(item, `input ${i}`));
  const outputItem = entry(body, 1n);
  if (!outputItem || outputItem.kind !== 'array') fail('the outputs are not a list');
  const optionalUint = (key: bigint, what: string) => {
    const item = entry(body, key);
    return item === undefined ? null : uint(item, what);
  };
  const withdrawalItem = entry(body, 5n);
  const withdrawals = withdrawalItem === undefined ? [] : asMap(withdrawalItem, 'the withdrawals').entries
    .map(([address, amount], i) => ({ rewardAddress: bytes(address, `withdrawal ${i} address`),
      amount: uint(amount, `withdrawal ${i} amount`) }));
  const mintItem = entry(body, 9n);
  const network = optionalUint(15n, 'the network id');
  if (network !== null && network > 1n) fail('the network id is neither 0 nor 1');
  const hash32 = (key: bigint, what: string) => {
    const item = entry(body, key);
    return item === undefined ? null : toHex(bytes(item, what, 32));
  };
  const collateralReturn = entry(body, 16n);
  return {
    inputs,
    outputs: outputItem.items.map((item, i) => decodeOutput(item, `output ${i}`)),
    fee: uint(entry(body, 2n), 'the fee'),
    ttl: optionalUint(3n, 'the TTL'),
    validityStart: optionalUint(8n, 'the validity start'),
    certificates: setItems(entry(body, 4n), 'the certificates').length,
    withdrawals,
    auxiliaryDataHash: hash32(7n, 'the auxiliary data hash'),
    mint: mintItem === undefined ? [] : multiAsset(mintItem, 'the mint', true),
    scriptDataHash: hash32(11n, 'the script data hash'),
    collateral: setItems(entry(body, 13n), 'the collateral').map((item, i) => outpoint(item, `collateral ${i}`)),
    requiredSigners: setItems(entry(body, 14n), 'the required signers')
      .map((item, i) => toHex(bytes(item, `required signer ${i}`, 28))),
    networkId: network === null ? null : Number(network),
    collateralReturn: collateralReturn === undefined ? null : decodeOutput(collateralReturn, 'the collateral return'),
    totalCollateral: optionalUint(17n, 'the total collateral'),
    referenceInputs: setItems(entry(body, 18n), 'the reference inputs')
      .map((item, i) => outpoint(item, `reference input ${i}`)),
    votingProcedures: entry(body, 19n) !== undefined,
    proposalProcedures: entry(body, 20n) !== undefined,
    treasury: optionalUint(21n, 'the treasury value'),
    donation: optionalUint(22n, 'the donation'),
    unknownKeys
  };
}

/** Decodes [body, witness set, is_valid, auxiliary data | null]. */
export function decodeTransaction(txHex: string): DecodedTx {
  let tx: Uint8Array;
  let spans: [number, number][];
  try {
    tx = fromHex(txHex);
    spans = arrayElementSpans(tx).spans;
  } catch (error) {
    fail(`it is not a transaction (${error instanceof Error ? error.message : 'malformed'})`);
  }
  if (spans.length !== 4) fail('it is not a [body, witnesses, valid, auxiliary data] transaction');
  const part = (i: number) => tx.slice(spans[i][0], spans[i][1]);
  const valid = part(2);
  if (valid.length !== 1 || (valid[0] !== 0xf5 && valid[0] !== 0xf4)) fail('its validity flag is not a boolean');
  const witnessSetBytes = part(1);
  const witnessSet = asMap(read(witnessSetBytes, 0).item, 'the witness set');
  const redeemers = decodeRedeemers(witnessSet);
  const bodyBytes = part(0);
  let body: TxBody;
  try {
    body = decodeBody(bodyBytes);
  } catch (error) {
    if (error instanceof DecodeError) throw error;
    fail(`its body is malformed (${error instanceof Error ? error.message : 'malformed'})`);
  }
  return { bodyBytes, body, witnessSetBytes, redeemers, isValid: valid[0] === 0xf5,
    auxiliaryData: toHex(part(3)) !== 'f6' };
}

/** A transaction the builder supplied as the source of an input, as far as the input rule reads it. */
export interface SourceTx {
  /** blake2b-256 of the body's bytes exactly as they appear in the transaction. */
  txId: string;
  /** Each output at its index; null where that output does not decode (only the spent index matters). */
  outputs: (TxOut | null)[];
}

/**
 * The outputs of a transaction that created an input (rule 12), and its id. Only element 0 (the body, hashed as the
 * raw bytes it is) and the body's key 1 (the outputs, legacy or post-Alonzo form) are read; no other field is decoded,
 * so a transaction of an older era reads as well as a Conway one. The id is computed here: an input whose tx id is
 * this id is an output of these bytes, whatever the builder claims.
 *
 * Item 38: nothing after the body is read (the witness set, the validity flag and the auxiliary data, which whoever
 * created a shared output chooses and may nest as deep as they like), and each output is decoded on its own, so one
 * sibling output this page cannot decode does not hide the others.
 */
export function sourceOutput(txCborHex: string): SourceTx {
  let tx: Uint8Array;
  let span: [number, number];
  try {
    tx = fromHex(txCborHex);
    span = firstElementSpan(tx);
  } catch (error) {
    fail(`a source transaction is not a transaction (${error instanceof Error ? error.message : 'malformed'})`);
  }
  const bodyBytes = tx.slice(span[0], span[1]);
  const txId = toHex(blake2b(bodyBytes, { dkLen: 32 }));
  let body: Item;
  try {
    body = readAll(bodyBytes);
  } catch (error) {
    fail(`source transaction ${txId} has a malformed body (${error instanceof Error ? error.message : 'malformed'})`);
  }
  if (body.kind !== 'map') fail(`source transaction ${txId} has no body map`);
  const outputItems = body.entries.filter(([key]) => key.kind === 'uint' && key.value === 1n);
  if (outputItems.length !== 1) fail(`source transaction ${txId} does not have exactly one output list`);
  const list = outputItems[0][1];
  if (list.kind !== 'array') fail(`source transaction ${txId} has outputs that are not a list`);
  return {
    txId,
    outputs: list.items.map((item, i) => {
      try {
        return decodeOutput(item, `output ${i}`);
      } catch {
        return null;
      }
    })
  };
}

/** A CIP-30 UTxO: [transaction_input, transaction_output]. */
export function decodeUtxo(hex: string): { outpoint: string; output: TxOut } {
  const pair = readAll(fromHex(hex));
  if (pair.kind !== 'array' || pair.items.length !== 2) fail('the wallet returned a malformed UTxO');
  return { outpoint: outpoint(pair.items[0], 'a wallet UTxO'), output: decodeOutput(pair.items[1], 'a wallet UTxO') };
}
