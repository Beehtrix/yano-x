/**
 * An issuer command's outcome from its issuer receipt (ADR-066 D3), bound to the command: the view must be for this
 * command's receipt key (ap/issuer-receipt/<vault><command>), and the outcome is read from the record value the proof
 * covers, IssuerReceiptV1 [1, vault_id, command_id, action, reason_hash / h'', outcome, reason, height].
 *
 * The receipt belongs to the command id: one per (vault, command). A second copy of the same command (a replay, or
 * the same message submitted twice) writes nothing and shares it, so the outcome is the command's, not a message's.
 *
 * A receipt is written for every authenticated, unused command, applied or refused. A command that did not
 * authenticate (too few valid signatures, expired at block time, another domain, a vault without controls) or was a
 * replay writes nothing, so after its expiry the absence of a receipt is final.
 */
import type { IssuerReceiptView } from './api';
import { readAll } from './cbor';
import { fromHex, toHex } from './hex';
import { ACTION_TYPES, type ActionType } from './issuer';

export const issuerReceiptKeyHex = (vaultId: string, commandId: string): string =>
  toHex(new TextEncoder().encode('ap/issuer-receipt/')) + vaultId + commandId;

export interface IssuerReceiptValue {
  vaultId: string;
  commandId: string;
  action: ActionType;
  /** The command's reason hash, for the actions that carry one. */
  reasonHash: string | null;
  outcome: 'ACCEPTED' | 'REJECTED';
  reason: string;
  height: number;
}

export function decodeIssuerReceipt(valueHex: string): IssuerReceiptValue {
  const item = readAll(fromHex(valueHex));
  const bad = () => new Error('the issuer receipt record is malformed');
  if (item.kind !== 'array' || item.items.length !== 8) throw bad();
  const [version, vault, command, action, hash, outcome, reason, height] = item.items;
  if (version.kind !== 'uint' || version.value !== 1n || vault.kind !== 'bytes' || vault.value.length !== 32
    || command.kind !== 'bytes' || command.value.length !== 32 || action.kind !== 'uint' || action.value > 6n
    || hash.kind !== 'bytes' || (hash.value.length !== 0 && hash.value.length !== 32)
    || outcome.kind !== 'uint' || outcome.value > 1n || reason.kind !== 'text' || height.kind !== 'uint') {
    throw bad();
  }
  return { vaultId: toHex(vault.value), commandId: toHex(command.value), action: ACTION_TYPES[Number(action.value)],
    reasonHash: hash.value.length ? toHex(hash.value) : null, outcome: outcome.value === 0n ? 'ACCEPTED' : 'REJECTED', reason: reason.value, height: Number(height.value) };
}

/** How long after its expiry a command without a receipt is still awaited (the block may lag the clock). */
export type ReceiptState =
  | { state: 'pending'; text?: string }
  | { state: 'none'; text: string }
  | { state: 'accepted'; height: number }
  | { state: 'rejected'; code: string; height: number }
  | { state: 'inconsistent'; text: string };

/**
 * W12: the absence of a receipt is final only from the ledger's own clock, never this browser's: once the committed
 * block the view was read at ({@code committedBlockTimeMs}, the block time at view.committed.height) is past the
 * command's expiry, no later block can authenticate it, and every earlier block is already in the view. Until then
 * the absence is reported at the observed height and polled. {@code notAfterMs} null: a looked-up command whose
 * expiry this console does not know, so its absence is only "none yet".
 */
export function receiptState(view: IssuerReceiptView, vaultId: string, commandId: string, notAfterMs: number | null,
                             committedBlockTimeMs: number | null): ReceiptState {
  if (view.proof?.keyHex !== issuerReceiptKeyHex(vaultId, commandId)) {
    return { state: 'inconsistent', text: 'The node returned the receipt of another command.' };
  }
  if (!view.found || !view.proof.valueHex) {
    if (notAfterMs === null) return { state: 'none', text: `No receipt yet (at height ${view.committed.height}).` };
    if (committedBlockTimeMs !== null && committedBlockTimeMs > notAfterMs) {
      return { state: 'none', text: `No receipt, and the committed block at height ${view.committed.height} is past `
        + 'the command\'s expiry: it did not authenticate (too few valid signatures, expired at block time) or was '
        + 'never sequenced, so it changed nothing.' };
    }
    return { state: 'pending', text: `No receipt at height ${view.committed.height} yet.` };
  }
  let value: IssuerReceiptValue;
  try {
    value = decodeIssuerReceipt(view.proof.valueHex);
  } catch (error) {
    return { state: 'inconsistent', text: (error as Error).message };
  }
  if (value.vaultId !== vaultId || value.commandId !== commandId) {
    return { state: 'inconsistent', text: 'The receipt record names another command.' };
  }
  if (view.receipt && (view.receipt.outcome !== value.outcome || view.receipt.reason !== value.reason)) {
    return { state: 'inconsistent', text: 'The receipt view disagrees with its own record value.' };
  }
  return value.outcome === 'ACCEPTED' ? { state: 'accepted', height: value.height }
    : { state: 'rejected', code: value.reason, height: value.height };
}
