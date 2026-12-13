/**
 * CIP-30 wallet access. Adapted from examples/payments-client/src/lib/wallet.ts: the exit app needs signTx, not
 * signData, and reads every page of the wallet's UTxOs plus its collateral, refetched just before each check (A8).
 */
import { bech32Decode } from './bech32';
import { decodeUtxo } from './txdecode';
import { fromHex, toHex } from './hex';
import type { WalletView } from './ownership';

type Paginate = { page: number; limit: number };

export interface Cip30Api {
  getNetworkId(): Promise<number>;
  getUtxos(amount?: string, paginate?: Paginate): Promise<string[] | null | undefined>;
  getCollateral?(params?: { amount: string }): Promise<string[] | null | undefined>;
  getChangeAddress(): Promise<string>;
  getUsedAddresses(paginate?: Paginate): Promise<string[]>;
  getUnusedAddresses?(): Promise<string[]>;
  getRewardAddresses(): Promise<string[]>;
  signTx(tx: string, partialSign?: boolean): Promise<string>;
  submitTx?(tx: string): Promise<string>;
  experimental?: { getCollateral?(params?: { amount: string }): Promise<string[] | null | undefined> };
}

interface InjectedWallet {
  name?: string;
  icon?: string;
  enable(options?: { extensions?: { cip: number }[] }): Promise<Cip30Api>;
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

/** Wallets that inject a CIP-30 entry point. */
export function installedWallets(): WalletDescriptor[] {
  const injected = window.cardano;
  if (!injected) return [];
  return Object.getOwnPropertyNames(injected)
    .filter((key) => typeof injected[key]?.enable === 'function')
    .map((key) => ({
      key,
      name: injected[key]?.name?.trim() || key,
      icon: injected[key]?.icon?.startsWith('data:image/') ? injected[key]!.icon! : ''
    }))
    .sort((left, right) => left.name.localeCompare(right.name));
}

export class UnsupportedWalletError extends Error {}

export interface ConnectedWallet {
  key: string;
  name: string;
  api: Cip30Api;
  networkId: number;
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
  if (typeof api.signTx !== 'function') {
    throw new UnsupportedWalletError(`${descriptor.name} does not implement CIP-30 signTx.`);
  }
  const networkId = await api.getNetworkId();
  if (networkId !== expectedNetworkId) {
    throw new UnsupportedWalletError(`${descriptor.name} is on network id ${networkId} but this deployment is on `
      + `network id ${expectedNetworkId}. Switch the wallet's network.`);
  }
  return { key: descriptor.key, name: descriptor.name, api, networkId };
}

const PAGE = 50;
const MAX_PAGES = 200;

/** Every UTxO the wallet reports: the unpaged answer and every page, deduplicated by outpoint. */
export async function allUtxos(api: Cip30Api): Promise<string[]> {
  const byOutpoint = new Map<string, string>();
  const add = (list: string[] | null | undefined) => {
    let added = 0;
    for (const hex of list ?? []) {
      const outpoint = decodeUtxo(hex).outpoint;
      if (!byOutpoint.has(outpoint)) added++;
      byOutpoint.set(outpoint, hex);
    }
    return added;
  };
  add(await api.getUtxos());
  for (let page = 0; page < MAX_PAGES; page++) {
    let list: string[] | null | undefined;
    try {
      list = await api.getUtxos(undefined, { page, limit: PAGE });
    } catch {
      break; // The wallet does not paginate; the unpaged answer is all it has.
    }
    const added = add(list);
    if (!list || list.length < PAGE || (added === 0 && page > 0)) break;
  }
  return [...byOutpoint.values()];
}

/** 5 ADA as CBOR (an unsigned integer), the form CIP-30 getCollateral takes its amount in. */
export const COLLATERAL_AMOUNT_CBOR = '1a004c4b40';

/** The wallet's collateral UTxOs: asked with a CBOR amount, then with no parameters if the wallet refuses that. */
export async function collateralUtxos(api: Cip30Api): Promise<string[]> {
  const get = api.getCollateral ?? api.experimental?.getCollateral;
  if (!get) return [];
  const self = api.getCollateral ? api : api.experimental;
  try {
    return (await get.call(self, { amount: COLLATERAL_AMOUNT_CBOR })) ?? [];
  } catch {
    try {
      return (await get.call(self)) ?? [];
    } catch {
      return [];
    }
  }
}

/** The most addresses sent to discovery. */
export const MAX_DISCOVERY_ADDRESSES = 1000;

/** What the wallet itself says it owns, read fresh. */
export async function readWalletView(api: Cip30Api): Promise<WalletView & { changeAddress: string;
  addressHex: string[] }> {
  const [utxos, collateral, used, unused, change, rewards] = await Promise.all([
    allUtxos(api), collateralUtxos(api), api.getUsedAddresses().catch(() => [] as string[]),
    api.getUnusedAddresses ? api.getUnusedAddresses().catch(() => [] as string[]) : Promise.resolve([] as string[]),
    api.getChangeAddress(), api.getRewardAddresses().catch(() => [] as string[])
  ]);
  const addresses = [...used, ...unused, change].map(addressBytes);
  const rewardAddresses = rewards.map(addressBytes);
  // Discovery gets every address the wallet knows of: used, unused (a claim may pay a fresh receive address),
  // change, reward, and the address of each of its UTxOs.
  const utxoAddresses = [...utxos, ...collateral].map((hex) => decodeUtxo(hex).output.address);
  return {
    utxos, collateral, addresses, rewardAddresses,
    changeAddress: toHex(addressBytes(change)),
    addressHex: [...new Set([addressBytes(change), ...addresses, ...rewardAddresses, ...utxoAddresses].map(toHex))]
      .slice(0, MAX_DISCOVERY_ADDRESSES)
  };
}
