/**
 * Which addresses are the user's, from the wallet's own CIP-30 answers (A3, A7). Nothing here comes from the builder,
 * except the programmable-logic-base script hash a smart-wallet address is recognised by (it comes from the manifest,
 * which the hoster pins with `manifestPin`).
 *
 * Two kinds of address, kept apart because they are trusted differently:
 *   - a wallet KEY address: an address the wallet reported (used, unused, change, or the address of one of its
 *     UTxOs) whose payment credential is one of the wallet's keys, or the enterprise address of one of those keys on
 *     the deployment's network (the forced inbox refunds a burn, and a D18 release, to the requester's key address).
 *     Only these count as "yours" for the wallet-value rule, change and the collateral return: the wallet's own key
 *     controls spending them.
 *   - a CIP-113 SMART-WALLET address: one of the deployment's programmable-logic-base scripts (each CIP-113 vault
 *     names its own) as payment credential and one of the wallet's payment or stake keys as stake credential.
 *     Spending it depends on the manifest's script, so it is accepted only as output 0 of a payout kind (the payout
 *     itself) and never counts toward the wallet's value.
 */
import { parseAddress, paymentKeyHash } from './address';
import { fromHex, toHex } from './hex';
import { decodeUtxo, type TxOut } from './txdecode';

/** What the page itself learned from the wallet (CIP-30), never from the builder. */
export interface WalletView {
  /** Every page of getUtxos(), and getCollateral(), as CIP-30 hex. */
  utxos: string[];
  collateral: string[];
  /** getUsedAddresses(), getUnusedAddresses() and getChangeAddress(), raw bytes. */
  addresses: Uint8Array[];
  rewardAddresses: Uint8Array[];
}

export interface Ownership {
  /** Payment key hashes (W). */
  paymentKeys: Set<string>;
  /** Stake key hashes of the wallet's reward addresses. */
  stakeKeys: Set<string>;
  /** Outpoint → output, for every UTxO the wallet reported. */
  utxos: Map<string, TxOut>;
  /** An address the wallet's own payment key controls (see above). */
  isWalletKeyAddress(address: Uint8Array): boolean;
  /**
   * Item 26: a Shelley base, pointer or enterprise address on the deployment's network whose payment credential is
   * one of the wallet's payment keys, whatever its stake credential. Discovery finds a claim by its payment key, so
   * a payout's output 0 to such an address is the user's; change and the collateral return keep the exact rule.
   */
  isWalletPaymentAddress(address: Uint8Array): boolean;
  /** A CIP-113 smart-wallet address owned by one of the wallet's keys (see above). */
  isSmartWallet(address: Uint8Array): boolean;
}

export function enterpriseAddress(keyHash: string, networkId: number): Uint8Array {
  return Uint8Array.of(0x60 | networkId, ...fromHex(keyHash, 28));
}

/** The CIP-113 smart-wallet address of {@code keyHash}: PLB script payment credential, the key as stake credential. */
export function smartWalletAddress(plbScriptHash: string, keyHash: string, networkId: number): Uint8Array {
  return Uint8Array.of(0x10 | networkId, ...fromHex(plbScriptHash, 28), ...fromHex(keyHash, 28));
}

export function ownershipOf(wallet: WalletView, networkId: number, plbScriptHashes: ReadonlySet<string>): Ownership {
  const paymentKeys = new Set<string>();
  const stakeKeys = new Set<string>();
  const utxos = new Map<string, TxOut>();
  const exact = new Set<string>();
  const remember = (address: Uint8Array) => {
    const key = paymentKeyHash(address);
    if (!key) return; // A script, Byron or reward address is never a wallet key address.
    exact.add(toHex(address));
    paymentKeys.add(key);
  };
  for (const hex of [...wallet.utxos, ...wallet.collateral]) {
    const utxo = decodeUtxo(hex);
    utxos.set(utxo.outpoint, utxo.output);
    remember(utxo.output.address);
  }
  wallet.addresses.forEach(remember);
  for (const address of wallet.rewardAddresses) {
    try {
      const view = parseAddress(address);
      if (view.stake?.kind === 'key' && view.payment === null) stakeKeys.add(view.stake.hash);
    } catch {
      // Not a reward address: it adds no key.
    }
  }
  for (const key of paymentKeys) exact.add(toHex(enterpriseAddress(key, networkId)));
  return {
    paymentKeys, stakeKeys, utxos,
    isWalletKeyAddress(address: Uint8Array): boolean {
      return exact.has(toHex(address));
    },
    isWalletPaymentAddress(address: Uint8Array): boolean {
      try {
        const view = parseAddress(address);
        return view.type <= 7 && view.networkId === networkId && view.payment?.kind === 'key'
          && paymentKeys.has(view.payment.hash);
      } catch {
        return false;
      }
    },
    isSmartWallet(address: Uint8Array): boolean {
      try {
        const view = parseAddress(address);
        return view.type <= 3 && view.networkId === networkId && view.payment?.kind === 'script'
          && plbScriptHashes.has(view.payment.hash) && view.stake?.kind === 'key'
          && (paymentKeys.has(view.stake.hash) || stakeKeys.has(view.stake.hash));
      } catch {
        return false;
      }
    }
  };
}
