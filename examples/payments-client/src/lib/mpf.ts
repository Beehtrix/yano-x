/**
 * Merkle Patricia Forestry proof verification (profile mpf-blake2b256-v1), ported from the Java verifier the node and
 * the QA tool use: AppChainProofVerifier, MpfProofWirePreflight and the MPF library's WireProof (a port of
 * aiken-lang/merkle-patricia-forestry's including/excluding). A proof is the CBOR list of Branch (tag 121), Fork
 * (tag 122) and Leaf (tag 123) steps; only the definite-length, shortest-head grammar the node writes is accepted.
 *
 * Nothing here throws for malformed input: every check answers false. The key's path is blake2b-256(key), the leaf
 * commits to blake2b-256(value).
 */
import { blake2b } from '@noble/hashes/blake2.js';

const HASH = 32;
const PATH_NIBBLES = 64;
const MAX_KEY_BYTES = 256;
const MAX_VALUE_BYTES = 1024 * 1024;
const MAX_WIRE_BYTES = 1024 * 1024;
const TAG_BRANCH = 121;
const TAG_FORK = 122;
const TAG_LEAF = 123;

export const blake2b256 = (data: Uint8Array): Uint8Array => blake2b(data, { dkLen: HASH });

type Step =
  | { kind: 'branch'; skip: number; neighbors: Uint8Array[] }
  | { kind: 'fork'; skip: number; nibble: number; prefix: Uint8Array; root: Uint8Array }
  | { kind: 'leaf'; skip: number; keyHash: Uint8Array; valueHash: Uint8Array };

class Malformed extends Error {}

const malformed = (): never => {
  throw new Malformed('invalid MPF proof wire');
};

/** The strict reader of MpfProofWirePreflight: definite lengths, shortest heads, nothing trailing. */
class WireReader {
  offset = 0;
  constructor(private readonly wire: Uint8Array) {}

  atEnd(): boolean {
    return this.offset === this.wire.length;
  }

  private next(): number {
    if (this.offset >= this.wire.length) malformed();
    return this.wire[this.offset++];
  }

  unsigned(major: number): number {
    const initial = this.next();
    const additional = initial & 0x1f;
    if (initial >> 5 !== major || additional >= 28) malformed();
    if (additional < 24) return additional;
    const size = additional === 24 ? 1 : additional === 25 ? 2 : additional === 26 ? 4 : 8;
    let value = 0n;
    for (let i = 0; i < size; i++) {
      const byte = this.next();
      if (i === 0 && size === 8 && (byte & 0x80) !== 0) malformed();
      value = (value << 8n) | BigInt(byte);
    }
    if ((size === 1 && value < 24n) || (size === 2 && value <= 0xffn) || (size === 4 && value <= 0xffffn)
      || (size === 8 && value <= 0xffffffffn)) malformed();
    if (value > BigInt(Number.MAX_SAFE_INTEGER)) malformed();
    return Number(value);
  }

  /** A tag head when the next item is one, else -1 (nothing consumed). */
  optionalTag(): number {
    if (this.offset >= this.wire.length || this.wire[this.offset] >> 5 !== 6) return -1;
    return this.unsigned(6);
  }

  bytes(length: number): Uint8Array {
    const declared = this.unsigned(2);
    if (declared !== length || declared > this.wire.length - this.offset) malformed();
    const out = this.wire.slice(this.offset, this.offset + declared);
    this.offset += declared;
    return out;
  }

  /** A byte string of at most {@code max} bytes, each a nibble. */
  nibbles(max: number): Uint8Array {
    const declared = this.unsigned(2);
    if (declared > max || declared > this.wire.length - this.offset) malformed();
    const out = this.wire.slice(this.offset, this.offset + declared);
    this.offset += declared;
    if (out.some((value) => value > 15)) malformed();
    return out;
  }
}

