/**
 * What the browser takes from the deployment manifest ("yano-x-exit-manifest/v1") for its checks. The builder
 * serves the manifest, so it is pinned by the hoster, not by the user; it decides which script addresses an output
 * may pay and which script reward accounts may be withdrawn from, never how much of the wallet's value may leave.
 *
 * Fields read (names agreed with the builder), only from the pinned view (pinnedView: never under l1, nodes,
 * builderVersion, proofSources or dataAvailabilityLabel):
 *   networkId, chainId                      numbers / strings
 *   slotConfig { zeroTimeMs, zeroSlot, slotLengthMs }
 *   forcedInbox { policyId, address }       the inbox minting policy and address
 *   any key named "...address" / "...addresses" (hex or bech32) whose address has a script payment credential, except
 *     under "anchor": the allow-listed script outputs (vaults, shards, open vault, inbox, exit thread)
 *   any "exitDelegateHash" and every entry of a "withdrawalScriptHashes" list: script reward credentials a
 *     transaction may withdraw from (open-vault exit delegate, CIP-113 delegates)
 *   cip113Vaults[] { vaultId, deployment { plbHash } }: each CIP-113 vault's programmable logic base, the payment
 *     credential of the smart wallets it pays (vaults may differ; the top-level scalar the builder also serves is not
 *     read)
 */
import { sha256 } from '@noble/hashes/sha2.js';
import { parseAddress } from './address';
import { bech32Decode } from './bech32';
import { fromHex, toHex } from './hex';

export interface SlotConfig {
  zeroTimeMs: number;
  zeroSlot: number;
  slotLengthMs: number;
}

export interface Deployment {
  networkId: number;
  chainId: string;
  slotConfig: SlotConfig | null;
  inboxPolicyId: string | null;
  inboxAddress: string | null;
  /** Hex of every allow-listed script address. */
  scriptAddresses: Set<string>;
  withdrawalScriptHashes: Set<string>;
  /** Each CIP-113 vault's programmable logic base script hash, by vault id (lower-case hex). */
  plbByVault: Map<string, string>;
  /** Every pinned programmable logic base: a smart wallet under any of them is recognised as the user's. */
  plbScriptHashes: Set<string>;
}

export type Manifest = Record<string, unknown>;

const HASH28 = /^[0-9a-f]{56}$/;

function addressHex(text: string): string | null {
  const value = text.trim();
  try {
    return /^[0-9a-fA-F]+$/.test(value) ? toHex(fromHex(value)) : toHex(bech32Decode(value).bytes);
  } catch {
    return null;
  }
}

function record(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : null;
}

function hash28(value: unknown): string | null {
  return typeof value === 'string' && HASH28.test(value.toLowerCase()) ? value.toLowerCase() : null;
}

/**
 * Item 24: the deployment is read from exactly the object the pin hashes, the served manifest without
 * {@link PIN_EXCLUDED_FIELDS}. Those fields (the builder's L1 tip, its node list, its version) are telemetry: shown,
 * and used for the clock when the manifest has no slot configuration, but never searched for addresses or credentials.
 */
export function deploymentOf(served: Manifest, documentOnly = false): Deployment {
  // With a link's pin (ADR-072 D8), only the node's document is pinned, so only it is read.
  const manifest = documentOnly ? documentView(served) : pinnedView(served);
  const networkId = Number(manifest.networkId);
  if (!Number.isInteger(networkId) || networkId < 0 || networkId > 15) throw new Error('the manifest has no network id');
  const deployment: Deployment = {
    networkId,
    chainId: typeof manifest.chainId === 'string' ? manifest.chainId : '',
    slotConfig: null,
    inboxPolicyId: null,
    inboxAddress: null,
    scriptAddresses: new Set(),
    withdrawalScriptHashes: new Set(),
    plbByVault: new Map(),
    plbScriptHashes: new Set()
  };
  const slots = record(manifest.slotConfig);
  if (slots && [slots.zeroTimeMs, slots.zeroSlot, slots.slotLengthMs].every((n) => Number.isFinite(Number(n)))
    && Number(slots.slotLengthMs) > 0) {
    deployment.slotConfig = { zeroTimeMs: Number(slots.zeroTimeMs), zeroSlot: Number(slots.zeroSlot),
      slotLengthMs: Number(slots.slotLengthMs) };
  }
  const inbox = record(manifest.forcedInbox);
  deployment.inboxPolicyId = hash28(inbox?.policyId);
  deployment.inboxAddress = typeof inbox?.address === 'string' ? addressHex(inbox.address) : null;

  const addScriptAddress = (text: unknown) => {
    if (typeof text !== 'string') return;
    const hex = addressHex(text);
    if (!hex) return;
    try {
      const view = parseAddress(fromHex(hex));
      if (view.payment?.kind === 'script' && view.networkId === networkId) deployment.scriptAddresses.add(hex);
    } catch {
      // Not an address: ignored.
    }
  };
  const walk = (node: unknown, key: string) => {
    if (key === 'anchor') return;
    if (Array.isArray(node)) {
      for (const item of node) {
        if (/addresses$/i.test(key)) addScriptAddress(item);
        else if (key === 'withdrawalScriptHashes') {
          const hash = hash28(item);
          if (hash) deployment.withdrawalScriptHashes.add(hash);
        } else walk(item, key);
      }
      return;
    }
    const object = record(node);
    if (!object) {
      if (/address$/i.test(key)) addScriptAddress(node);
      if (key === 'exitDelegateHash' && hash28(node)) deployment.withdrawalScriptHashes.add(hash28(node)!);
      return;
    }
    for (const [child, value] of Object.entries(object)) walk(value, child);
  };
  walk(manifest, '');

  // Item 25: the PLB of each CIP-113 vault, from its own entry. A vault named twice with different PLBs gets none.
  const conflicting = new Set<string>();
  for (const entry of Array.isArray(manifest.cip113Vaults) ? manifest.cip113Vaults : []) {
    const vault = record(entry);
    const vaultId = typeof vault?.vaultId === 'string' && /^[0-9a-fA-F]{64}$/.test(vault.vaultId)
      ? vault.vaultId.toLowerCase() : null;
    const plb = hash28(record(vault?.deployment)?.plbHash);
    if (!vaultId || !plb) continue;
    deployment.plbScriptHashes.add(plb);
    const known = deployment.plbByVault.get(vaultId);
    if (known !== undefined && known !== plb) conflicting.add(vaultId);
    else deployment.plbByVault.set(vaultId, plb);
  }
  for (const vaultId of conflicting) deployment.plbByVault.delete(vaultId);
  return deployment;
}

