/**
 * Wallet proof saving (ADR-059 D8g §7, design §2.1, R12, R17): at each new anchored root (in exit mode, the frozen
 * one, kept for good), the client saves the proofs the holder's exits need, the set FrozenSnapshotPlan names:
 *   - essential: the exit leaf of every vault or lane the account lists; the domain-status leaf; the RESERVED claims
 *     paying the holder's keys, found through the anchored claim index (claim-seq, claim-index/i, each leaf and
 *     status, all proved), not through one page of account withdrawals; every deposit-shaped output refundable to the
 *     holder; the holder's pending forced requests (record or absence);
 *   - then, within the cap: every other deposit-shaped output at each vault or lane where the holder holds value
 *     (other users' credited deposits included: a BalanceExit may first need to Accept them by proof).
 * Keys are derived here (keys.ts), never asked of the node. Every proof is checked against the target root (MPF
 * inclusion or absence) before it is kept; one that fails keeps nothing from that attempt. A plan that could not be
 * completed (outputs truncated, the claim scan bounded, the cap reached) is kept apart as a partial set and never
 * replaces the last complete one. The file is the exit app's snapshot format (version 1, ANCHORED), public data only.
 *
 * The target root is the one the node reports (anchor/commitment, or the frozen height's block); the exit app checks
 * every saved proof again against the root it reads from L1 when the proofs are used.
 */
import type { AccountView, Info, PaymentsApi } from './api';
import { readAll } from './cbor';
import { fromHex, toHex } from './hex';
import { dedicatedDepositKey, keyHex, LocalKeys, openDepositKey } from './keys';
import { verifyMpfExclusion, verifyMpfInclusion } from './mpf';

export const MAX_SAVED_PROOFS = 2_000;
/** Outputs read per address; more makes the plan partial. */
export const MAX_OUTPUTS_PER_ADDRESS = 1_000;
/** Claims of the anchored index scanned per attempt, newest first, as the exit app's claim scan; more is partial. */
export const MAX_CLAIMS_SCANNED = 256;
export const MAX_SAVED_BYTES = 4 * 1024 * 1024;

/** One output at an address, as a Blockfrost-compatible L1 API lists it. */
export interface VaultOutput {
  txId: string;
  index: number;
  /** The inline datum, hex; null when the output has none. */
  datumHex: string | null;
  /** Native asset units (policy id ‖ asset name hex) with positive quantities; lovelace is not listed. */
  units: string[];
}

/** The root the proofs are saved under: the latest anchor, or in exit mode the frozen one. */
export interface SaveTarget {
  height: number;
  stateRoot: string;
  frozen: boolean;
  transactionHash?: string;
  l1Slot?: number;
}

/** A node's proof envelope for one key at one height, exactly as the state proof route answers it. */
export interface ProofEnvelope {
  key: string;
  presence: 'PRESENT' | 'ABSENT';
  valueHex?: string | null;
  committedHeight: number;
  stateRoot: string;
  proofWireHex: string;
  [field: string]: unknown;
}

/** The exit app's snapshot file (version 1, mode ANCHORED), with what the client adds for the user. */
export interface SavedProofs {
  version: 1;
  mode: 'ANCHORED';
  height: number;
  stateRoot: string;
  proofs: Record<string, ProofEnvelope>;
  /** Saved RESERVED claims: claim id → the asset unit of its vault or lane. */
  claims: Record<string, string>;
  /** Saved forced requests: request id → RECORDED or ABSENT. */
  requests: Record<string, string>;
  source: 'payments-client';
  chainId: string;
  accountIds: string[];
  /** In exit mode: the frozen root, kept for good. */
  frozen: boolean;
  /** False when the plan could not be completed; such a set never replaces a complete one. */
  complete: boolean;
  anchor: { transactionHash?: string; l1Slot?: number };
  savedAtMs: number;
  /** What could not be saved, in plain words. */
  notes: string[];
}

/** The holder: the account its exit leaves are keyed by and the key hashes claims and refunds pay. */
export interface Holder {
  accountId: string;
  keyHashes: string[];
}

/** The deployment's forced-request inbox, when the client is configured with it. */
export interface ForcedInbox {
  address: string;
  policyId: string;
}

/**
 * Facts verified at an earlier root that cannot change, kept across anchors: a claim-index entry names one claim for
 * good, a claim leaf never changes, and a PAID status is final. A claim whose leaf does not pay the holder, or whose
 * status is final, is not read again.
 */
