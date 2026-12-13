/**
 * Credentials and account ids, copied from examples/payments-client/src/lib/intents.ts (CardanoCredential and
 * WalletAuthorizer.accountId):
 *
 *   AccountId  blake2b-224("acct\0" || credential kind || key hash)
 *   KeyHash    blake2b-224(Ed25519 public key)
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { concat } from './cbor';
import { toHex } from './hex';

const ACCOUNT_TAG = new TextEncoder().encode('acct\0');

/** The key hash of an Ed25519 public key: blake2b-224, as Cardano and the ledger's COSE_Key check use it. */
export function keyHashOf(publicKey: Uint8Array): string {
  return toHex(blake2b(publicKey, { dkLen: 28 }));
}

// ------------------------------------------------------------------ credentials (CardanoCredential)

export const PAYMENT_KEY = 0;
export const STAKE_KEY = 1;

export interface Credential {
  kind: number;
  keyHash: string;
  addressNetworkId: number;
  accountId: string;
}

/**
 * The credential CIP-30 signs with for a raw Shelley address (CIP-0030 l.354): the payment key for base (types 0,
 * 2), pointer (4) and enterprise (6) addresses, the stake key for a reward address (14). Script payment parts and
 * Byron addresses have no key a wallet signs with and are refused.
 */
export function credentialFromAddress(address: Uint8Array): Credential {
  if (address.length < 29) throw new Error('address too short');
  const type = address[0] >> 4;
  const network = address[0] & 0x0f;
  let kind: number;
  if (type === 0 || type === 2) {
    if (address.length !== 57) throw new Error('address length does not match its type');
    kind = PAYMENT_KEY;
  } else if (type === 6) {
    if (address.length !== 29) throw new Error('address length does not match its type');
    kind = PAYMENT_KEY;
  } else if (type === 4) {
    requirePointer(address);
    kind = PAYMENT_KEY;
  } else if (type === 14) {
    if (address.length !== 29) throw new Error('address length does not match its type');
    kind = STAKE_KEY;
  } else {
    throw new Error(`address type ${type} has no key credential a CIP-30 wallet signs with`);
  }
  const keyHash = address.slice(1, 29);
  return { kind, keyHash: toHex(keyHash), addressNetworkId: network, accountId: accountId(kind, keyHash) };
}

function requirePointer(address: Uint8Array): void {
  let offset = 29;
  for (let i = 0; i < 3; i++) {
    let read = 0;
    for (;;) {
      if (offset >= address.length || ++read > 10) throw new Error('malformed pointer address');
      if ((address[offset++] & 0x80) === 0) break;
    }
  }
  if (offset !== address.length) throw new Error('malformed pointer address');
}

export function accountId(kind: number, keyHash: Uint8Array): string {
  return toHex(blake2b(concat(ACCOUNT_TAG, Uint8Array.of(kind), keyHash), { dkLen: 28 }));
}