/** The L1 slot at {@code ms} under the Shelley-era linear conversion. */
export function slotAt(config: SlotConfig, ms: number): bigint {
  return BigInt(config.zeroSlot) + BigInt(Math.floor((ms - config.zeroTimeMs) / config.slotLengthMs));
}

export function timeOfSlot(config: SlotConfig, slot: bigint): number {
  return config.zeroTimeMs + Number(slot - BigInt(config.zeroSlot)) * config.slotLengthMs;
}

/** Top-level fields of the served manifest that change between builders or over time, left out of the pin. */
export const PIN_EXCLUDED_FIELDS = ['l1', 'builderVersion', 'nodes', 'proofSources', 'dataAvailabilityLabel'];

/** JSON with every object's keys sorted (by UTF-16 code unit) and no whitespace. */
export function canonicalJson(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map((item) => canonicalJson(item ?? null)).join(',')}]`;
  const object = record(value);
  if (object) {
    return `{${Object.keys(object).filter((key) => object[key] !== undefined).sort()
      .map((key) => `${JSON.stringify(key)}:${canonicalJson(object[key])}`).join(',')}}`;
  }
  return JSON.stringify(value ?? null);
}

/**
 * The manifest pin (item 1b): sha256, hex, of the UTF-8 canonical JSON of the manifest the builder serves, without
 * {@link PIN_EXCLUDED_FIELDS}. The hoster copies it from the deployment panel into exit-app.json as `manifestPin`;
 * the page then refuses a builder that serves any other manifest (other script addresses, smart-wallet credential,
 * inbox or withdrawal credentials).
 */
export function manifestPin(manifest: Manifest): string {
  return toHex(sha256(new TextEncoder().encode(canonicalJson(pinnedView(manifest)))));
}

/**
 * Top-level fields the builder derives from the deployment manifest and adds to what it serves (its trust label, its
 * flattened allow lists, the vault list it offers). They are not in the document a node publishes.
 */
export const BUILDER_DERIVED_FIELDS = ['trustLabel', 'allowLists', 'programmableLogicBaseScriptHash', 'vaults'];

/**
 * ADR-072 D8: the served manifest as the node's document, without the builder's telemetry and derived fields. A node's
 * `payments/deployment` digest, which the payments client links as `?manifestPin=`, is the sha256 of its canonical
 * JSON ({@link documentPin}); with such a pin the page reads the deployment only from this view, so nothing the
 * builder adds can widen it.
 */
export function documentView(manifest: Manifest): Manifest {
  return Object.fromEntries(Object.entries(pinnedView(manifest))
    .filter(([key]) => !BUILDER_DERIVED_FIELDS.includes(key)));
}

/**
 * The served manifest with its builder-derived vault list cut to the vaults the node's document names (its dedicated
 * and CIP-113 vaults), each with the kind of the document list that names it: under a link pin, the vault picker
 * offers nothing the pinned document does not name, and a builder's entry cannot change how a vault is treated.
 */
export function withDocumentVaults(served: Manifest): Manifest {
  const kinds = new Map<string, string>();
  for (const [list, kind] of [[served.dedicatedVaults, 'DEDICATED'], [served.cip113Vaults, 'CIP113']] as const) {
    if (!Array.isArray(list)) continue;
    for (const entry of list) {
      const id = record(entry)?.vaultId;
      if (typeof id === 'string') kinds.set(id.toLowerCase(), kind);
    }
  }
  const vaults = Array.isArray(served.vaults) ? served.vaults.flatMap((entry) => {
    const id = record(entry)?.vaultId;
    const kind = typeof id === 'string' ? kinds.get(id.toLowerCase()) : undefined;
    return kind ? [{ ...record(entry), kind }] : [];
  }) : [];
  return { ...served, vaults };
}

/** The digest a node publishes for the manifest the builder serves: the pin of {@link documentView}. */
export function documentPin(manifest: Manifest): string {
  return toHex(sha256(new TextEncoder().encode(canonicalJson(documentView(manifest)))));
}

/** The served manifest without {@link PIN_EXCLUDED_FIELDS}: what the pin hashes and all that deploymentOf reads. */
export function pinnedView(manifest: Manifest): Manifest {
  // Own data properties only (item 37): a JSON key "__proto__" stays an own key, so it is hashed and never inherited.
  return Object.fromEntries(Object.entries(manifest).filter(([key]) => !PIN_EXCLUDED_FIELDS.includes(key)));
}
