/**
 * Receipts (ADR-059 D14, r28): an intent's receipt is an outcome record, read only through the payments route
 * {@code receipts/{intentId}} and checked here, in the browser, with the outcome-proof verifier. What the client
 * shows comes from the verified ReceiptV1 body, after its inner intent id is matched to the one requested; the
 * route's own JSON fields are never shown as the outcome.
 *
 * Two facts are kept apart (review E5): the proof is consistent with a root, and that root is authenticated. A root
 * is authenticated only when this client resolved it itself on L1: the anchor transaction's thread output, read
 * through the configured {@code l1ApiUrl}, carries the pinned thread token and a datum of this chain naming that
 * height and root. Otherwise the root is the node's report, and the client says so: "Proof valid — root reported
 * by node".
 */
import { ApiError, type ReceiptView } from './api';
import { readAll, type Item } from './cbor';
import { describeCode } from './errors';
import { toHex } from './hex';
import { canonical, MAX_LONG, MPF_PROFILE, verifyOutcomeProof, type OutcomeProofView } from './outcomes';

/** The ledger's machine id: the receipts' outcome source on a standalone chain. */
export const STANDALONE_SOURCE = 'asset-payments';

/**
 * The outcome source receipts must carry on this chain, from its configuration (the payments component id on a
 * composite chain), never from the receipt answer itself.
 */
export function receiptSource(info: { componentId?: string | null } | null | undefined): string {
  return info?.componentId || STANDALONE_SOURCE;
}

export interface ReceiptBody {
  intentId: string;
  accountId: string;
  action: string;
  /** The asset unit ("lovelace", or policy id ‖ asset name in hex), or null when the action names none. */
  assetUnit: string | null;
  amount: bigint;
  outcome: 'ACCEPTED' | 'REJECTED';
  reason: string;
  height: bigint;
}

const MAX_U64 = (1n << 64n) - 1n;
const utf8 = new TextEncoder();

function arrayOf(item: Item | undefined, min: number, max: number, what: string): Item[] {
  if (!item || item.kind !== 'array' || item.items.length < min || item.items.length > max) throw new Error(what);
  return item.items;
}

function uintOf(item: Item | undefined, what: string, max: bigint = MAX_LONG): bigint {
  if (!item || item.kind !== 'uint' || item.value > max) throw new Error(what);
  return item.value;
}

function bytesOf(item: Item | undefined, what: string, min: number, max: number): Uint8Array {
  if (!item || item.kind !== 'bytes' || item.value.length < min || item.value.length > max) throw new Error(what);
  return item.value;
}

/** A text of at most {@code maxBytes} UTF-8 bytes, as AssetCbor.text reads it. */
function textOf(item: Item | undefined, what: string, maxBytes: number): string {
  if (!item || item.kind !== 'text' || utf8.encode(item.value).length > maxBytes) throw new Error(what);
  return item.value;
}

/**
 * ReceiptV1 [1, intent_id, account_id, action, asset / [], amount, outcome, reason, height], with the Java codec's
 * constraints (review E25): AssetId (an empty policy only with an empty name, else 28 bytes and a name of at most
 * 32), action of 1 to 64 UTF-8 bytes, reason of at most 64, amount within u64, height within a signed long, outcome
 * ACCEPTED exactly when the reason is empty. The shared vectors hold Java's verdicts.
 */
export function decodeReceiptBody(bytes: Uint8Array): ReceiptBody {
  // Canonical CBOR only, as the ledger's codec decodes it.
  const items = arrayOf(canonical(bytes, 16 * 1024), 9, 9, 'the receipt is malformed');
  if (uintOf(items[0], 'receipt version') !== 1n) throw new Error('unknown receipt version');
  const asset = arrayOf(items[4], 0, 2, 'receipt asset');
  if (asset.length === 1) throw new Error('receipt asset');
  let assetUnit: string | null = null;
  if (asset.length === 2) {
    const policy = bytesOf(asset[0], 'receipt asset policy', 0, 28);
    const name = bytesOf(asset[1], 'receipt asset name', 0, 32);
    if (policy.length === 0 && name.length !== 0) throw new Error('an empty policy id requires an empty asset name');
    if (policy.length !== 0 && policy.length !== 28) throw new Error('policy id must be 28 bytes');
    assetUnit = policy.length === 0 ? 'lovelace' : toHex(policy) + toHex(name);
  }
  const action = textOf(items[3], 'receipt action', 64);
  if (action.length === 0) throw new Error('receipt action');
  const amount = uintOf(items[5], 'receipt amount', MAX_U64);
  const outcome = uintOf(items[6], 'receipt outcome', 1n);
  const reason = textOf(items[7], 'receipt reason', 64);
  const height = uintOf(items[8], 'receipt height');
  if ((outcome === 0n) !== (reason === '')) throw new Error('a receipt has a reason exactly when it is rejected');
  return {
    intentId: toHex(bytesOf(items[1], 'receipt intent id', 32, 32)),
    accountId: toHex(bytesOf(items[2], 'receipt account', 28, 28)),
    action, assetUnit, amount, outcome: outcome === 0n ? 'ACCEPTED' : 'REJECTED', reason, height,
  };
}

