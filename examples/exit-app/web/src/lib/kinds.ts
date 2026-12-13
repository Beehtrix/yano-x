import type { ActionKind } from './txcheck';

export const KIND_LABELS: Record<ActionKind, string> = {
  EXIT_CLAIM: 'Reserved withdrawal',
  BALANCE_EXIT: 'Frozen balance',
  REFUND_RELEASED: 'Released deposit',
  REFUND_UNCREDITED: 'Uncredited deposit',
  REFUND_ABSENT: 'Unrecorded deposit',
  ACCEPT_PROVED: 'Accept proved deposits',
  CONSOLIDATE: 'Consolidate custody',
  ENTER_EXIT_MODE: 'Enter exit mode',
  FORCED_WITHDRAW: 'Forced withdrawal request',
  FORCED_RELEASE: 'Forced deposit release',
  FORCED_BURN: 'Old forced request'
};

export const KIND_HELP: Record<ActionKind, string> = {
  EXIT_CLAIM: 'A withdrawal the ledger reserved for you; it is paid straight from the vault.',
  BALANCE_EXIT: 'Your balance as of the frozen root, paid from the vault now that the deployment is in exit mode.',
  REFUND_RELEASED: 'A deposit the ledger released back to you.',
  REFUND_UNCREDITED: 'A deposit that was never credited; you take it back.',
  REFUND_ABSENT: 'A deposit with no record at the frozen root; you take it back.',
  ACCEPT_PROVED: 'Moves credited deposits into the vault\'s custody so balances become exitable. Anyone may run it.',
  CONSOLIDATE: 'Merges fragmented custody so exits fit in one transaction. Anyone may run it.',
  ENTER_EXIT_MODE: 'Freezes the vault at the last anchored root so everyone can exit from L1.',
  FORCED_WITHDRAW: 'Posts a request on L1 that the operators must honour, or exit mode can be entered.',
  FORCED_RELEASE: 'Asks on L1 for a held deposit to be released.',
  FORCED_BURN: 'Burns a processed or stale request and returns its ADA and tokens to you.'
};

/** The exits a user takes for themselves, in display order. */
export const USER_KINDS: ActionKind[] = ['EXIT_CLAIM', 'BALANCE_EXIT', 'REFUND_RELEASED', 'REFUND_UNCREDITED',
  'REFUND_ABSENT'];
export const VAULT_KINDS: ActionKind[] = ['ENTER_EXIT_MODE', 'ACCEPT_PROVED', 'CONSOLIDATE'];
