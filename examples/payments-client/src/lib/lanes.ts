/**
 * ADR-065 D2 identifiers, recomputed here so the client never takes a lane's identity from the node or a ticker:
 *
 *   laneId(asset)  = blake2b-256("yano-asset-gateway-vault-v1\0" || CBOR [domain_id, [policy_id, asset_name], 1])
 *   OpenVaultId    = blake2b-256("yano-asset-gateway-open-vault-v1\0" || CBOR [domain_id])
 *
 * Dedicated vaults use ordinal 0, so a lane id never equals a vault id. GatewayIds.java is the reference.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import type { AssetView, VaultView } from './api';
import { concat, encode } from './cbor';
import { fromHex, toHex } from './hex';

const ascii = new TextEncoder();
const VAULT_TAG = ascii.encode('yano-asset-gateway-vault-v1\0');
const OPEN_VAULT_TAG = ascii.encode('yano-asset-gateway-open-vault-v1\0');

export interface AssetRef {
  policyId: string;
  assetName: string;
}

export function vaultId(domainId: string, asset: AssetRef, ordinal: number): string {
  return toHex(blake2b(concat(VAULT_TAG, encode([fromHex(domainId, 32),
    [fromHex(asset.policyId), fromHex(asset.assetName)], ordinal])), { dkLen: 32 }));
}

export function laneId(domainId: string, asset: AssetRef): string {
  if (asset.policyId.length !== 56) throw new Error('a lane holds a native asset (a 28-byte policy id)');
  return vaultId(domainId, asset, 1);
}

export function openVaultId(domainId: string): string {
  return toHex(blake2b(concat(OPEN_VAULT_TAG, encode([fromHex(domainId, 32)])), { dkLen: 32 }));
}

/** The asset unit the API takes: lovelace, or policy id and asset name in hex. */
export function unitOf(asset: AssetRef): string {
  return asset.policyId ? asset.policyId + asset.assetName : 'lovelace';
}

export function assetView(asset: AssetRef): AssetView {
  return { policyId: asset.policyId, assetName: asset.assetName, unit: unitOf(asset), ada: !asset.policyId };
}

/** A lane entry of info whose id is not laneId(domain, asset): a node that misreports identity. */
export function laneIdMismatch(domainId: string | undefined, vault: Pick<VaultView, 'vaultId' | 'asset' | 'kind'>):
  boolean {
  if (!domainId || vault.kind !== 'LANE' || vault.asset.ada) return false;
  return laneId(domainId, vault.asset) !== vault.vaultId;
}

/** The asset name as text when it is printable ASCII, else null (display only). */
export function assetNameText(assetNameHex: string): string | null {
  if (!assetNameHex) return null;
  const bytes = fromHex(assetNameHex);
  return bytes.every((byte) => byte >= 0x20 && byte < 0x7f) ? String.fromCharCode(...bytes) : null;
}

const DEPOSIT_TAG = ascii.encode('yano-asset-gateway-deposit-v1\0');

/**
 * GatewayIds.depositId: blake2b-256("yano-asset-gateway-deposit-v1\0" || CBOR [scope_id, tx_id, output_index]), where
 * the scope is a dedicated vault id, a lane id, or the OpenVaultId (ADR-059 D4, ADR-065 D2).
 */
export function depositId(scopeId: string, txId: string, outputIndex: number): string {
  if (!Number.isSafeInteger(outputIndex) || outputIndex < 0) throw new Error('an output index is a natural number');
  return toHex(blake2b(concat(DEPOSIT_TAG, encode([fromHex(scopeId, 32), fromHex(txId, 32), outputIndex])),
    { dkLen: 32 }));
}

const HASH_BYTES = 28;

/** CardanoAddresses.canonicalPointer: three shortest-form naturals within the Conway limits, nothing after them. */
function canonicalPointer(raw: Uint8Array): boolean {
  let position = 1 + HASH_BYTES;
  for (let natural = 0; natural < 3; natural++) {
    const start = position;
    if (position >= raw.length || raw[position] === 0x80) return false;
    let value = 0n;
    while (position < raw.length && (raw[position] & 0x80) !== 0) {
      value = value * 128n + BigInt(raw[position] & 0x7f);
      position++;
    }
    if (position >= raw.length || position - start + 1 > 9) return false;
    value = value * 128n + BigInt(raw[position] & 0x7f);
    position++;
    if (value >= (natural === 0 ? 1n << 32n : 1n << 16n)) return false;
  }
  return position === raw.length;
}

/**
 * CardanoAddresses.payableRefundAddress (ADR-065 D7): the open vault can refund only to a payment-bearing Shelley
 * address (header types 0-7, a canonical pointer) of the domain's network whose payment credential is not the open
 * vault's script. A deposit with any other refund address is recorded DATUM_MALFORMED.
 */
export function payableRefundAddress(raw: Uint8Array, networkId: number, openVaultScriptHash: string): boolean {
  if (raw.length === 0 || (raw[0] & 0x0f) !== networkId || openVaultScriptHash.length !== 2 * HASH_BYTES) return false;
  const type = raw[0] >> 4;
  const shaped = type <= 3 ? raw.length === 1 + 2 * HASH_BYTES
    : type <= 5 ? raw.length > 1 + HASH_BYTES && canonicalPointer(raw)
      : type <= 7 ? raw.length === 1 + HASH_BYTES : false;
  if (!shaped) return false;
  return (type & 1) === 0 || toHex(raw.slice(1, 1 + HASH_BYTES)) !== openVaultScriptHash;
}