/** Where the root a receipt was proved under comes from, as the node reports it. */
export interface ReceiptRoot {
  kind: 'anchored' | 'committed';
  height: number;
  stateRoot: string;
  anchor?: { anchoredHeight: number; transactionHash: string; l1Slot: number; stateRoot: string };
}

/** How the root was established: by this client on L1, or only by the node's report. */
export type RootAuthority =
  | { source: 'l1'; text: string }
  | { source: 'node'; text: string };

export type ReceiptCheck =
  | {
    ok: true;
    /** The proof is consistent with {@link root}: the record, its path and the state proof all verify. */
    proofValid: true;
    receipt: ReceiptBody;
    root: ReceiptRoot;
    /** Whether {@link root} was authenticated here on L1 (see {@link authenticateRoot}); the node's otherwise. */
    authority: RootAuthority;
    /** The record's position, which a saved proof binds. */
    position: { height: bigint; ordinal: number };
    text: string;
  }
  | { ok: false; text: string };

export type VerifiedCheck = Extract<ReceiptCheck, { ok: true }>;

const failed = (text: string): ReceiptCheck => ({ ok: false, text });

const NODE_ROOT: RootAuthority = { source: 'node', text: 'Proof valid — root reported by node' };

function rootOf(view: ReceiptView): ReceiptRoot | string {
  const root = view.root as Partial<ReceiptRoot> | undefined;
  const proof = view.proof as Partial<OutcomeProofView> | undefined;
  if (!root || !proof || (root.kind !== 'anchored' && root.kind !== 'committed')
    || typeof root.stateRoot !== 'string' || !/^[0-9a-f]{64}$/.test(root.stateRoot)
    || !Number.isSafeInteger(root.height)) return 'the answer names no root';
  if (proof.stateRootHex !== root.stateRoot || proof.stateHeight !== root.height) {
    return 'the proof is not under the root the answer names';
  }
  if (root.kind === 'anchored') {
    const anchor = root.anchor;
    if (!anchor || anchor.stateRoot !== root.stateRoot || anchor.anchoredHeight !== root.height
      || typeof anchor.transactionHash !== 'string' || !/^[0-9a-f]{64}$/.test(anchor.transactionHash)) {
      return 'the answer says anchored but its anchor reference does not name that root';
    }
  }
  return root as ReceiptRoot;
}

/** The plain words for the root and how it was established. */
export function rootText(check: VerifiedCheck): string {
  const { root, authority } = check;
  if (authority.source === 'l1') return `Verified on L1: ${authority.text}`;
  if (root.kind === 'committed') {
    return `${NODE_ROOT.text}: the node's committed root at height ${root.height}, committed, not anchored.`;
  }
  return `${NODE_ROOT.text}: the node says this root was anchored on L1 at height ${root.height} (transaction`
    + ` ${root.anchor!.transactionHash.slice(0, 12)}…). This client has not read that anchor on L1${authority.text
      ? ` (${authority.text})` : ''}; open the transaction on an explorer to compare its datum root.`;
}

/** A short badge for a verdict, the same wording everywhere (review E5). */
export function verdictBadge(check: ReceiptCheck): string {
  if (!check.ok) return 'Not verified';
  return check.authority.source === 'l1' ? 'Verified on L1' : 'Proof valid — root reported by node';
}

/**
 * Checks a {@code receipts/{intentId}} answer that says found: the proof must verify, in this browser, for this
 * chain's receipt source and {@code intentId} under the root the answer names, and the verified body must be this
 * intent's receipt, decided at the record's height. The answer's JSON receipt fields must agree with the body. The
 * root is the node's until {@link authenticateRoot} resolves it on L1.
 */
