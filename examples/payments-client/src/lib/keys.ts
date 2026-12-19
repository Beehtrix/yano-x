/**
 * The ledger's state keys the exit proofs need, derived here (review E6, P5-8) and checked against the Java
 * derivations by the exit app's shared scenario vectors: the local keys under "ap/", and their physical form, which
 * on a composite chain is CompositeCommitmentV1.componentKey = "yano-composite-state-v1\0" ‖ u8 len(id) ‖ id ‖
 * u16 len(local) ‖ local.
 */
import { concat } from './cbor';
import { fromHex, toHex } from './hex';
import { depositId, laneId, openVaultId } from './lanes';

const ascii = new TextEncoder();
const PREFIX = ascii.encode('ap/');
const COMPONENT_DOMAIN = ascii.encode('yano-composite-state-v1\0');

/** Standalone keys are themselves; a composite component's are wrapped with its id. */
export function physicalKey(local: Uint8Array, componentId?: string | null): Uint8Array {
  if (!componentId) return local;
  if (!/^[a-z][a-z0-9-]{0,62}$/.test(componentId)) throw new Error('not a component id');
  if (local.length === 0 || local.length > 65_535) throw new Error('local key length');
  const id = ascii.encode(componentId);
  const out = concat(COMPONENT_DOMAIN, Uint8Array.of(id.length), id, Uint8Array.of(local.length >> 8, local.length & 0xff),
    local);
  if (out.length > 256) throw new Error('composite physical state key exceeds 256 bytes');
  return out;
}

const local = (...parts: (string | Uint8Array)[]): Uint8Array =>
  concat(PREFIX, ...parts.map((part) => (typeof part === 'string' ? ascii.encode(part) : part)));

function u64(value: number | bigint): Uint8Array {
  const out = new Uint8Array(8);
  new DataView(out.buffer).setBigUint64(0, BigInt(value));
  return out;
}

/** The ledger's local keys (AssetPaymentsContract, PayoutConfirmation, DepositAdmission). */
export const LocalKeys = {
  exitLeaf: (vaultId: string, accountId: string) => local('x/', fromHex(vaultId, 32), fromHex(accountId, 28)),
  claimSequence: () => local('claim-seq'),
  claimIndex: (sequence: number | bigint) => local('claim-index/', u64(sequence)),
  claimLeaf: (claimId: string) => local('claim/', fromHex(claimId, 32)),
  claimStatus: (claimId: string) => local('claim-status/', fromHex(claimId, 32)),
  domainStatus: () => local('domain-status'),
  forced: (requestId: string) => local('forced/', fromHex(requestId, 32)),
  deposit: (depositIdHex: string) => local('deposit/', fromHex(depositIdHex, 32)),
};

/** The physical key hex of a local key on this chain. */
export const keyHex = (localKey: Uint8Array, componentId?: string | null): string =>
  toHex(physicalKey(localKey, componentId));

/**
 * GatewayIds.laneOf: the lane of a value's one native asset, else the OpenVaultId (no native asset, or several).
 * {@code units} are the output's native asset units (policy id ‖ asset name hex), lovelace excluded.
 */
export function laneOf(domainId: string, units: string[]): string {
  const distinct = [...new Set(units)];
  if (distinct.length !== 1) return openVaultId(domainId);
  const unit = distinct[0];
  return laneId(domainId, { policyId: unit.slice(0, 56), assetName: unit.slice(56) });
}

/** The record key of a deposit at a dedicated vault (scope: its vault id). */
export function dedicatedDepositKey(vaultId: string, txId: string, index: number, componentId?: string | null): string {
  return keyHex(LocalKeys.deposit(depositId(vaultId, txId, index)), componentId);
}

/** The record key of a deposit at the open vault (scope: laneOf its native assets), as OpenVaultTxBuilder.depositKey. */
export function openDepositKey(domainId: string, units: string[], txId: string, index: number,
                               componentId?: string | null): { scope: string; keyHex: string } {
  const scope = laneOf(domainId, units);
  return { scope, keyHex: keyHex(LocalKeys.deposit(depositId(scope, txId, index)), componentId) };
}
