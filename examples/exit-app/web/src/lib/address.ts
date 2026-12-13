/**
 * Shelley address anatomy (CIP-19), only as far as the transaction check needs it: the network id and the payment
 * credential (key hash or script hash) of a raw address, and the stake key hash of a reward address.
 */
import { addressToBech32 } from './bech32';
import { toHex } from './hex';

export interface Credential {
  kind: 'key' | 'script';
  hash: string;
}

export interface AddressView {
  /** The CIP-19 header type (0-7 base/pointer/enterprise, 8 Byron, 14-15 reward). */
  type: number;
  /** The network id in the header, or null for a Byron address. */
  networkId: number | null;
  payment: Credential | null;
  stake: Credential | null;
}

export function parseAddress(address: Uint8Array): AddressView {
  if (address.length === 0) throw new Error('an empty address');
  const type = address[0] >> 4;
  const networkId = type === 8 ? null : address[0] & 0x0f;
  const cred = (kindBit: number, from: number): Credential | null => address.length >= from + 28
    ? { kind: kindBit ? 'script' : 'key', hash: toHex(address.slice(from, from + 28)) } : null;
  if (type <= 3) {
    if (address.length !== 57) throw new Error('a base address is 57 bytes');
    return { type, networkId, payment: cred(type & 1, 1), stake: cred(type & 2, 29) };
  }
  if (type === 4 || type === 5) return { type, networkId, payment: cred(type & 1, 1), stake: null };
  if (type === 6 || type === 7) {
    if (address.length !== 29) throw new Error('an enterprise address is 29 bytes');
    return { type, networkId, payment: cred(type & 1, 1), stake: null };
  }
  if (type === 14 || type === 15) {
    if (address.length !== 29) throw new Error('a reward address is 29 bytes');
    return { type, networkId, payment: null, stake: cred(type & 1, 1) };
  }
  if (type === 8) return { type, networkId, payment: null, stake: null };
  throw new Error(`unknown address type ${type}`);
}

/** The payment key hash of an address, or null for a script, Byron or reward address. */
export function paymentKeyHash(address: Uint8Array): string | null {
  try {
    const view = parseAddress(address);
    return view.payment?.kind === 'key' ? view.payment.hash : null;
  } catch {
    return null;
  }
}

/** Bech32 for display; the raw hex when the address is not a Shelley one. */
export function displayAddress(address: Uint8Array): string {
  try {
    if (parseAddress(address).type === 8) return toHex(address);
    return addressToBech32(address);
  } catch {
    return toHex(address);
  }
}