/** Decodes the proof steps with the preflight's rules; throws Malformed. */
function decodeSteps(wire: Uint8Array): Step[] {
  const reader = new WireReader(wire);
  const count = reader.unsigned(4);
  if (count > PATH_NIBBLES) malformed();
  const steps: Step[] = [];
  let consumed = 0;
  for (let i = 0; i < count; i++) {
    const remaining = PATH_NIBBLES - consumed;
    const tag = reader.optionalTag();
    const fields = reader.unsigned(4);
    const skip = reader.unsigned(0);
    if (skip >= remaining) malformed();
    if (tag === TAG_BRANCH) {
      // Every step is a tagged constructor (the decoder refuses an untagged one); a branch value hash (a third
      // field) is never valid under the MPF commitment scheme.
      if (fields !== 2) malformed();
      const packed = reader.bytes(4 * HASH);
      steps.push({ kind: 'branch', skip, neighbors: [0, 1, 2, 3].map((n) => packed.slice(n * HASH, (n + 1) * HASH)) });
    } else if (tag === TAG_FORK) {
      if (fields !== 2 || reader.optionalTag() !== TAG_BRANCH || reader.unsigned(4) !== 3) malformed();
      const nibble = reader.unsigned(0);
      if (nibble > 15) malformed();
      const prefix = reader.nibbles(remaining - skip - 1);
      steps.push({ kind: 'fork', skip, nibble, prefix, root: reader.bytes(HASH) });
    } else if (tag === TAG_LEAF) {
      if (fields !== 3) malformed();
      steps.push({ kind: 'leaf', skip, keyHash: reader.bytes(HASH), valueHash: reader.bytes(HASH) });
    } else {
      malformed();
    }
    consumed += 1 + skip;
  }
  if (!reader.atEnd()) malformed();
  return steps;
}

function concat(...parts: Uint8Array[]): Uint8Array {
  let length = 0;
  for (const part of parts) length += part.length;
  const out = new Uint8Array(length);
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.length;
  }
  return out;
}

const combine = (left: Uint8Array, right: Uint8Array): Uint8Array => blake2b256(concat(left, right));
const NULL = new Uint8Array(HASH);
const NULL2 = combine(NULL, NULL);
const NULL4 = combine(NULL2, NULL2);
const NULL8 = combine(NULL4, NULL4);

function toNibbles(bytes: Uint8Array): number[] {
  const out: number[] = [];
  for (const byte of bytes) out.push(byte >> 4, byte & 0x0f);
  return out;
}

const slice = (path: number[], start: number, end: number): Uint8Array =>
  start >= end ? new Uint8Array(0) : Uint8Array.from(path.slice(start, end));

/** The MPF leaf commitment of {@code path[cursor..]} over {@code valueHash} (odd/even nibble head, 0xFF if empty). */
function leafCommit(path: number[], cursor: number, valueHash: Uint8Array): Uint8Array {
  const suffix = path.slice(cursor);
  if (suffix.length === 0) return blake2b256(concat(Uint8Array.of(0xff), valueHash));
  const odd = suffix.length % 2 === 1;
  const head = odd ? Uint8Array.of(0x00, suffix[0]) : Uint8Array.of(0xff);
  const rest = suffix.slice(odd ? 1 : 0);
  const tail = new Uint8Array(rest.length / 2);
  for (let i = 0; i < tail.length; i++) tail[i] = (rest[2 * i] << 4) | rest[2 * i + 1];
  return blake2b256(concat(head, tail, valueHash));
}

function merkle4(branch: number, root: Uint8Array, n2: Uint8Array, n1: Uint8Array): Uint8Array {
  if (branch <= 1) return combine(branch === 0 ? combine(root, n1) : combine(n1, root), n2);
  return combine(n2, branch === 2 ? combine(root, n1) : combine(n1, root));
}

function merkle8(branch: number, root: Uint8Array, n4: Uint8Array, n2: Uint8Array, n1: Uint8Array): Uint8Array {
  if (branch <= 3) return combine(merkle4(branch, root, n2, n1), n4);
  return combine(n4, merkle4(branch - 4, root, n2, n1));
}

function merkle16(branch: number, root: Uint8Array, n8: Uint8Array, n4: Uint8Array, n2: Uint8Array,
                  n1: Uint8Array): Uint8Array {
  if (branch <= 7) return combine(merkle8(branch, root, n4, n2, n1), n8);
  return combine(n8, merkle8(branch - 8, root, n4, n2, n1));
}

