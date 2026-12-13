/** Display helpers. Amounts stay integers: lovelace is shown as ADA with exact decimals, tokens in base units. */
import { LOVELACE, unitsOf, type Value } from './value';

export function formatAda(lovelace: bigint): string {
  const negative = lovelace < 0n;
  const abs = negative ? -lovelace : lovelace;
  const whole = abs / 1_000_000n;
  const fraction = (abs % 1_000_000n).toString().padStart(6, '0').replace(/0+$/, '');
  return `${negative ? '−' : ''}${whole.toLocaleString('en-US')}${fraction ? `.${fraction}` : ''} ADA`;
}

export function unitLabel(unit: string): string {
  if (unit === LOVELACE) return 'ADA';
  const name = unit.slice(56);
  let text = '';
  try {
    const bytes = Uint8Array.from(name.match(/../g) ?? [], (h) => parseInt(h, 16));
    text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    text = '';
  }
  const label = /^[\x20-\x7e]{1,32}$/.test(text) ? text : name ? `${name.slice(0, 8)}…` : '(no name)';
  return `${label} · ${unit.slice(0, 8)}…`;
}

export function formatQuantity(unit: string, quantity: bigint): string {
  return unit === LOVELACE ? formatAda(quantity) : `${quantity.toLocaleString('en-US')} ${unitLabel(unit)}`;
}

export function formatValue(value: Value): string {
  const units = unitsOf(value);
  if (units.length === 0) return '0 ADA';
  return units.map((unit) => formatQuantity(unit, value.get(unit)!)).join(' + ');
}

export function shortHex(hex: string, keep = 8): string {
  return hex.length <= keep * 2 + 1 ? hex : `${hex.slice(0, keep)}…${hex.slice(-keep)}`;
}

/** "3 h 4 min", "45 s": a remaining or elapsed duration. */
export function formatDuration(ms: number): string {
  const s = Math.max(0, Math.round(ms / 1000));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min ${s % 60} s`;
  const h = Math.floor(m / 60);
  if (h < 48) return `${h} h ${m % 60} min`;
  return `${Math.floor(h / 24)} d ${h % 24} h`;
}

export function formatTime(ms: number): string {
  return new Date(ms).toISOString().replace('T', ' ').replace(/\.\d+Z$/, ' UTC');
}

/**
 * The builder's summary as one line of text: a string as it is, an object as "key: value" pairs (nested values as
 * JSON). It is untrusted, so anything else, or anything that cannot be shown, is dropped rather than rendered.
 */
export function summaryText(summary: unknown): string {
  if (typeof summary === 'string') return summary;
  if (!summary || typeof summary !== 'object' || Array.isArray(summary)) return '';
  try {
    return Object.entries(summary as Record<string, unknown>).filter(([, v]) => v !== null && v !== undefined)
      .map(([k, v]) => `${k}: ${typeof v === 'object' ? JSON.stringify(v) : String(v)}`).join(' · ');
  } catch {
    return '';
  }
}