export interface ClaimCache {
  /** Sequence → claim id. */
  index: Map<string, string>;
  /** Claims that do not pay the holder, or whose status is final: skipped. */
  settled: Set<string>;
}

export const newClaimCache = (): ClaimCache => ({ index: new Map(), settled: new Set() });

/** The reads proof saving needs; the payments API and an L1 reader in service, fakes in tests. */
export interface SaveSources {
  target(): Promise<SaveTarget | null>;
  /** The account view, or null when the account is not registered (a refund-only holder). */
  account(accountId: string): Promise<AccountView | null>;
  outputsAt(address: string, limit: number): Promise<{ outputs: VaultOutput[]; complete: boolean }>;
  proof(keyHex: string, height: number): Promise<ProofEnvelope>;
  now(): number;
}

// ------------------------------------------------------------------ pure helpers

/** True when an inline datum is deposit-shaped: Plutus constructor 0 (VaultOutputShape.classify / classifyOpen). */
export function depositShaped(datumHex: string | null): boolean {
  if (!datumHex || datumHex.length > 2 * 16 * 1024) return false;
  try {
    const item = readAll(fromHex(datumHex));
    if (item.kind !== 'tag') return false;
    if (item.tag === 121n) return true;
    return item.tag === 102n && item.item.kind === 'array' && item.item.items[0]?.kind === 'uint'
      && item.item.items[0].value === 0n;
  } catch {
    return false;
  }
}

/** Whether a datum names one of the holder's key hashes (as its refund key, beneficiary or requester). */
export function namesKey(datumHex: string | null, keyHashes: string[]): boolean {
  if (!datumHex) return false;
  const datum = datumHex.toLowerCase();
  return keyHashes.some((key) => datum.includes(`581c${key.toLowerCase()}`));
}

/** P5-1: a vault is held only while any of its amounts is non-zero. */
export function holds(balance: { available?: string; minAdaCredit?: string; reserved?: string;
  reservedMinAda?: string }): boolean {
  return [balance.available, balance.minAdaCredit, balance.reserved, balance.reservedMinAda]
    .some((amount) => amount !== undefined && amount !== '0' && /^[0-9]+$/.test(amount) && BigInt(amount) > 0n);
}

/** UserExits.paysKey: a key-hash payment credential on this network. */
export function paysKey(recipient: Uint8Array, keyHash: string, networkId: number): boolean {
  if (recipient.length < 29 || (recipient[0] & 0x0f) !== networkId) return false;
  const type = recipient[0] >> 4;
  return type <= 7 && (type & 1) === 0 && toHex(recipient.slice(1, 29)) === keyHash.toLowerCase();
}

/** ClaimLeafV1 [1, claim_id, vault_id, kind, value, vault_lovelace, recipient, reserved_height, reserved_at_ms]. */
export function decodeClaimLeaf(valueHex: string): { claimId: string; vaultId: string; recipient: Uint8Array } {
  const item = readAll(fromHex(valueHex));
  if (item.kind !== 'array' || item.items.length !== 9) throw new Error('not a claim leaf');
  const [version, claimId, vaultId, , , , recipient] = item.items;
  if (version.kind !== 'uint' || version.value !== 1n || claimId.kind !== 'bytes' || claimId.value.length !== 32
    || vaultId.kind !== 'bytes' || vaultId.value.length !== 32 || recipient.kind !== 'bytes') {
    throw new Error('not a claim leaf');
  }
  return { claimId: toHex(claimId.value), vaultId: toHex(vaultId.value), recipient: recipient.value };
}

/** ClaimStatusV1 [1, claim_id, status, reserved_height, resolved_tx, resolved_height]: RESERVED is status 0. */
export function claimReserved(valueHex: string, claimId: string): boolean {
  const item = readAll(fromHex(valueHex));
  if (item.kind !== 'array' || item.items.length !== 6) return false;
  const [version, id, status] = item.items;
  return version.kind === 'uint' && version.value === 1n && id.kind === 'bytes' && toHex(id.value) === claimId
    && status.kind === 'uint' && status.value === 0n;
}

const HEX_LIMIT = 2 * 1024 * 1024;
const hexOk = (value: unknown, max = HEX_LIMIT): value is string => typeof value === 'string'
  && value.length <= max && value.length % 2 === 0 && /^[0-9a-f]*$/.test(value);

