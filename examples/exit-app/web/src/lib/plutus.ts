/**
 * Plutus Data as the forced-request check reads it (A1): constructors, integers, byte strings and lists, from any
 * valid CBOR serialization (definite or indefinite lists, chunked byte strings), compared by meaning, not by bytes.
 */
import { readAll, type Item } from './cbor';
import { toHex } from './hex';

export type PlutusData =
  | { constr: number; fields: PlutusData[] }
  | { int: bigint }
  | { bytes: string }
  | { list: PlutusData[] }
  | { map: [PlutusData, PlutusData][] };

function fromItem(item: Item): PlutusData {
  switch (item.kind) {
    case 'uint':
    case 'nint':
      return { int: item.value };
    case 'bytes':
      return { bytes: toHex(item.value) };
    case 'array':
      return { list: item.items.map(fromItem) };
    case 'map':
      return { map: item.entries.map(([k, v]) => [fromItem(k), fromItem(v)]) };
    case 'tag': {
      const tag = Number(item.tag);
      const fields = (inner: Item) => {
        if (inner.kind !== 'array') throw new Error('constructor fields are not a list');
        return inner.items.map(fromItem);
      };
      if (tag >= 121 && tag <= 127) return { constr: tag - 121, fields: fields(item.item) };
      if (tag >= 1280 && tag <= 1400) return { constr: tag - 1280 + 7, fields: fields(item.item) };
      if (tag === 102) {
        const inner = item.item;
        if (inner.kind !== 'array' || inner.items.length !== 2 || inner.items[0].kind !== 'uint') {
          throw new Error('a general constructor is [index, fields]');
        }
        return { constr: Number(inner.items[0].value), fields: fields(inner.items[1]) };
      }
      if (tag === 2 || tag === 3) {
        if (item.item.kind !== 'bytes') throw new Error('a big integer tag wraps bytes');
        let n = 0n;
        for (const byte of item.item.value) n = (n << 8n) | BigInt(byte);
        return { int: tag === 2 ? n : -1n - n };
      }
      throw new Error(`tag ${tag} is not Plutus Data`);
    }
    default:
      throw new Error('not Plutus Data');
  }
}

export function decodePlutusData(bytes: Uint8Array): PlutusData {
  return fromItem(readAll(bytes));
}

export const constr = (index: number, ...fields: PlutusData[]): PlutusData => ({ constr: index, fields });
export const int = (n: bigint): PlutusData => ({ int: n });
export const bytesData = (hex: string): PlutusData => ({ bytes: hex.toLowerCase() });

export function equalData(a: PlutusData, b: PlutusData): boolean {
  if ('constr' in a) {
    return 'constr' in b && a.constr === b.constr && a.fields.length === b.fields.length
      && a.fields.every((field, i) => equalData(field, b.fields[i]));
  }
  if ('int' in a) return 'int' in b && a.int === b.int;
  if ('bytes' in a) return 'bytes' in b && a.bytes === b.bytes;
  if ('list' in a) {
    return 'list' in b && a.list.length === b.list.length && a.list.every((x, i) => equalData(x, b.list[i]));
  }
  return 'map' in b && a.map.length === b.map.length
    && a.map.every(([k, v], i) => equalData(k, b.map[i][0]) && equalData(v, b.map[i][1]));
}

/** What a forced request asks for, as the user entered it (A1). */
export interface ForcedRequestSpec {
  accountId: string;
  /** A vault or lane id (a withdrawal) or a deposit id (a D18 release). */
  vaultId: string;
  /** An exact amount, or null for ALL. */
  amount: bigint | null;
  recipient: string;
  requesterKeyHash: string;
}

/**
 * ForcedWithdrawalV1 = Constr 0 [account_id, vault_id, amount, recipient, requester_key_hash, posted_at_ms], amount
 * Constr 0 [int] or Constr 1 [] (ALL). Returns null when {@code datum} has that shape with these values and any
 * postedAtMs, which it returns; a reason otherwise.
 */
export function matchForcedDatum(datum: Uint8Array, spec: ForcedRequestSpec): { postedAtMs: bigint } | string {
  let data: PlutusData;
  try {
    data = decodePlutusData(datum);
  } catch (error) {
    return `the inbox datum is not Plutus Data (${error instanceof Error ? error.message : error})`;
  }
  if (!('constr' in data) || data.constr !== 0 || data.fields.length !== 6) return 'the inbox datum is not a request';
  const posted = data.fields[5];
  if (!('int' in posted) || posted.int < 0n) return 'the inbox datum has no posting time';
  const want = constr(0, bytesData(spec.accountId), bytesData(spec.vaultId),
    spec.amount === null ? constr(1) : constr(0, int(spec.amount)), bytesData(spec.recipient),
    bytesData(spec.requesterKeyHash), int(posted.int));
  if (!equalData(data, want)) {
    const names = ['account', 'vault or deposit id', 'amount', 'recipient', 'requester'];
    const which = names.filter((_, i) => !equalData((data as { fields: PlutusData[] }).fields[i],
      (want as { fields: PlutusData[] }).fields[i]));
    return `the inbox datum's ${which.join(', ')} differ from what you entered`;
  }
  return { postedAtMs: posted.int };
}
