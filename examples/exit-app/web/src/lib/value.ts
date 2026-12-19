/**
 * Multi-asset values as the transaction check counts them: a map from unit to a signed quantity, where a unit is
 * "lovelace" or policy id hex followed by asset name hex (the Blockfrost unit form the builder API uses).
 */
export const LOVELACE = 'lovelace';

export type Value = Map<string, bigint>;

export function emptyValue(): Value {
  return new Map();
}

export function unitOf(policyId: string, assetName: string): string {
  return policyId + assetName;
}

export function lovelaceOf(value: Value): bigint {
  return value.get(LOVELACE) ?? 0n;
}

export function addInto(target: Value, source: Value, sign: 1n | -1n = 1n): Value {
  for (const [unit, quantity] of source) {
    const next = (target.get(unit) ?? 0n) + sign * quantity;
    if (next === 0n) target.delete(unit);
    else target.set(unit, next);
  }
  return target;
}

export function sum(values: Value[]): Value {
  const out = emptyValue();
  for (const value of values) addInto(out, value);
  return out;
}

export function minus(left: Value, right: Value): Value {
  return addInto(addInto(emptyValue(), left), right, -1n);
}

/** Every unit of {@code a} and {@code b}, lovelace first, then sorted. */
export function unitsOf(...values: Value[]): string[] {
  const units = new Set<string>();
  for (const value of values) for (const unit of value.keys()) units.add(unit);
  return [...units].sort((x, y) => (x === LOVELACE ? -1 : y === LOVELACE ? 1 : x.localeCompare(y)));
}

/** The builder API's value form: { lovelace, assets: [{ unit, quantity }] }, decimal strings. */
export interface ApiValue {
  lovelace: string;
  assets?: { unit: string; quantity: string }[];
}

export function fromApiValue(value: ApiValue): Value {
  const out = emptyValue();
  const add = (unit: string, text: string) => {
    if (!/^\d{1,30}$/.test(text)) throw new Error(`not a decimal quantity: ${text}`);
    if (unit !== LOVELACE && !/^[0-9a-f]{56}([0-9a-f]{2}){0,32}$/.test(unit)) throw new Error(`not a unit: ${unit}`);
    addInto(out, new Map([[unit, BigInt(text)]]));
  };
  add(LOVELACE, value.lovelace);
  for (const asset of value.assets ?? []) add(asset.unit, asset.quantity);
  return out;
}