/** Why {@code envelope} is not a proof of {@code keyHex} at the target, or null when it verifies there. */
export function envelopeMismatch(envelope: ProofEnvelope, key: string, target: { height: number;
  stateRoot: string }): string | null {
  try {
    // E21: bounded before anything is decoded.
    if (!envelope || typeof envelope !== 'object' || !hexOk(envelope.key, 2048) || !hexOk(envelope.stateRoot, 64)
      || !hexOk(envelope.proofWireHex) || (envelope.valueHex != null && !hexOk(envelope.valueHex))) {
      return 'the proof is malformed';
    }
    if (envelope.key !== key) return 'the proof is for another key';
    if (envelope.committedHeight !== target.height) return `the proof is at height ${envelope.committedHeight}`;
    if (envelope.stateRoot !== target.stateRoot) return 'the proof is under another root';
    const root = fromHex(target.stateRoot, 32);
    const raw = fromHex(key);
    const wire = fromHex(envelope.proofWireHex);
    if (envelope.presence === 'PRESENT') {
      if (typeof envelope.valueHex !== 'string') return 'an inclusion proof without its value';
      return verifyMpfInclusion(root, raw, fromHex(envelope.valueHex), wire) ? null : 'the inclusion proof fails';
    }
    if (envelope.presence === 'ABSENT') return verifyMpfExclusion(root, raw, wire) ? null : 'the absence proof fails';
    return `unknown presence ${String(envelope.presence)}`;
  } catch {
    return 'the proof is malformed';
  }
}

// ------------------------------------------------------------------ the collection

interface Planned {
  keyHex: string;
  what: string;
  essential: boolean;
  claim?: { claimId: string; unit: string };
  request?: string;
}

/**
 * Collects and verifies the holder's exit proofs at the target root, merged over {@code previous} when it is the set
 * of the same height and root (only the keys it lacks are fetched). Returns null when there is no target yet. Throws
 * when a proof fails to verify, or a read fails: nothing from this attempt is kept then, and the caller retries.
 */