export function checkReceipt(intentId: string, expectedSource: string, view: ReceiptView): ReceiptCheck {
  if (!view || view.found !== true) return failed('no receipt in this answer');
  if (view.intentId !== intentId) return failed('the node answered with another intent\'s receipt');
  if (view.source !== undefined && view.source !== expectedSource) {
    return failed(`the receipt is from source ${String(view.source)}, not this chain's ${expectedSource}`);
  }
  const root = rootOf(view);
  if (typeof root === 'string') return failed(root);
  const verdict = verifyOutcomeProof(view.proof, { source: expectedSource, lookupKeyHex: intentId }, root.stateRoot,
    MPF_PROFILE);
  if (!verdict.valid) return failed(`the receipt proof does not verify: ${verdict.reason}`);
  return bodyCheck(intentId, verdict.record.body, root, { height: verdict.record.height,
    ordinal: verdict.record.ordinal }, view.receipt);
}

function bodyCheck(intentId: string, body: Uint8Array, root: ReceiptRoot, position: { height: bigint;
  ordinal: number }, shown?: { outcome?: unknown; reason?: unknown }): ReceiptCheck {
  let receipt: ReceiptBody;
  try {
    receipt = decodeReceiptBody(body);
  } catch (error) {
    return failed(`the verified record is not a receipt: ${(error as Error).message}`);
  }
  if (receipt.intentId !== intentId) return failed('the verified record is another intent\'s receipt');
  if (receipt.height !== position.height) {
    return failed(`the receipt says height ${receipt.height}, its record is at height ${position.height}`);
  }
  if (shown && (shown.outcome !== receipt.outcome || (shown.reason ?? '') !== receipt.reason)) {
    return failed('the node\'s receipt fields disagree with the verified record');
  }
  const outcome = receipt.outcome === 'ACCEPTED' ? `accepted at height ${receipt.height}`
    : `rejected (${receipt.reason}) at height ${receipt.height}`;
  return { ok: true, proofValid: true, receipt, root, authority: NODE_ROOT, position,
    text: `Proof valid in this browser: ${outcome}.` };
}

// ------------------------------------------------------------------ the root on L1

/** What pins a chain's anchor thread on L1: its chain id, genesis id and thread token unit (policy ‖ name hex). */
export interface AnchorPins {
  chainId: string;
  genesisId: string;
  threadUnit: string;
}

/** The anchored (height, root) of an anchor datum v1 or v2, or null when it is not this chain's anchor datum. */
export function anchorDatumRoot(datumHex: string, pins: AnchorPins): { height: bigint; stateRoot: string } | null {
  try {
    if (datumHex.length > 2 * 16 * 1024 || !/^([0-9a-f]{2})+$/.test(datumHex)) return null;
    const item = readAll(Uint8Array.from(datumHex.match(/../g)!.map((pair) => parseInt(pair, 16))));
    if (item.kind !== 'tag' || item.tag !== 121n || item.item.kind !== 'array') return null;
    const fields = item.item.items;
    const version = fields[0]?.kind === 'uint' ? fields[0].value : -1n;
    if (!((version === 1n && fields.length === 11) || (version === 2n && fields.length === 12))) return null;
    const bytes = (index: number) => (fields[index]?.kind === 'bytes' ? (fields[index] as { value: Uint8Array })
      .value : null);
    const chainId = bytes(1);
    const genesis = bytes(2);
    const stateRoot = bytes(8);
    if (!chainId || !genesis || !stateRoot || stateRoot.length !== 32 || fields[6]?.kind !== 'uint') return null;
    if (new TextDecoder().decode(chainId) !== pins.chainId || toHex(genesis) !== pins.genesisId) return null;
    return { height: (fields[6] as { value: bigint }).value, stateRoot: toHex(stateRoot) };
  } catch {
    return null;
  }
}

/**
 * Resolves a check's anchored root on L1 through a Blockfrost-compatible API ({@code txs/{hash}/utxos}): the anchor
 * transaction must have an output carrying exactly one of the pinned thread token, whose inline datum is this
 * chain's anchor datum naming the same height and root. Returns the check with {@code authority.source = 'l1'} on
 * success, or with the reason it stayed the node's. Never throws.
 */
