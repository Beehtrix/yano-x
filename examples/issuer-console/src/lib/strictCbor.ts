/**
 * A strict CBOR reader for untrusted wallet output (COSE_Sign1, COSE_Key, the protected header), with the rules of
 * the ledger's own reader, org.yanoproject.x.walletauth.internal.StrictCbor (ADR-059 D13 §1), so the console accepts
 * exactly what the ledger accepts:
 *
 *   - definite lengths only; reserved additional information (28-30) refused;
 *   - map keys are integers or text, and a key appears once (1 and -1 are different keys);
 *   - tags only at the root, and only where the caller allows one (COSE_Sign1's tag 18);
 *   - depth at most 8, at most 512 items, input 1 to 16 KiB, no trailing bytes;
 *   - simple values: false, true, null; floats kept opaque; any other simple value refused;
 *   - text must be valid UTF-8.
 *
 * It returns the same item shapes as cbor.ts's reader (floats as simple 25..27), and never re-encodes anything.
 */
import type { Item } from './cbor';

export const MAX_STRICT_BYTES = 16 * 1_024;
const MAX_DEPTH = 8;
const MAX_ITEMS = 512;
// ignoreBOM keeps a leading U+FEFF in the text, as Java's decoder does: "\uFEFFaddress" is not the label "address".
const utf8 = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });

export class StrictCborError extends Error {}

function fail(message: string): never {
  throw new StrictCborError(`malformed COSE: ${message}`);
}

/** Decodes exactly one item spanning the whole input; {@code rootTagAllowed} permits one tag at the root only. */
export function strictDecode(input: Uint8Array, rootTagAllowed = false): Item {
  if (input.length === 0 || input.length > MAX_STRICT_BYTES) fail('input empty or larger than 16 KiB');
  let offset = 0;
  let items = 0;
  const next = (): number => {
    if (offset >= input.length) fail('unexpected end of input');
    return input[offset++];
  };
  const take = (count: number): Uint8Array => {
    if (count < 0 || offset + count > input.length) fail('unexpected end of input');
    const out = input.slice(offset, offset + count);
    offset += count;
    return out;
  };
  const argument = (info: number): bigint => {
    if (info < 24) return BigInt(info);
    const size = info === 24 ? 1 : info === 25 ? 2 : info === 26 ? 4 : info === 27 ? 8 : fail('bad argument');
    let value = 0n;
    for (const byte of take(size)) value = (value << 8n) | BigInt(byte);
    return value;
  };
  const length = (info: number): number => {
    const value = argument(info);
    if (value > BigInt(MAX_STRICT_BYTES)) fail('length too large');
    return Number(value);
  };
  const read = (depth: number): Item => {
    if (depth > MAX_DEPTH) fail('nesting too deep');
    if (++items > MAX_ITEMS) fail('too many items');
    const initial = next();
    const major = initial >> 5;
    const info = initial & 0x1f;
    if (info === 31) fail('indefinite length');
    if (info >= 28) fail('reserved additional information');
    switch (major) {
      case 0: return { kind: 'uint', value: argument(info) };
      case 1: return { kind: 'nint', value: -1n - argument(info) };
      case 2: return { kind: 'bytes', value: take(length(info)) };
      case 3: {
        try {
          return { kind: 'text', value: utf8.decode(take(length(info))) };
        } catch (error) {
          if (error instanceof StrictCborError) throw error;
          return fail('invalid UTF-8');
        }
      }
      case 4: {
        const count = length(info);
        const list: Item[] = [];
        for (let i = 0; i < count; i++) list.push(read(depth + 1));
        return { kind: 'array', items: list };
      }
      case 5: {
        const count = length(info);
        const entries: [Item, Item][] = [];
        const seen = new Set<string>();
        for (let i = 0; i < count; i++) {
          const key = read(depth + 1);
          const normalized = key.kind === 'uint' || key.kind === 'nint' ? `i:${key.value}`
            : key.kind === 'text' ? `t:${key.value}` : fail('map key must be an integer or text');
          if (seen.has(normalized)) fail(`duplicate map key ${normalized.slice(2)}`);
          seen.add(normalized);
          entries.push([key, read(depth + 1)]);
        }
        return { kind: 'map', entries };
      }
      case 6: {
        if (!(rootTagAllowed && depth === 1)) fail('tags are only allowed at the root');
        const tag = argument(info);
        if (tag >= 1n << 63n) fail('unsupported tag');
        return { kind: 'tag', tag, item: read(depth + 1) };
      }
      default: {
        if (info === 20 || info === 21 || info === 22) return { kind: 'simple', value: info };
        if (info >= 25 && info <= 27) {
          take(info === 25 ? 2 : info === 26 ? 4 : 8);
          return { kind: 'simple', value: info };
        }
        return fail('unsupported simple value');
      }
    }
  };
  const item = read(1);
  if (offset !== input.length) fail('trailing bytes');
  return item;
}