const combineMe = (me: number, meHash: Uint8Array, other: Uint8Array): Uint8Array =>
  me % 2 === 0 ? combine(meHash, other) : combine(other, meHash);

function sparse4(me: number, meHash: Uint8Array, neighbor: number, neighborHash: Uint8Array): Uint8Array {
  if (me <= 1) {
    if (neighbor <= 1) return combine(combineMe(me, meHash, neighborHash), NULL2);
    return combine(combineMe(me, meHash, NULL), combineMe(neighbor, neighborHash, NULL));
  }
  if (neighbor >= 2) return combine(NULL2, combineMe(me, meHash, neighborHash));
  return combine(combineMe(neighbor, neighborHash, NULL), combineMe(me, meHash, NULL));
}

function sparse8(me: number, meHash: Uint8Array, neighbor: number, neighborHash: Uint8Array): Uint8Array {
  if (me <= 3) {
    if (neighbor <= 3) return combine(sparse4(me, meHash, neighbor, neighborHash), NULL4);
    return combine(merkle4(me, meHash, NULL2, NULL), merkle4(neighbor - 4, neighborHash, NULL2, NULL));
  }
  if (neighbor >= 4) return combine(NULL4, sparse4(me - 4, meHash, neighbor - 4, neighborHash));
  return combine(merkle4(neighbor, neighborHash, NULL2, NULL), merkle4(me - 4, meHash, NULL2, NULL));
}

function sparse16(me: number, meHash: Uint8Array, neighbor: number, neighborHash: Uint8Array): Uint8Array {
  if (me <= 7) {
    if (neighbor <= 7) return combine(sparse8(me, meHash, neighbor, neighborHash), NULL8);
    return combine(merkle8(me, meHash, NULL4, NULL2, NULL), merkle8(neighbor - 8, neighborHash, NULL4, NULL2, NULL));
  }
  if (neighbor >= 8) return combine(NULL8, sparse8(me - 8, meHash, neighbor - 8, neighborHash));
  return combine(merkle8(neighbor, neighborHash, NULL4, NULL2, NULL), merkle8(me - 8, meHash, NULL4, NULL2, NULL));
}

function doFork(path: number[], cursor: number, next: number, root: Uint8Array, neighborNibble: number,
                neighborHash: Uint8Array): Uint8Array {
  const branch = path[next];
  if (branch === neighborNibble) malformed();
  return combine(slice(path, cursor, next), sparse16(branch, root, neighborNibble, neighborHash));
}

/** A Leaf neighbor shares the path up to the branch and sits under another nibble. */
function checkLeafNeighbor(path: number[], keyPath: number[], next: number): void {
  for (let i = 0; i < next; i++) if (keyPath[i] !== path[i]) malformed();
  if (keyPath[next] === path[next]) malformed();
}

function rollUp(path: number[], step: Step, cursor: number, next: number, root: Uint8Array): Uint8Array {
  if (step.kind === 'branch') {
    const [n8, n4, n2, n1] = step.neighbors;
    return combine(slice(path, cursor, next), merkle16(path[next], root, n8, n4, n2, n1));
  }
  if (step.kind === 'fork') return doFork(path, cursor, next, root, step.nibble, combine(step.prefix, step.root));
  const keyPath = toNibbles(step.keyHash);
  checkLeafNeighbor(path, keyPath, next);
  return doFork(path, cursor, next, root, keyPath[next], leafCommit(keyPath, next + 1, step.valueHash));
}

function including(steps: Step[], path: number[], valueHash: Uint8Array): Uint8Array {
  // Iterative form of do_including: fold from the leaf up.
  const cursors: [number, number][] = [];
  let cursor = 0;
  for (const step of steps) {
    const next = cursor + step.skip;
    if (next >= PATH_NIBBLES) malformed();
    cursors.push([cursor, next]);
    cursor = next + 1;
  }
  let root = leafCommit(path, cursor, valueHash);
  for (let i = steps.length - 1; i >= 0; i--) root = rollUp(path, steps[i], cursors[i][0], cursors[i][1], root);
  return root;
}

