/**
 * One exit, end to end: ask the builder for the unsigned transaction, refetch the wallet's UTxOs, check the
 * transaction here (txcheck.ts), and only then sign (partial), merge the signatures into the unchanged body,
 * recheck the id, and submit through the wallet (or the builder if the wallet cannot).
 */
import { parseAddress, paymentKeyHash } from './address';
import type { Action, Builder, Exit, ManifestResponse } from './api';
import { slotAt, type Deployment } from './deployment';
import { fromHex, toHex } from './hex';
import type { ForcedRequestSpec } from './plutus';
import { checkTransaction, type BuildResponse, type CheckReport } from './txcheck';
import { ownershipOf, smartWalletAddress, type Ownership } from './ownership';
import { decodeUtxo } from './txdecode';
import { readWalletView, type ConnectedWallet } from './wallet';
import { mergeWitnesses, txIdOf, unexpectedSigners } from './witness';
import { emptyValue, LOVELACE, lovelaceOf, type Value } from './value';

export interface FlowInput {
  action: Action;
  /** The card the user chose (for a payout kind, its amount is the minimum payout). */
  exit?: Exit | null;
  /** A forced request as the user entered it. */
  request?: ForcedRequestSpec | null;
  title: string;
}

export interface FlowOptions {
  builder: Builder;
  wallet: ConnectedWallet;
  deployment: Deployment;
  manifest: ManifestResponse;
  snapshot: unknown;
  maxFeeLovelace: bigint;
  now?: () => number;
}

export interface Prepared {
  input: FlowInput;
  build: BuildResponse;
  report: CheckReport;
}

/** The current slot: from the manifest's slot configuration and this clock, else from the builder's L1 tip. */
export function currentSlot(deployment: Deployment, manifest: ManifestResponse, nowMs: number): bigint {
  if (deployment.slotConfig) return slotAt(deployment.slotConfig, nowMs);
  const tip = manifest.l1;
  if (typeof tip?.tipSlot === 'number' && typeof tip.tipTimeMs === 'number') {
    return BigInt(tip.tipSlot) + BigInt(Math.max(0, Math.floor((nowMs - tip.tipTimeMs) / 1000)));
  }
  return 0n;
}

/** How long past its TTL a submitted transaction is still awaited, for an L1 index that lags the chain. */
export const TTL_GRACE_MS = 60_000;

/**
 * True when a submitted, still unconfirmed transaction can no longer be included: its TTL slot passed more than
 * {@link TTL_GRACE_MS} ago. Such a transaction never spent anything (for instance, another transaction spent an input
 * or reference input it relied on first), so the user can build it again.
 */
export function submissionExpired(ttl: bigint | null | undefined, deployment: Deployment, manifest: ManifestResponse,
                                  nowMs: number): boolean {
  if (ttl === null || ttl === undefined) return false;
  return currentSlot(deployment, manifest, nowMs - TTL_GRACE_MS) > ttl;
}

const UNIT = /^(lovelace|[0-9a-f]{56}([0-9a-f]{2}){0,32})$/;
const QUANTITY = /^\d{1,30}$/;

/**
 * The card's amount as a value: its main unit and quantity, its lovelace, and every carried asset ({@code assets},
 * a refund's or a forced request's tokens). A unit counted twice (the main unit also listed in assets) is taken once,
 * at the larger quantity. Null when the card has no well-formed amount, so the payout rule refuses.
 */
export function cardAmount(exit: Exit | null | undefined): Value | null {
  const amount = exit?.amount;
  if (!amount || !UNIT.test(amount.unit) || !QUANTITY.test(amount.quantity)) return null;
  const value = emptyValue();
  const raise = (unit: string, quantity: bigint) => {
    if (quantity > (value.get(unit) ?? 0n)) value.set(unit, quantity);
  };
  raise(amount.unit, BigInt(amount.quantity));
  if (amount.lovelace !== undefined && amount.lovelace !== null) {
    if (!QUANTITY.test(amount.lovelace)) return null;
    raise(LOVELACE, BigInt(amount.lovelace));
  }
  for (const asset of amount.assets ?? []) {
    if (!UNIT.test(asset.unit) || !QUANTITY.test(asset.quantity)) return null;
    raise(asset.unit, BigInt(asset.quantity));
  }
  return value;
}

/** The most funding candidates the page sends the builder (it refuses more than 500; the builders spend few). */
export const MAX_FUNDING_UTXOS = 100;

/**
 * B1 / item 17: the wallet UTxOs offered to the builder as funding: lovelace-only outputs at the wallet's own key
 * addresses with no datum and no reference script (item 43), largest first, at most {@link MAX_FUNDING_UTXOS}; for a
 * forced request, the requester key's first (the request must be funded from it). The full view stays in the page for
 * the check.
 */
export function fundingCandidates(utxos: string[], ownership: Ownership, requesterKeyHash: string | null): string[] {
  const candidates = utxos.flatMap((hex) => {
    const { output } = decodeUtxo(hex);
    const key = paymentKeyHash(output.address);
    if (!key || !ownership.isWalletKeyAddress(output.address)) return [];
    if ([...output.value.keys()].some((unit) => unit !== LOVELACE)) return [];
    // Item 43: the builder drops an output with a datum or a reference script, so sending one wastes a slot.
    if (output.datum !== null || output.scriptRef !== null) return [];
    return [{ hex, key, lovelace: lovelaceOf(output.value) }];
  });
  candidates.sort((a, b) => {
    const ra = a.key === requesterKeyHash ? 0 : 1;
    const rb = b.key === requesterKeyHash ? 0 : 1;
    if (ra !== rb) return ra - rb;
    return a.lovelace > b.lovelace ? -1 : a.lovelace < b.lovelace ? 1 : 0;
  });
  return candidates.slice(0, MAX_FUNDING_UTXOS).map((c) => c.hex);
}