export async function authenticateRoot(check: VerifiedCheck, l1Base: string, pins: AnchorPins | null,
                                       fetcher: typeof fetch = fetch): Promise<VerifiedCheck> {
  const keep = (text: string): VerifiedCheck => ({ ...check, authority: { source: 'node', text } });
  if (check.root.kind !== 'anchored' || !check.root.anchor) return keep('');
  if (!l1Base || !pins || !/^[0-9a-f]{56,120}$/.test(pins.threadUnit)) {
    return keep('no L1 API and anchor thread token are configured');
  }
  try {
    const response = await fetcher(`${l1Base.replace(/\/$/, '')}/txs/${check.root.anchor.transactionHash}/utxos`);
    if (!response.ok) return keep(`the L1 API answered ${response.status} for the anchor transaction`);
    const body = await response.json() as { outputs?: { amount?: { unit?: unknown; quantity?: unknown }[];
      inline_datum?: unknown }[] };
    for (const output of Array.isArray(body.outputs) ? body.outputs.slice(0, 64) : []) {
      const thread = (output.amount ?? []).filter((amount) => amount.unit === pins.threadUnit);
      if (thread.length !== 1 || String(thread[0].quantity) !== '1' || typeof output.inline_datum !== 'string') {
        continue;
      }
      const anchored = anchorDatumRoot(output.inline_datum, pins);
      if (anchored && anchored.stateRoot === check.root.stateRoot
        && anchored.height === BigInt(check.root.height)) {
        return { ...check, authority: { source: 'l1', text: `the anchor transaction`
          + ` ${check.root.anchor.transactionHash.slice(0, 12)}… carries the thread token and this root at height`
          + ` ${check.root.height}` } };
      }
    }
    return keep('the anchor transaction on L1 does not carry this root under the thread token');
  } catch (error) {
    return keep(`L1 could not be read: ${(error as Error).message}`);
  }
}

// ------------------------------------------------------------------ statuses

/** Plain words for a receipts route refusal (ADR-059 D14 statuses). */
export function receiptErrorText(error: unknown): string {
  const code = error instanceof ApiError ? error.code : '';
  switch (code) {
    case 'PRUNED':
      return 'PRUNED: retention removed this receipt\'s rows on this node. A proof saved earlier still verifies'
        + ' against its own anchor.';
    case 'STATE_PRUNED':
      return 'STATE_PRUNED: this node pruned the state proofs of the requested root; ask a node that keeps them.';
    case 'NO_ROOT':
      return 'NO_ROOT: this node has no committed block at the requested root yet.';
    case 'NOT_IN_ROOT':
      return 'NOT_IN_ROOT: the requested root precedes this receipt.';
    case 'INTEGRITY':
      return 'INTEGRITY: the node holds an outcome leaf without its records, which is a fault on that node. Do not'
        + ' rely on its answers; report it to the operator.';
    default:
      return error instanceof Error ? `The receipt could not be read: ${error.message}` : 'The receipt could not be read.';
  }
}

/**
 * What a {@code NOT_INDEXED} answer means (review E15): never an authenticated absence, and never "not executed":
 * the historical outcome is unavailable on this node. The single-use marker says whether the intent was decided.
 */
export function notIndexedText(view: ReceiptView): string {
  const base = 'Historical outcome unavailable (NOT_INDEXED): no receipt of this intent is indexed on this node.'
    + ' This is not proof that none exists: outcome roots cannot prove absence, retention may have removed it, or'
    + ' another node may hold it.';
  if (view.used === true) return `${base} Its single-use marker is in state, so the intent was decided.`;
  if (view.used === false) return `${base} Its single-use marker is not in state now, which says nothing about`
    + ' whether it executed: a marker is removed once the intent expires.';
  return base;
}

/** A plain sentence for a verified receipt's outcome. */
export function outcomeText(receipt: ReceiptBody): string {
  return receipt.outcome === 'ACCEPTED' ? `Accepted at height ${receipt.height}.`
    : describeCode(receipt.reason) ?? 'The ledger rejected it.';
}

// ------------------------------------------------------------------ saved proofs

export const BUNDLE_FORMAT = 'yano-x-receipt-proof/v1';

