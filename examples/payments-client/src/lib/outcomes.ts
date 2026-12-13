/**
 * Outcome-proof verification (ADR-059 D14, §7 framework addition 15; ADR-071 D2), byte for byte the Java
 * {@code OutcomeProofVerifier.verifyFor}: the shared vectors (receipt-proof-vectors-v1.json) hold its verdicts.
 *
 * A proof is an {@code OutcomeRecordV1} [height, ordinal, source, lookup-key, body], its Merkle path to the block's
 * outcome list root, the block's entry [1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs,
 * parentStateRoot], and an MPF state proof of that entry under a state root. The checks, in order:
 *   1. the record and entry decode canonically; the record's source and lookup key equal the expected ones (and, for
 *      a saved receipt, the expected height and ordinal);
 *   2. the state root's height is not below the record's;
 *   3. ordinal < count, count equals the entry's outcome count, and the path has exactly the shape of that ordinal
 *      and count and folds to the entry's outcome root (blake2b-256("yano:ox:list-root:v1" ‖ u32 count ‖ raw));
 *   4. the proof's state root is the trusted root, and the state proof verifies under it at the entry key this
 *      verifier derives from the record's height, "~yano/finalized-block-messages/v1/block/" ‖ u64be(height): never a
 *      key the proof names (ADR-071 I11).
 * The trusted root is the caller's: never the root a proof or a node names, unless the caller chose to trust it.
 */
import { encode, readAll, type CborValue, type Item } from './cbor';
import { fromHex, toHex } from './hex';
import { blake2b256, verifyMpfInclusion } from './mpf';

export const MPF_PROFILE = 'mpf-blake2b256-v1';
export const MAX_OUTCOMES_PER_BLOCK = 1_048_576;
export const MAX_LOOKUP_KEY_BYTES = 64;
export const MAX_BODY_BYTES = 16 * 1024;
export const MAX_SOURCE_BYTES = 128;
/** A path has one step per tree level: ceil(log2(1,048,576)) = 20. */
export const MAX_PATH_STEPS = 20;
/** Java's canonical reader refuses an argument above 2^63 - 1 (a signed long). */
export const MAX_LONG = (1n << 63n) - 1n;
const MAX_RECORD_HEX = 2 * (MAX_BODY_BYTES + 512);
/** The longest canonical entry: three 34-byte strings and four integers of at most nine bytes, in a 1-byte head. */
const MAX_ENTRY_BYTES = 1 + 1 + 3 * 34 + 3 * 9;
const MAX_ENTRY_HEX = 2 * MAX_ENTRY_BYTES;
const MAX_WIRE_HEX = 2 * 1024 * 1024;
/** Java's AppChainConfig.MAX_BLOCK_MESSAGES. */
export const MAX_BLOCK_MESSAGES = 10_000;
const LIST_DOMAIN = new TextEncoder().encode('yano:ox:list-root:v1');
const ENTRY_PREFIX = new TextEncoder().encode('~yano/finalized-block-messages/v1/block/');

/** The proof fields both the receipts route and the framework outcome route name. */
export interface OutcomeProofView {
  height?: number;
  ordinal?: number;
  recordCborHex: string;
  count: number;
  merklePath: { side: string; siblingHashHex: string }[];
  blockEntryCborHex: string;
  stateHeight: number;
  stateRootHex: string;
  stateProofWireHex: string;
}

/** What the caller expects the proof to bind; a saved receipt also binds its height and ordinal. */
export interface Expected {
  source: string;
  lookupKeyHex: string;
  height?: number | bigint;
  ordinal?: number;
}

/** Integers stay bigint through verification, as Java's longs (review E24). */
export interface OutcomeRecord {
  height: bigint;
  ordinal: number;
  source: string;
  lookupKey: Uint8Array;
  body: Uint8Array;
}

/** The per-block entry (ADR-071 D1–D3); the key binds the height, so the value carries none. */
export interface BlockEntry {
  messagesRoot: Uint8Array;
  messageCount: number;
  outcomesRoot: Uint8Array;
  outcomeCount: number;
  timestampMs: bigint;
  parentStateRoot: Uint8Array;
}

export type OutcomeVerdict =
  | { valid: true; record: OutcomeRecord; entry: BlockEntry; stateHeight: number; stateRootHex: string }
  | { valid: false; reason: string };

const fail = (reason: string): OutcomeVerdict => ({ valid: false, reason });

// ------------------------------------------------------------------ canonical codecs

/** The value of a canonical item, or a throw: the bytes must re-encode to themselves (shortest heads, no extras). */
export function canonical(bytes: Uint8Array, max: number): Item {
  if (bytes.length > max) throw new Error('exceeds our decode bounds');
  const item = readAll(bytes);
  if (toHex(encode(plain(item))) !== toHex(bytes)) throw new Error('not canonical CBOR');
  return item;
}

function plain(item: Item): CborValue {
  switch (item.kind) {
    case 'uint': return item.value;
    case 'bytes': return item.value;
    case 'text': return item.value;
    case 'array': return item.items.map(plain);
    default: throw new Error(`unexpected ${item.kind}`);
  }
}