export async function buildSavedProofs(info: Info, holder: Holder, sources: SaveSources,
                                       options: { inbox?: ForcedInbox | null; previous?: SavedProofs | null;
                                         maxProofs?: number; maxClaims?: number; claimCache?: ClaimCache } = {}):
  Promise<SavedProofs | null> {
  const target = await sources.target();
  if (!target) return null;
  const component = info.componentId ?? null;
  const networkId = info.intentDomain.addressNetworkId;
  const domainId = info.domainId ?? '';
  const notes: string[] = [];
  let complete = true;
  const previous = options.previous && options.previous.height === target.height
    && options.previous.stateRoot === target.stateRoot ? options.previous : null;
  const proofs: Record<string, ProofEnvelope> = { ...(previous?.proofs ?? {}) };
  const fetchVerified = async (key: string, what: string): Promise<ProofEnvelope> => {
    if (proofs[key]) return proofs[key];
    const envelope = await sources.proof(key, target.height);
    const mismatch = envelopeMismatch(envelope, key, target);
    if (mismatch) throw new Error(`${what}: ${mismatch}; nothing from this attempt was kept`);
    return envelope;
  };
  const planned = new Map<string, Planned>();
  const plan = (entry: Planned) => {
    const existing = planned.get(entry.keyHex);
    if (!existing) planned.set(entry.keyHex, entry);
    else if (entry.essential && !existing.essential) planned.set(entry.keyHex, { ...existing, essential: true });
  };

  // Exit leaves of every listed vault; held vaults are those with value.
  const account = await sources.account(holder.accountId);
  const held = new Set<string>();
  for (const balance of account?.balances ?? []) {
    // Derived here, never taken from the node.
    plan({ keyHex: keyHex(LocalKeys.exitLeaf(balance.vaultId, holder.accountId), component),
      what: `the exit leaf in ${balance.vaultId}`, essential: true });
    if (holds(balance)) held.add(balance.vaultId);
  }
  plan({ keyHex: keyHex(LocalKeys.domainStatus(), component), what: 'the domain status leaf', essential: true });

  // RESERVED claims paying the holder, through the anchored claim index.
  const unitOfVault = (vaultId: string) => info.vaults.find((vault) => vault.vaultId === vaultId)?.asset.unit;
  // At the same root the claim index cannot change: a merge reuses the claims found, without a new scan.
  if (previous) {
    for (const [claimId, unit] of Object.entries(previous.claims)) {
      plan({ keyHex: keyHex(LocalKeys.claimLeaf(claimId), component), what: `claim ${claimId}`, essential: true,
        claim: { claimId, unit } });
      plan({ keyHex: keyHex(LocalKeys.claimStatus(claimId), component), what: `claim ${claimId} status`,
        essential: true });
    }
  }
  const seqKey = keyHex(LocalKeys.claimSequence(), component);
  const seq = previous ? null : await fetchVerified(seqKey, 'the claim sequence');
  let count = 0n;
  if (seq && seq.presence === 'PRESENT' && seq.valueHex) {
    const item = readAll(fromHex(seq.valueHex));
    if (item.kind !== 'array' || item.items[0]?.kind !== 'uint') throw new Error('the claim sequence is malformed');
    count = item.items[0].value;
  }
  const maxClaims = BigInt(options.maxClaims ?? MAX_CLAIMS_SCANNED);
  const cache = options.claimCache ?? newClaimCache();
  const scanned = count > maxClaims ? maxClaims : count;
  if (count > scanned) {
    complete = false;
    notes.push(`only the newest ${scanned} of ${count} claims were scanned`);
  }
  for (let i = count - 1n; i >= count - scanned; i--) {
    let claimId = cache.index.get(i.toString());
    if (claimId === undefined) {
      const index = await fetchVerified(keyHex(LocalKeys.claimIndex(i), component), `claim index ${i}`);
      if (index.presence !== 'PRESENT' || !index.valueHex || index.valueHex.length !== 64) continue;
      claimId = index.valueHex;
      cache.index.set(i.toString(), claimId);
    }
    if (cache.settled.has(claimId)) continue;
    const leafKey = keyHex(LocalKeys.claimLeaf(claimId), component);
    const leaf = await fetchVerified(leafKey, `claim ${claimId}`);
    if (leaf.presence !== 'PRESENT' || !leaf.valueHex) continue;
    let decoded;
    try {
      decoded = decodeClaimLeaf(leaf.valueHex);
    } catch {
      continue;
    }
    if (decoded.claimId !== claimId || !holder.keyHashes.some((key) => paysKey(decoded.recipient, key, networkId))) {
      cache.settled.add(claimId);
      continue;
    }
    const statusKey = keyHex(LocalKeys.claimStatus(claimId), component);
    const status = await fetchVerified(statusKey, `claim ${claimId} status`);
    if (status.presence !== 'PRESENT' || !status.valueHex) continue;
    if (!claimReserved(status.valueHex, claimId)) {
      // A status other than RESERVED (PAID, PAID_MISMATCH) is final.
      cache.settled.add(claimId);
      continue;
    }
    const unit = unitOfVault(decoded.vaultId);
    proofs[leafKey] = leaf;
    proofs[statusKey] = status;
    plan({ keyHex: leafKey, what: `claim ${claimId}`, essential: true, ...(unit ? { claim: { claimId, unit } } : {}) });
    plan({ keyHex: statusKey, what: `claim ${claimId} status`, essential: true });
    if (!unit) notes.push(`claim ${claimId}: its vault is not one this chain lists`);
  }

  // Deposit-shaped outputs at every vault address and the open vault's.
  const read = async (address: string) => {
    const listed = await sources.outputsAt(address, MAX_OUTPUTS_PER_ADDRESS);
    if (!listed.complete) {
      complete = false;
      notes.push(`not every output at ${address} could be read`);
    }
    return listed.outputs.filter((out) => depositShaped(out.datumHex));
  };
  // A gateway vault that is not ready yet has no address (ADR-072 D6), and no deposit to prove.
  for (const vault of info.vaults.filter((v) => v.kind !== 'LANE' && !!v.address)) {
    for (const out of await read(vault.address)) {
      const mine = namesKey(out.datumHex, holder.keyHashes);
      if (!mine && !held.has(vault.vaultId)) continue;
      plan({ keyHex: dedicatedDepositKey(vault.vaultId, out.txId, out.index, component),
        what: `deposit ${out.txId}#${out.index}`, essential: mine });
    }
  }
  if (info.openVault) {
    if (!domainId) throw new Error('the node names no domain id, so open-vault deposit keys cannot be derived');
    for (const out of await read(info.openVault.address)) {
      const mine = namesKey(out.datumHex, holder.keyHashes);
      const { scope, keyHex: key } = openDepositKey(domainId, out.units, out.txId, out.index, component);
      if (!mine && !held.has(scope)) continue;
      plan({ keyHex: key, what: `deposit ${out.txId}#${out.index}`, essential: mine });
    }
  }

  // The holder's pending forced requests: their record, or its absence.
  if (options.inbox) {
    const policy = options.inbox.policyId.toLowerCase();
    for (const out of (await sources.outputsAt(options.inbox.address, MAX_OUTPUTS_PER_ADDRESS)).outputs) {
      if (!namesKey(out.datumHex, holder.keyHashes)) continue;
      const tokens = out.units.filter((unit) => unit.startsWith(policy) && unit.length === 56 + 64);
      if (tokens.length !== 1) continue;
      const requestId = tokens[0].slice(56);
      plan({ keyHex: keyHex(LocalKeys.forced(requestId), component), what: `forced request ${requestId}`,
        essential: true, request: requestId });
    }
  } else {
    notes.push('forced requests are not saved: forcedInboxAddress is not configured');
  }

  // Essential first, then the rest within the cap.
  const ordered = [...planned.values()].sort((a, b) => Number(b.essential) - Number(a.essential));
  const cap = Math.max(ordered.filter((entry) => entry.essential).length, options.maxProofs ?? MAX_SAVED_PROOFS);
  const kept = ordered.slice(0, cap);
  if (ordered.length > kept.length) {
    complete = false;
    notes.push(`${ordered.length - kept.length} proofs of other users' deposits beyond the ${cap}-proof cap were`
      + ' not saved');
  }
  // V-1: a same-root set only grows; a proof kept before (a spent output's deposit) stays.
  const out: Record<string, ProofEnvelope> = { ...(previous?.proofs ?? {}) };
  const claims: Record<string, string> = { ...(previous?.claims ?? {}) };
  const requests: Record<string, string> = { ...(previous?.requests ?? {}) };
  for (const entry of kept) {
    const envelope = await fetchVerified(entry.keyHex, entry.what);
    out[entry.keyHex] = envelope;
    if (entry.claim && envelope.presence === 'PRESENT') claims[entry.claim.claimId] = entry.claim.unit;
    if (entry.request) requests[entry.request] = envelope.presence === 'PRESENT' ? 'RECORDED' : 'ABSENT';
  }
  return { version: 1, mode: 'ANCHORED', height: target.height, stateRoot: target.stateRoot, proofs: out, claims,
    requests, source: 'payments-client', chainId: info.chainId, accountIds: [holder.accountId],
    frozen: target.frozen, complete, anchor: { transactionHash: target.transactionHash, l1Slot: target.l1Slot },
    savedAtMs: sources.now(), notes };
}

