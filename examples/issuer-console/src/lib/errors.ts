/**
 * Plain words for the codes the ledger and the domain API return for issuer commands (ADR-066). The code is always
 * shown next to the text: it is what the ledger decided.
 */
import { ApiError } from './api';

const MESSAGES: Record<string, string> = {
  // Issuer receipt refusals (an authenticated command, decided by the ledger).
  ISSUER_POWER_ABSENT: 'The asset does not give its issuer this power, or the ledger\'s members have removed it.',
  THRESHOLD_TOO_LOW: 'With forced transfers enabled, the issuer admin and every forced-transfer authority need at least '
    + 'two signatures.',
  EXIT_MODE: 'The ledger is in exit mode: no issuer command applies any more.',
  NOT_FROZEN: 'The account is not frozen for this asset.',
  NOT_PAUSED: 'The asset is not paused by its issuer.',
  SELF_TRANSFER: 'A forced transfer\'s source and destination are the same account.',
  UNKNOWN_ACCOUNT: 'The source account is not registered on this ledger.',
  UNKNOWN_RECIPIENT: 'The destination account is not registered on this ledger.',
  INSUFFICIENT_BALANCE: 'The source account\'s available balance is smaller than the amount (reserved amounts never '
    + 'move).',
  BALANCE_OVERFLOW: 'The destination\'s balance would exceed the largest amount the ledger holds.',
  RECIPIENT_FROZEN: 'The destination account is frozen for this asset; a forced transfer never pays a frozen account.',
  RECIPIENT_HELD: 'The ledger\'s members hold the destination account; a forced transfer never pays a held account.',
  RECIPIENT_KYC_REQUIRED: 'The destination needs a valid KYC attestation for this asset.',
  BAD_AMOUNT: 'The amount must be positive.',
  // ADR-066 D6a: KYC.
  KYC_REQUIRED: 'The asset requires the sender to hold a valid KYC attestation.',
  UNKNOWN_VERIFIER: 'No asset\'s policy has ever listed this verifier key, so the ledger writes nothing from it.',
  UNTRUSTED_VERIFIER: 'No asset trusts this verifier now, and it has no entry for this account to update.',
  STALE_SEQ: 'seq must be greater than the one stored for this account and verifier.',
  // Holder-side codes, shown when checking an account.
  ACCOUNT_FROZEN: 'The issuer has frozen this account for this asset.',
  ACCOUNT_HELD: 'The ledger\'s members hold this account for every asset.',
  ASSET_PAUSED_BY_ISSUER: 'The issuer has paused this asset\'s transfers and withdrawals.',
  // Domain API pre-checks (issuer-commands/encode and message).
  OUT_OF_RANGE: 'A value is larger than the ledger stores (0 to 2^63-1, 9223372036854775807): a message carrying it '
    + 'would never be accepted.',
  NOT_AUTHORIZED: 'The signatures do not meet the threshold of the action\'s current authority (its role holder or the '
    + 'admin; both admins for a rotation), or one does not sign this body.',
  EXPIRED: 'The command has expired, or its expiry is further out than the chain\'s TTL allows.',
  ALREADY_USED: 'This command id already has a receipt on this vault.',
  NO_CONTROLS: 'This vault declares no issuer controls.',
  WRONG_DOMAIN: 'The command is bound to another chain.',
  UNKNOWN_VAULT: 'No vault with this id is registered.',
  INVALID_REQUEST: 'The node refused the request as malformed.',
  CHAIN_NOT_FOUND: 'The node hosts no chain with this id.',
  NOT_A_PAYMENTS_CHAIN: 'This chain is not an asset-payments ledger.',
};

/** The node's words for each refusal code (payments/refusal-codes), once read; preferred over the table above. */
let nodeWords: Record<string, string> = {};

export function setNodeRefusals(words: Record<string, string> | undefined): void {
  nodeWords = Object.fromEntries(Object.entries(words ?? {}).filter(([code, text]) =>
    /^[A-Z0-9_]{1,64}$/.test(code) && typeof text === 'string' && text.length > 0 && text.length <= 600));
}

export function describeCode(code: string | null | undefined): string | undefined {
  if (!code) return undefined;
  if (nodeWords[code] ?? MESSAGES[code]) return nodeWords[code] ?? MESSAGES[code];
  // The encoders' 400 answers: INVALID_SEQ, INVALID_NOTAFTERMS, ... a malformed or fractional number.
  if (code.startsWith('INVALID_')) return 'The node refused a malformed value: numbers are whole, non-negative and '
    + 'written in decimal.';
  return undefined;
}

export function errorMessage(error: unknown): string {
  if (error instanceof ApiError) {
    const known = describeCode(error.code);
    return known ? `${known} (${error.code}: ${error.message})` : `${error.code}: ${error.message}`;
  }
  if (typeof error === 'object' && error !== null && 'info' in error) {
    return `The wallet refused: ${String((error as { info: unknown }).info)}`;
  }
  return error instanceof Error ? error.message : String(error);
}