function excluding(steps: Step[], path: number[]): Uint8Array {
  if (steps.length === 0) return NULL;
  const cursors: [number, number][] = [];
  let cursor = 0;
  for (const step of steps) {
    const next = cursor + step.skip;
    if (next >= PATH_NIBBLES) malformed();
    cursors.push([cursor, next]);
    cursor = next + 1;
  }
  const lastIndex = steps.length - 1;
  const last = steps[lastIndex];
  const [lastCursor, lastNext] = cursors[lastIndex];
  let root: Uint8Array;
  if (last.kind === 'fork') {
    if (last.nibble === path[lastNext]) malformed();
    const neighborPrefix = concat(Uint8Array.of(last.nibble), last.prefix);
    const prefix = last.skip === 0 ? neighborPrefix : concat(slice(path, lastCursor, lastCursor + last.skip),
      neighborPrefix);
    root = combine(prefix, last.root);
  } else if (last.kind === 'leaf') {
    const keyPath = toNibbles(last.keyHash);
    checkLeafNeighbor(path, keyPath, lastNext);
    root = leafCommit(keyPath, lastCursor, last.valueHash);
  } else {
    root = rollUp(path, last, lastCursor, lastNext, NULL);
  }
  for (let i = lastIndex - 1; i >= 0; i--) root = rollUp(path, steps[i], cursors[i][0], cursors[i][1], root);
  return root;
}

/**
 * The two semantic rules MpfProofWirePreflight.acceptsExclusion adds for a non-membership proof at an odd cursor:
 * a terminal Leaf step must carry a raw key-hash byte above 15 past the cursor, and a terminal Fork step must not
 * reconstruct an odd-leaf-shaped prefix.
 */
function exclusionShapeOk(steps: Step[], path: number[]): boolean {
  if (steps.length === 0) return true;
  let cursor = 0;
  for (let i = 0; i < steps.length - 1; i++) cursor += 1 + steps[i].skip;
  if (cursor % 2 === 0) return true;
  const last = steps[steps.length - 1];
  if (last.kind === 'leaf') {
    for (let index = (cursor + 1) >> 1; index < HASH; index++) if (last.keyHash[index] > 15) return true;
    return false;
  }
  if (last.kind === 'fork') {
    const first = last.skip === 0 ? last.nibble : path[cursor];
    const length = last.skip + 1 + last.prefix.length;
    return !(first === 0 && length === 2 + ((PATH_NIBBLES - 1 - cursor) >> 1));
  }
  return true;
}

function validInputs(root: Uint8Array, key: Uint8Array, value: Uint8Array | null, wire: Uint8Array): boolean {
  return root.length === HASH && key.length > 0 && key.length <= MAX_KEY_BYTES
    && (value === null || value.length <= MAX_VALUE_BYTES) && wire.length > 0 && wire.length <= MAX_WIRE_BYTES;
}

function equal(left: Uint8Array, right: Uint8Array): boolean {
  return left.length === right.length && left.every((value, index) => value === right[index]);
}

/** True when {@code wire} proves {@code key} → {@code value} under {@code root}. */
/** Exposed for tests: the preflight's exclusion shape rules over decoded steps. */
export function exclusionShapeAccepts(wire: Uint8Array, key: Uint8Array): boolean {
  try {
    return exclusionShapeOk(decodeSteps(wire), toNibbles(blake2b256(key)));
  } catch {
    return false;
  }
}

export function verifyMpfInclusion(root: Uint8Array, key: Uint8Array, value: Uint8Array, wire: Uint8Array): boolean {
  try {
    if (!validInputs(root, key, value, wire)) return false;
    const steps = decodeSteps(wire);
    return equal(including(steps, toNibbles(blake2b256(key)), blake2b256(value)), root);
  } catch {
    return false;
  }
}

/** True when {@code wire} proves {@code key} absent under {@code root}. */
export function verifyMpfExclusion(root: Uint8Array, key: Uint8Array, wire: Uint8Array): boolean {
  try {
    if (!validInputs(root, key, null, wire)) return false;
    const steps = decodeSteps(wire);
    const path = toNibbles(blake2b256(key));
    if (!exclusionShapeOk(steps, path)) return false;
    return equal(excluding(steps, path), root);
  } catch {
    return false;
  }
}