/**
 * The BALANCE_EXIT recipient the browser chooses (A2): for a CIP-113 vault, the smart-wallet address of that vault's
 * own programmable logic base (from the pinned manifest) staked to the holder key; otherwise the wallet's change
 * address. A vault the pinned manifest lists as CIP-113 is one, whatever kind the builder's card gives it.
 */
export function balanceRecipient(exit: Exit, changeAddress: string, deployment: Deployment): string {
  const vaultId = String(exit.vault?.vaultId ?? '').toLowerCase();
  if (exit.vault?.kind === 'CIP113' || deployment.plbByVault.has(vaultId)) {
    const plb = deployment.plbByVault.get(vaultId);
    if (!plb) throw new Error(`The pinned manifest names no programmable logic base for CIP-113 vault ${vaultId}.`);
    const change = parseAddress(fromHex(changeAddress));
    const stakeKey = exit.signer ?? (change.payment?.kind === 'key' ? change.payment.hash : null);
    if (!stakeKey) throw new Error('no key to own the smart-wallet address');
    return toHex(smartWalletAddress(plb, stakeKey, deployment.networkId));
  }
  return changeAddress;
}

export async function prepare(input: FlowInput, options: FlowOptions): Promise<Prepared> {
  const { builder, wallet, deployment } = options;
  // The rules are chosen by the kind this page asks for; a card whose displayed kind differs from its action's is
  // the builder's and is not taken.
  if (input.exit && input.exit.kind !== input.action.kind) {
    throw new Error(`This card is shown as ${input.exit.kind} but its action is ${String(input.action.kind)}; it is `
      + 'not built.');
  }
  if (input.request && input.action.kind !== 'FORCED_WITHDRAW' && input.action.kind !== 'FORCED_RELEASE') {
    throw new Error('A forced request is built only as FORCED_WITHDRAW or FORCED_RELEASE.');
  }
  const before = await readWalletView(wallet.api);
  const action: Action = { ...input.action };
  let recipient: string | null = null;
  if (action.kind === 'BALANCE_EXIT' && input.exit) {
    recipient = balanceRecipient(input.exit, before.changeAddress, deployment);
    action.recipient = recipient;
  }
  const ownership = ownershipOf(before, deployment.networkId, deployment.plbScriptHashes);
  const requester = input.request?.requesterKeyHash.toLowerCase() ?? null;
  const utxos = fundingCandidates(before.utxos, ownership, requester);
  const build = await builder.build({ action, wallet: { utxos, changeAddress: before.changeAddress },
    ...(options.snapshot ? { snapshot: options.snapshot } : {}) });
  // A8: the wallet's own view, fetched again just before the check.
  const view = await readWalletView(wallet.api);
  const now = (options.now ?? Date.now)();
  const report = checkTransaction(build, view, {
    kind: action.kind, deployment, nowSlot: currentSlot(deployment, options.manifest, now),
    cardAmount: cardAmount(input.exit), recipient, request: input.request ?? null,
    limits: { maxFeeLovelace: options.maxFeeLovelace }
  });
  return { input: { ...input, action }, build, report };
}

export interface Submitted {
  txId: string;
  via: 'wallet' | 'builder';
  walletError?: string;
}

/**
 * {@code acceptUnverified}: the user accepted the warning that some inputs could not be verified (rule 12, the
 * builder's L1 API does not serve txs/{hash}/cbor). Without it such a transaction is not signed.
 */
export async function signAndSubmit(prepared: Prepared, options: FlowOptions, acceptUnverified = false):
  Promise<Submitted> {
  const { report, build } = prepared;
  if (!report.ok || !report.decoded || !report.txId) throw new Error('This transaction failed the check; it is not signed.');
  if (report.unverifiedInputs.length > 0 && !acceptUnverified) {
    throw new Error('Some inputs could not be verified; accept the warning to sign.');
  }
  const unsigned = fromHex(build.unsignedTxCborHex);
  const witnessHex = await options.wallet.api.signTx(build.unsignedTxCborHex, true);
  const witnessSet = fromHex(witnessHex);
  const extra = unexpectedSigners(witnessSet, report.decoded.body, report.ownership);
  if (extra.length) throw new Error(`Not submitted: ${extra.join('; ')}.`);
  const signed = mergeWitnesses(unsigned, witnessSet);
  const txId = txIdOf(signed);
  if (txId !== report.txId) throw new Error('Not submitted: the signed transaction has a different id.');
  const signedHex = toHex(signed);
  let walletError: string | undefined;
  if (typeof options.wallet.api.submitTx === 'function') {
    try {
      await options.wallet.api.submitTx(signedHex);
      return { txId, via: 'wallet' };
    } catch (error) {
      walletError = error instanceof Error ? error.message : String((error as { info?: string })?.info ?? error);
    }
  }
  const result = await options.builder.submit(signedHex);
  if (result.txId && result.txId.toLowerCase() !== txId) throw new Error('The builder submitted a different transaction id.');
  return { txId, via: 'builder', walletError };
}