// ------------------------------------------------------------------ service sources

/** Blockfrost-compatible outputs at an address (a Yano node's /api/v1 serves them), paged up to {@code limit}. */
export async function blockfrostOutputs(base: string, address: string, limit: number,
                                        fetcher: typeof fetch = fetch): Promise<{ outputs: VaultOutput[];
  complete: boolean }> {
  const outputs: VaultOutput[] = [];
  for (let page = 1; ; page++) {
    const response = await fetcher(`${base.replace(/\/$/, '')}/addresses/${encodeURIComponent(address)}/utxos`
      + `?count=100&page=${page}`);
    if (response.status === 404) return { outputs, complete: true };
    if (!response.ok) throw new Error(`the L1 API answered ${response.status} for ${address}`);
    const rows = await response.json() as { tx_hash?: unknown; output_index?: unknown; inline_datum?: unknown;
      amount?: { unit?: unknown; quantity?: unknown }[] }[];
    if (!Array.isArray(rows)) throw new Error('the L1 API answered something else than a list');
    for (const row of rows) {
      if (typeof row.tx_hash !== 'string' || !/^[0-9a-f]{64}$/.test(row.tx_hash)
        || !Number.isSafeInteger(row.output_index)) continue;
      outputs.push({ txId: row.tx_hash, index: row.output_index as number,
        datumHex: typeof row.inline_datum === 'string' && /^([0-9a-f]{2})+$/.test(row.inline_datum)
          ? row.inline_datum : null,
        units: (row.amount ?? []).filter((a) => a.unit !== 'lovelace' && String(a.quantity) !== '0')
          .map((a) => String(a.unit)) });
    }
    if (rows.length < 100) return { outputs, complete: true };
    if (outputs.length >= limit) return { outputs: outputs.slice(0, limit), complete: false };
  }
}