function field<K extends Item['kind']>(item: Item | undefined, kind: K): Extract<Item, { kind: K }> {
  if (!item || item.kind !== kind) throw new Error(`expected ${kind}`);
  return item as Extract<Item, { kind: K }>;
}

function safe(value: bigint, max: number, what: string): number {
  if (value > BigInt(max)) throw new Error(`${what} out of range`);
  return Number(value);
}

function long(value: bigint, what: string): bigint {
  if (value > MAX_LONG) throw new Error(`${what} exceeds 2^63 - 1`);
  return value;
}

/** Strict decode of an OutcomeRecordV1, as the Java codec refuses: non-canonical, out of range, trailing bytes. */
export function decodeOutcomeRecord(bytes: Uint8Array): OutcomeRecord {
  const item = canonical(bytes, MAX_BODY_BYTES + 512);
  const items = field(item, 'array').items;
  if (items.length !== 5) throw new Error('an outcome record has five fields');
  const height = long(field(items[0], 'uint').value, 'height');
  const ordinal = safe(field(items[1], 'uint').value, MAX_OUTCOMES_PER_BLOCK - 1, 'ordinal');
  const source = field(items[2], 'text').value;
  const sourceBytes = new TextEncoder().encode(source).length;
  if (sourceBytes < 1 || sourceBytes > MAX_SOURCE_BYTES || source.includes('\0')) throw new Error('source');
  const lookupKey = field(items[3], 'bytes').value;
  if (lookupKey.length < 1 || lookupKey.length > MAX_LOOKUP_KEY_BYTES) throw new Error('lookup key');
  const body = field(items[4], 'bytes').value;
  if (body.length > MAX_BODY_BYTES) throw new Error('body');
  if (height < 1n) throw new Error('outcome height must be at least 1');
  return { height, ordinal, source, lookupKey, body };
}

function digest(item: Item | undefined, what: string): Uint8Array {
  const value = field(item, 'bytes').value;
  if (value.length !== 32) throw new Error(`${what} must be 32 bytes`);
  return value;
}

/** Strict decode of a block entry, as Java's FinalizedBlockMessageRootIndex.decode refuses. */
export function decodeBlockEntry(bytes: Uint8Array): BlockEntry {
  const items = field(canonical(bytes, MAX_ENTRY_BYTES), 'array').items;
  if (items.length !== 7) throw new Error('a block entry has seven fields');
  if (field(items[0], 'uint').value !== 1n) throw new Error('block entry version must be 1');
  const messagesRoot = digest(items[1], 'messages root');
  const messageCount = safe(field(items[2], 'uint').value, MAX_BLOCK_MESSAGES, 'message count');
  const outcomesRoot = digest(items[3], 'outcomes root');
  const outcomeCount = safe(field(items[4], 'uint').value, MAX_OUTCOMES_PER_BLOCK, 'outcome count');
  if (outcomeCount === 0 && outcomesRoot.some((value) => value !== 0)) {
    throw new Error('a block without outcomes has a zero outcomes root');
  }
  const timestampMs = long(field(items[5], 'uint').value, 'timestamp');
  const parentStateRoot = digest(items[6], 'parent state root');
  return { messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot };
}

/** The entry key of {@code height}: "~yano/finalized-block-messages/v1/block/" ‖ uint64-be(height). */
export function blockEntryKey(height: number | bigint): Uint8Array {
  const value = BigInt(height);
  if (value < 1n || value > MAX_LONG) throw new Error('block height must be 1 to 2^63 - 1');
  const key = new Uint8Array(ENTRY_PREFIX.length + 8);
  key.set(ENTRY_PREFIX);
  new DataView(key.buffer).setBigUint64(ENTRY_PREFIX.length, value);
  return key;
}

// ------------------------------------------------------------------ the list commitment

type Side = 'LEFT' | 'RIGHT' | 'PASS_THROUGH';

/** ListCommitment.verify with the outcome domain: one step per level, shape fixed by index and count. */
export function verifyListPath(leafHash: Uint8Array, index: number, count: number,
                               path: { side: Side; sibling: Uint8Array }[], expectedRoot: Uint8Array): boolean {
  if (leafHash.length !== 32 || expectedRoot.length !== 32 || count <= 0 || count > MAX_OUTCOMES_PER_BLOCK
    || index < 0 || index >= count) return false;
  let value = leafHash;
  let position = index;
  let width = count;
  let step = 0;
  while (width > 1) {
    if (step >= path.length) return false;
    const next = path[step++];
    const side: Side = (position & 1) === 1 ? 'LEFT' : position + 1 < width ? 'RIGHT' : 'PASS_THROUGH';
    if (next.side !== side) return false;
    if (side === 'LEFT') value = blake2b256(concat(next.sibling, value));
    else if (side === 'RIGHT') value = blake2b256(concat(value, next.sibling));
    position = Math.floor(position / 2);
    width = Math.floor(width / 2) + (width % 2);
  }
  if (step !== path.length) return false;
  const bound = new Uint8Array(LIST_DOMAIN.length + 4 + 32);
  bound.set(LIST_DOMAIN);
  new DataView(bound.buffer).setUint32(LIST_DOMAIN.length, count);
  bound.set(value, LIST_DOMAIN.length + 4);
  return equal(blake2b256(bound), expectedRoot);
}

