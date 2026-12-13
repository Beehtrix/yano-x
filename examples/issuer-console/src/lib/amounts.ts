/** Base units and display units (the registry's decimals; display metadata only). */
export function formatUnits(value: string | bigint, decimals: number): string {
  const amount = BigInt(value);
  if (decimals === 0) return amount.toString();
  const scale = 10n ** BigInt(decimals);
  const whole = amount / scale;
  const fraction = (amount % scale).toString().padStart(decimals, '0').replace(/0+$/, '');
  return fraction ? `${whole}.${fraction}` : whole.toString();
}

/** A decimal amount typed in display units as base units; refuses more decimals than the asset has. */
export function toBaseUnits(text: string, decimals: number): bigint {
  const value = text.trim().replace(/_/g, '');
  if (!/^\d+(\.\d+)?$/.test(value)) throw new Error('enter an amount like 12.5');
  const [whole, fraction = ''] = value.split('.');
  if (fraction.length > decimals) throw new Error(`this asset has ${decimals} decimals`);
  return BigInt(whole) * 10n ** BigInt(decimals) + BigInt((fraction + '0'.repeat(decimals)).slice(0, decimals) || '0');
}