/** The target: in exit mode the frozen height and its block's root (kept for good), else the latest anchor. */
export async function saveTarget(api: PaymentsApi, info: Info): Promise<SaveTarget | null> {
  const exit = info.exitMode;
  if (exit?.frozen && Number.isSafeInteger(exit.frozenHeight)) {
    const block = await api.block(exit.frozenHeight!);
    return { height: exit.frozenHeight!, stateRoot: block.stateRoot, frozen: true, transactionHash: exit.txId };
  }
  const commitment = await api.anchorCommitment();
  return commitment ? { height: commitment.anchoredHeight, stateRoot: commitment.stateRoot, frozen: false,
    transactionHash: commitment.transactionHash, l1Slot: commitment.l1Slot } : null;
}

/** The sources over the payments API and an L1 API base. */
export function apiSources(api: PaymentsApi, info: Info, l1Base: string): SaveSources {
  return {
    target: () => saveTarget(api, info),
    account: async (id) => {
      const view = await api.account(id);
      return view.registered ? view : null;
    },
    outputsAt: (address, limit) => blockfrostOutputs(l1Base, address, limit),
    proof: (key, height) => api.stateProof(key, height) as Promise<ProofEnvelope>,
    now: () => Date.now(),
  };
}

// ------------------------------------------------------------------ browser storage

const storageKey = (chainId: string, accountId: string, slot: 'complete' | 'partial') =>
  `yano-x.exit-proofs.${chainId}.${accountId}.${slot}`;
const enabledKey = (chainId: string) => `yano-x.exit-proofs.enabled.${chainId}`;

/** Proof saving is on unless the user turned it off for this chain. */
export function savingEnabled(chainId: string): boolean {
  try {
    return globalThis.localStorage?.getItem(enabledKey(chainId)) !== 'off';
  } catch {
    return true;
  }
}

export function setSavingEnabled(chainId: string, enabled: boolean): void {
  try {
    globalThis.localStorage?.setItem(enabledKey(chainId), enabled ? 'on' : 'off');
  } catch {
    // Storage unavailable: the choice lasts for this page only.
  }
}

function load(key: string): SavedProofs | null {
  try {
    const text = globalThis.localStorage?.getItem(key);
    if (!text) return null;
    const saved = JSON.parse(text) as SavedProofs;
    return saved?.version === 1 && saved.mode === 'ANCHORED' ? saved : null;
  } catch {
    return null;
  }
}

/** The last complete set, and a newer partial one when there is one. */
export function loadSavedProofs(chainId: string, accountId: string): { complete: SavedProofs | null;
  partial: SavedProofs | null } {
  return { complete: load(storageKey(chainId, accountId, 'complete')),
    partial: load(storageKey(chainId, accountId, 'partial')) };
}

/** Whether {@code next} may replace {@code current}: never a frozen set, and only a different (height, root). */
export function supersedes(next: SavedProofs, current: SavedProofs | null): boolean {
  if (!current) return true;
  if (current.frozen && !(next.frozen && next.height === current.height && next.stateRoot === current.stateRoot)) {
    return false;
  }
  if (next.height < current.height) return false;
  return next.height !== current.height || next.stateRoot !== current.stateRoot
    || Object.keys(next.proofs).length > Object.keys(current.proofs).length;
}

/**
 * Keeps a set in its slot when it supersedes what the slot holds: a complete one replaces the last complete set (and
 * clears a partial of no newer root); a partial one goes to its own slot and never replaces a complete set. Returns
 * false when the stored set is newer; throws when the browser does not keep it.
 */
export function storeSavedProofs(saved: SavedProofs, accountId: string): boolean {
  const slot = saved.complete ? 'complete' : 'partial';
  // A run that finishes late never overwrites a newer set (nor a frozen one).
  const stored = load(storageKey(saved.chainId, accountId, slot));
  const complete = load(storageKey(saved.chainId, accountId, 'complete'));
  if (!supersedes(saved, stored) || (!saved.complete && complete?.frozen)) return false;
  const text = JSON.stringify(saved);
  if (text.length > MAX_SAVED_BYTES) {
    throw new Error(`the proofs take ${Math.ceil(text.length / 1024)} KiB, more than this browser keeps`);
  }
  const storage = globalThis.localStorage;
  if (!storage) throw new Error('this browser keeps no local storage');
  storage.setItem(storageKey(saved.chainId, accountId, slot), text);
  if (saved.complete) {
    const partial = load(storageKey(saved.chainId, accountId, 'partial'));
    if (partial && partial.height <= saved.height) storage.removeItem(storageKey(saved.chainId, accountId, 'partial'));
  }
  return true;
}

export const savedFileName = (saved: SavedProofs): string =>
  `exit-proofs-${saved.chainId}-h${saved.height}${saved.complete ? '' : '-partial'}.json`;
