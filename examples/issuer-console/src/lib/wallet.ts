/**
 * CIP-30 wallets as signers (ADR-066 D3). Each signer connects their own wallet in their own browser; the console
 * asks it to signData the exact body bytes with the address whose key is one of the authority's keys. Private keys
 * stay in the wallet: the console never sees, asks for or sends one.
 *
 * Adapted from examples/payments-client/src/lib/wallet.ts (feature detection, the network check and Yaci DevKit's
 * swapped-argument quirk).
 */
import { bech32Decode } from './bech32';
import { parseCoseSign1 } from './cose';
import { credentialFromAddress } from './credential';
import { equalBytes, fromHex, toHex } from './hex';

export interface DataSignature {
  signature: string;
  key: string;
}

export interface Cip30Api {
  getNetworkId(): Promise<number>;
  getChangeAddress(): Promise<string>;
  getUsedAddresses(paginate?: { page: number; limit: number }): Promise<string[]>;
  getUnusedAddresses?(): Promise<string[]>;
  getRewardAddresses(): Promise<string[]>;
  signData?(address: string, payload: string): Promise<DataSignature>;
}

interface InjectedWallet {
  name?: string;
  icon?: string;
  enable(): Promise<Cip30Api>;
}

declare global {
  interface Window {
    cardano?: Record<string, InjectedWallet | undefined>;
  }
}

export interface WalletDescriptor {
  key: string;
  name: string;
  icon: string;
}

export const DEVKIT_WALLET = 'yacidevkit';

export function installedWallets(): WalletDescriptor[] {
  const injected = window.cardano;
  if (!injected) return [];
  return Object.getOwnPropertyNames(injected)
    .filter((key) => typeof injected[key]?.enable === 'function')
    .map((key) => ({ key, name: injected[key]?.name?.trim() || key,
      icon: injected[key]?.icon?.startsWith('data:image/') ? injected[key]!.icon! : '' }))
    .sort((left, right) => left.name.localeCompare(right.name));
}

/** One address of a connected wallet and the key hash it signs with. */
export interface WalletKey {
  addressHex: string;
  keyHash: string;
}

export interface ConnectedWallet {
  key: string;
  name: string;
  api: Cip30Api;
  networkId: number;
  /** Every key-credential address the wallet reported, deduplicated by key hash. */
  keys: WalletKey[];
}

/** CIP-30 returns addresses as hex bytes; some wallets return bech32. */
export function addressBytes(value: string): Uint8Array {
  const trimmed = value.trim();
  return /^[0-9a-fA-F]+$/.test(trimmed) ? fromHex(trimmed) : bech32Decode(trimmed).bytes;
}

export async function connectWallet(descriptor: WalletDescriptor, expectedNetworkId: number): Promise<ConnectedWallet> {
  const injected = window.cardano?.[descriptor.key];
  if (!injected || typeof injected.enable !== 'function') throw new Error(`${descriptor.name} is no longer available`);
  const api = await injected.enable();
  if (typeof api.signData !== 'function') {
    throw new Error(`${descriptor.name} does not implement CIP-30 signData, which issuer commands require (CIP-8).`);
  }
  const networkId = await api.getNetworkId();
  if (networkId !== expectedNetworkId) {
    throw new Error(`${descriptor.name} is on network id ${networkId} but this chain is bound to address network id `
      + `${expectedNetworkId}. Switch the wallet's network.`);
  }
  const reported = [
    ...await api.getUsedAddresses().catch(() => [] as string[]),
    ...(api.getUnusedAddresses ? await api.getUnusedAddresses().catch(() => [] as string[]) : []),
    await api.getChangeAddress().catch(() => ''),
    ...await api.getRewardAddresses().catch(() => [] as string[]),
  ].filter(Boolean);
  const keys: WalletKey[] = [];
  for (const value of reported) {
    try {
      const bytes = addressBytes(value);
      const credential = credentialFromAddress(bytes);
      if (!keys.some((entry) => entry.keyHash === credential.keyHash)) {
        keys.push({ addressHex: toHex(bytes), keyHash: credential.keyHash });
      }
    } catch {
      // A script or Byron address has no key that signs data.
    }
  }
  return { key: descriptor.key, name: descriptor.name, api, networkId, keys };
}

/** The wallet's keys that belong to the authorities, in the authorities' key order. */
export function matchingKeys(wallet: ConnectedWallet, keys: string[]): WalletKey[] {
  return keys.map((key) => wallet.keys.find((entry) => entry.keyHash === key)).filter((entry): entry is WalletKey =>
    !!entry);
}

/**
 * CIP-30 signData over the exact body with one of the wallet's addresses, checked before it is collected: the COSE
 * payload must be the body and its protected address the one asked for. The DevKit wallet's swapped arguments are
 * detected from its own output and retried once, for that wallet only.
 */
export async function signBody(wallet: ConnectedWallet, signer: WalletKey, body: Uint8Array): Promise<DataSignature> {
  const address = fromHex(signer.addressHex);
  const first = await wallet.api.signData!(signer.addressHex, toHex(body));
  if (signs(first, address, body)) return first;
  const view = safeParse(first.signature);
  if (wallet.key === DEVKIT_WALLET && view?.payload && equalBytes(view.payload, address)) {
    const swapped = await wallet.api.signData!(toHex(body), signer.addressHex);
    if (signs(swapped, address, body)) return swapped;
  }
  throw new Error('The wallet signed different bytes or a different address than requested; nothing was collected.');
}

function signs(result: DataSignature, address: Uint8Array, body: Uint8Array): boolean {
  const view = safeParse(result?.signature);
  return !!view && !!view.payload && !!view.protectedAddress && view.hashed !== true
    && equalBytes(view.payload, body) && equalBytes(view.protectedAddress, address);
}

function safeParse(hex: string | undefined) {
  try {
    return hex ? parseCoseSign1(fromHex(hex)) : null;
  } catch {
    return null;
  }
}
