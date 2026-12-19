/**
 * The node's recovery guidance (DepositRecovery in the payments domain API, ADR-065 D7-D9, D16) and its rendering.
 * The node computes it from the facts it holds at an answer's committed point (the freeze and frozen height, the
 * ledger's claim verdict, listing eligibility, the holder's exit leaf); this client only renders it, for a record it
 * has verified, and re-reads it whenever the chain's committed point or freeze changes. The guidance's shape and
 * every case are pinned in ledgers/asset-payments/ledger/src/test/resources/asset-payments/recovery-vectors-v1.json.
 */
export type RecoveryAction = 'CLAIM_DEPOSIT' | 'RELEASE_DEPOSIT' | 'REFUND_RELEASED' | 'GOVERNED_SWEEP'
  | 'REFUND_UNCREDITED' | 'REFUND_ABSENT' | 'BALANCE_EXIT';
export type RecoveryWhen = 'NOW' | 'WHEN_CREDITABLE' | 'ONCE_LISTED' | 'IF_LISTABLE' | 'AFTER_REGISTERING'
  | 'AFTER_MAKING_ROOM' | 'ONCE_ANCHORED' | 'IF_CREDITED_AT_FROZEN_ROOT' | 'IF_UNCREDITED_AT_FROZEN_ROOT'
  | 'IF_ABSENT_AT_FROZEN_ROOT' | 'IF_IN_FROZEN_EXIT_LEAF';
export type RefundNeeds = 'PAYABLE_REFUND_ADDRESS' | 'VALID_REFUND_ADDRESS_AND_KEY';

export interface Guidance {
  mode: 'NORMAL' | 'EXIT';
  options: { action: RecoveryAction; when: RecoveryWhen }[];
  refundNeeds: RefundNeeds | null;
  anchorHeight: number | null;
  note?: 'CREDIT_NOT_IN_HOLDER_BALANCE' | null;
}

const WHEN_TEXT: Record<RecoveryWhen, string> = {
  NOW: 'now',
  WHEN_CREDITABLE: 'once its lane is creditable (funded, bootstrapped, anchored and accepting deposits)',
  ONCE_LISTED: 'once governance lists the token and its lane is creditable',
  IF_LISTABLE: 'only if governance can list this token (its token is not known here)',
  AFTER_REGISTERING: 'after registering the beneficiary account',
  AFTER_MAKING_ROOM: 'after making room under the account\'s balance limit for this token',
  ONCE_ANCHORED: 'once an anchor at or after the release height is on L1',
  IF_CREDITED_AT_FROZEN_ROOT: 'if the frozen root records it credited',
  IF_UNCREDITED_AT_FROZEN_ROOT: 'if the frozen root records it uncredited',
  IF_ABSENT_AT_FROZEN_ROOT: 'if the frozen root has no record of it',
  IF_IN_FROZEN_EXIT_LEAF: 'if the holder\'s exit leaf in the frozen root holds it',
};

const ACTION_TEXT: Record<RecoveryAction, string> = {
  CLAIM_DEPOSIT: 'Claim it (CLAIM_DEPOSIT)',
  RELEASE_DEPOSIT: 'Release it (RELEASE_DEPOSIT), then refund it on Cardano with RefundReleased',
  REFUND_RELEASED: 'Refund it on Cardano with RefundReleased, signed by its refund key,',
  GOVERNED_SWEEP: 'Only a governed sweep can move it: its owner has no action',
  REFUND_UNCREDITED: 'Refund it on Cardano from its own output with RefundUncredited against the frozen root,',
  REFUND_ABSENT: 'Refund it on Cardano from its own output with RefundAbsent against the frozen root,',
  BALANCE_EXIT: 'Its value is in the holder\'s exit balance: leave with BalanceExit',
};

/** The node's guidance as one sentence per option, then the refund's condition; null when there is nothing to do. */
export function recoveryText(guidance: Guidance): string | null {
  const lines = guidance.options.map((option) => `${ACTION_TEXT[option.action]} ${WHEN_TEXT[option.when]}`
    + (option.when === 'ONCE_ANCHORED' && typeof guidance.anchorHeight === 'number' && guidance.anchorHeight > 0
      ? ` (height ${guidance.anchorHeight})` : '') + '.');
  if (guidance.note === 'CREDIT_NOT_IN_HOLDER_BALANCE') {
    lines.push('The credit is no longer in this holder\'s exit balance (it was transferred or withdrawn).');
  }
  if (lines.length === 0) return null;
  if (guidance.mode === 'EXIT') lines.unshift('Exit mode is recorded: claims and releases are refused.');
  if (guidance.refundNeeds === 'PAYABLE_REFUND_ADDRESS') {
    lines.push('A refund pays the refund address in the deposit datum, which must be payable on this network.');
  } else if (guidance.refundNeeds === 'VALID_REFUND_ADDRESS_AND_KEY') {
    lines.push('Its datum is malformed: a refund is possible only if its refund address and refund key are valid.');
  }
  return lines.join(' ');
}

/** Whether the guidance offers a claim now (the node's own verdict). */
export function claimsNow(guidance: Guidance | undefined): boolean {
  return !!guidance?.options.some((option) => option.action === 'CLAIM_DEPOSIT' && option.when === 'NOW');
}