/** A receipt's proof as a user saves it: public data only, verifiable later against its own anchor. */
export interface ReceiptProofBundle {
  format: typeof BUNDLE_FORMAT;
  chainId: string;
  source: string;
  intentId: string;
  profile: string;
  root: ReceiptRoot;
  /** The record's height is a decimal string (a signed long), its ordinal a number. */
  proof: OutcomeProofView & { recordHeight: string; ordinal: number };
  /** Informational: what the receipt said when saved. Verification re-derives it from the record. */
  receipt: { action: string; outcome: string; reason: string; amount: string; height: string; accountId: string;
    assetUnit: string | null };
  /** How the root was established when saved. */
  rootAuthority: 'l1' | 'node';
  note: string;
}

/** The bundle for a receipt answer that {@link checkReceipt} verified, captured with that verdict (review E20). */
export function receiptBundle(chainId: string, source: string, view: ReceiptView, check: VerifiedCheck):
  ReceiptProofBundle {
  const proof = view.proof as OutcomeProofView;
  return {
    format: BUNDLE_FORMAT, chainId, source, intentId: check.receipt.intentId, profile: MPF_PROFILE,
    root: check.root,
    proof: { recordCborHex: proof.recordCborHex, count: proof.count,
      merklePath: proof.merklePath.map((step) => ({ side: step.side, siblingHashHex: step.siblingHashHex })),
      outcomeRootCborHex: proof.outcomeRootCborHex, stateKeyHex: proof.stateKeyHex, stateHeight: proof.stateHeight,
      stateRootHex: proof.stateRootHex, stateProofWireHex: proof.stateProofWireHex,
      recordHeight: check.position.height.toString(), ordinal: check.position.ordinal },
    receipt: { action: check.receipt.action, outcome: check.receipt.outcome, reason: check.receipt.reason,
      amount: check.receipt.amount.toString(), height: check.receipt.height.toString(),
      accountId: check.receipt.accountId, assetUnit: check.receipt.assetUnit },
    rootAuthority: check.authority.source,
    note: check.root.kind === 'anchored'
      ? 'Proved under the root the node reported as anchored on L1; a check with an L1 API resolves that anchor.'
      : 'Proved under a committed root that was not anchored when saved.',
  };
}

/**
 * Verifies a saved bundle against its own anchor (ADR-059 D14: binding it to another root needs a fresh outer
 * proof): the record at the bundle's height and ordinal, of its source and intent id, under its own root. The root
 * is the file's until {@link authenticateRoot} resolves the bundle's anchor transaction on L1.
 */
export function verifyReceiptBundle(raw: unknown, expected?: { chainId?: string; source?: string }): ReceiptCheck {
  const bundle = raw as Partial<ReceiptProofBundle> | null;
  if (!bundle || typeof bundle !== 'object' || bundle.format !== BUNDLE_FORMAT) return failed('not a receipt proof file');
  if (typeof bundle.intentId !== 'string' || !/^[0-9a-f]{64}$/.test(bundle.intentId)
    || typeof bundle.source !== 'string' || typeof bundle.chainId !== 'string' || !bundle.proof || !bundle.root) {
    return failed('the receipt proof file is incomplete');
  }
  if (expected?.chainId !== undefined && expected.chainId !== bundle.chainId) {
    return failed(`the proof is of chain ${bundle.chainId}, not ${expected.chainId}`);
  }
  if (expected?.source !== undefined && expected.source !== bundle.source) {
    return failed(`the proof is of source ${bundle.source}, not ${expected.source}`);
  }
  const root = rootOf({ intentId: bundle.intentId, found: true, root: bundle.root, proof: bundle.proof } as unknown as ReceiptView);
  if (typeof root === 'string') return failed(root);
  const { recordHeight, ordinal } = bundle.proof;
  if (typeof recordHeight !== 'string' || !/^[1-9][0-9]{0,18}$/.test(recordHeight) || !Number.isSafeInteger(ordinal)) {
    return failed('the file names no record position');
  }
  const verdict = verifyOutcomeProof(bundle.proof, { source: bundle.source, lookupKeyHex: bundle.intentId,
    height: BigInt(recordHeight), ordinal }, root.stateRoot, bundle.profile ?? MPF_PROFILE);
  if (!verdict.valid) return failed(`the saved proof does not verify: ${verdict.reason}`);
  return bodyCheck(bundle.intentId, verdict.record.body, root, { height: verdict.record.height,
    ordinal: verdict.record.ordinal });
}

/** A file name for a saved receipt proof. */
export const bundleFileName = (bundle: ReceiptProofBundle): string =>
  `receipt-${bundle.chainId}-${bundle.intentId.slice(0, 16)}.json`;
