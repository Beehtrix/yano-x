/**
 * A small CBOR encoder for tests only: it builds Conway transactions the way a builder would, so the decoder and the
 * transaction check are tested against bytes this file writes, not against the builder service.
 */
export type Cbor =
  | number
  | bigint
  | Uint8Array
  | string
  | boolean
  | null
  | Cbor[]
  | CborMap
  | CborTag
  | CborRaw;

/** A map keeps its entries in the given order (a builder may write any order). */
export class CborMap {
  constructor(readonly entries: [Cbor, Cbor][]) {}
}

export class CborTag {
  constructor(readonly tag: number, readonly item: Cbor) {}
}

/** Bytes already encoded, written as they are. */
export class CborRaw {
  constructor(readonly bytes: Uint8Array) {}
}

export const map = (...entries: [Cbor, Cbor][]) => new CborMap(entries);
export const tag = (n: number, item: Cbor) => new CborTag(n, item);
export const raw = (bytes: Uint8Array) => new CborRaw(bytes);

const utf8 = new TextEncoder();

function head(major: number, n: bigint): number[] {
  const type = major << 5;
  if (n < 24n) return [type | Number(n)];
  if (n < 0x100n) return [type | 24, Number(n)];
  if (n < 0x10000n) return [type | 25, Number(n >> 8n), Number(n & 0xffn)];
  if (n < 0x100000000n) return [type | 26, ...[24n, 16n, 8n, 0n].map((s) => Number((n >> s) & 0xffn))];
  return [type | 27, ...[56n, 48n, 40n, 32n, 24n, 16n, 8n, 0n].map((s) => Number((n >> s) & 0xffn))];
}

function write(value: Cbor, out: number[]): void {
  if (value === null) out.push(0xf6);
  else if (value === true) out.push(0xf5);
  else if (value === false) out.push(0xf4);
  else if (typeof value === 'number' || typeof value === 'bigint') {
    const n = BigInt(value);
    if (n >= 0n) out.push(...head(0, n));
    else out.push(...head(1, -1n - n));
  } else if (value instanceof Uint8Array) out.push(...head(2, BigInt(value.length)), ...value);
  else if (typeof value === 'string') {
    const bytes = utf8.encode(value);
    out.push(...head(3, BigInt(bytes.length)), ...bytes);
  } else if (Array.isArray(value)) {
    out.push(...head(4, BigInt(value.length)));
    for (const item of value) write(item, out);
  } else if (value instanceof CborMap) {
    out.push(...head(5, BigInt(value.entries.length)));
    for (const [k, v] of value.entries) {
      write(k, out);
      write(v, out);
    }
  } else if (value instanceof CborTag) {
    out.push(...head(6, BigInt(value.tag)));
    write(value.item, out);
  } else {
    out.push(...value.bytes);
  }
}

export function cbor(value: Cbor): Uint8Array {
  const out: number[] = [];
  write(value, out);
  return Uint8Array.from(out);
}