// ------------------------------------------------------------------ the verifier

/** Lower-case hex of at most {@code max} characters, checked before anything is decoded or allocated (E21). */
const isHex = (value: unknown, max = MAX_WIRE_HEX): value is string => typeof value === 'string'
  && value.length <= max && value.length % 2 === 0 && /^[0-9a-f]*$/.test(value);
const isInt = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value);

/**
 * Verifies an outcome proof (as a route or a saved bundle carries it) for {@code expected} under
 * {@code trustedRootHex}. Never throws: malformed input is an invalid verdict with the reason.
 */
export function verifyOutcomeProof(proof: unknown, expected: Expected, trustedRootHex: string,
                                   profile: string = MPF_PROFILE): OutcomeVerdict {
  if (profile !== MPF_PROFILE) return fail(`unsupported state commitment profile ${profile}`);
  if (!isHex(trustedRootHex, 64) || trustedRootHex.length !== 64) return fail('missing or malformed trusted root');
  const view = proof as Partial<OutcomeProofView> | null;
  if (!view || typeof view !== 'object' || !isHex(view.recordCborHex, MAX_RECORD_HEX) || !isInt(view.count)
    || view.count < 1 || view.count > MAX_OUTCOMES_PER_BLOCK || !Array.isArray(view.merklePath)
    || view.merklePath.length > MAX_PATH_STEPS || !isHex(view.blockEntryCborHex, MAX_ENTRY_HEX)
    || !isInt(view.stateHeight) || view.stateHeight < 0
    || !isHex(view.stateRootHex, 64) || view.stateRootHex.length !== 64
    || !isHex(view.stateProofWireHex, MAX_WIRE_HEX)) {
    return fail('malformed proof view');
  }
  const path: { side: Side; sibling: Uint8Array }[] = [];
  for (const step of view.merklePath as unknown[]) {
    const entry = step as { side?: unknown; siblingHashHex?: unknown };
    if (!entry || typeof entry !== 'object' || !isHex(entry.siblingHashHex, 64)) return fail('malformed proof view');
    if (entry.side === 'PASS_THROUGH' ? entry.siblingHashHex !== ''
      : (entry.side !== 'LEFT' && entry.side !== 'RIGHT') || entry.siblingHashHex.length !== 64) {
      return fail('malformed proof view');
    }
    path.push({ side: entry.side as Side, sibling: fromHex(entry.siblingHashHex) });
  }
  let record: OutcomeRecord;
  let entry: BlockEntry;
  try {
    record = decodeOutcomeRecord(fromHex(view.recordCborHex));
    entry = decodeBlockEntry(fromHex(view.blockEntryCborHex));
  } catch (error) {
    return fail(`malformed record or block entry: ${(error as Error).message}`);
  }
  if (record.source !== expected.source) return fail('record source differs from the expected source');
  if (toHex(record.lookupKey) !== expected.lookupKeyHex.toLowerCase()) {
    return fail('record lookup key differs from the expected key');
  }
  if (expected.height !== undefined && BigInt(expected.height) !== record.height) {
    return fail('record height differs from the expected height');
  }
  if (expected.ordinal !== undefined && expected.ordinal !== record.ordinal) {
    return fail('record ordinal differs from the expected ordinal');
  }
  if (BigInt(view.stateHeight) < record.height) return fail('state root precedes the record\'s block');
  if (view.count !== entry.outcomeCount || record.ordinal >= entry.outcomeCount) {
    return fail('ordinal or count does not match the block entry');
  }
  if (!verifyListPath(blake2b256(fromHex(view.recordCborHex)), record.ordinal, entry.outcomeCount, path,
    entry.outcomesRoot)) {
    return fail('Merkle path does not fold to the block entry\'s outcome root');
  }
  if (view.stateRootHex !== trustedRootHex.toLowerCase()) {
    return fail('proof is for a different state root than the trusted one');
  }
  if (!verifyMpfInclusion(fromHex(trustedRootHex), blockEntryKey(record.height), fromHex(view.blockEntryCborHex),
    fromHex(view.stateProofWireHex))) {
    return fail('state proof of the block entry does not verify');
  }
  return { valid: true, record, entry, stateHeight: view.stateHeight, stateRootHex: view.stateRootHex };
}

function concat(left: Uint8Array, right: Uint8Array): Uint8Array {
  const out = new Uint8Array(left.length + right.length);
  out.set(left);
  out.set(right, left.length);
  return out;
}

function equal(left: Uint8Array, right: Uint8Array): boolean {
  return left.length === right.length && left.every((value, index) => value === right[index]);
}
