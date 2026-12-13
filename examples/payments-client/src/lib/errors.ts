/**
 * Human-readable text for the codes the asset-payments ledger and its domain API return: receipt rejection reasons,
 * admission refusals and API error codes. The code itself is always shown next to the text, since it is what the
 * ledger decided; the text only explains it.
 */
import { ApiError } from './api';
import { ControlsRefusal } from './controls';

const MESSAGES: Record<string, string> = {
  // Receipt rejections (the state machine decided the intent).
  SESSION_LIMIT: 'The payment is over the session\'s per-payment or total limit.',
  GRANT_EXPIRED: 'The session has expired. Authorize a new one.',
  UNKNOWN_GRANT: 'The session is not on the ledger: it was revoked, replaced or never accepted.',
  ACTION_NOT_DELEGABLE: 'A session key may only send transfers; this action needs the owner\'s signature.',
  TOO_MANY_GRANTS: 'This account has the maximum number of active sessions. Revoke one first.',
  INSUFFICIENT_BALANCE: 'The available balance is too low for this amount.',
  INSUFFICIENT_MIN_ADA_CREDIT: 'The account\'s min-ADA credit for this asset is lower than the amount requested.',
  BELOW_MINIMUM: 'The amount is below the ledger\'s minimum for this action.',
  BALANCE_OVERFLOW: 'The recipient\'s balance would overflow.',
  SELF_TRANSFER: 'An account cannot send to itself.',
  UNKNOWN_RECIPIENT: 'The recipient account is not registered on this ledger.',
  INFEASIBLE_RECIPIENT: 'The withdrawal address cannot be paid on L1.',
  UNKNOWN_ASSET: 'This asset is not in the ledger\'s registry.',
  UNKNOWN_VAULT: 'This vault is not in the ledger\'s registry.',
  ASSET_RETIRED: 'This asset is retired; it accepts no more actions.',
  TRANSFERS_PAUSED: 'Transfers of this asset are paused by governance.',
  DEPOSITS_PAUSED: 'Deposits of this asset are paused by governance.',
  WITHDRAWALS_DISABLED: 'Withdrawals are disabled on this ledger (no payout observer).',
  VAULT_LOVELACE_CAP: 'The min-ADA lovelace requested is over the payout cap.',
  OWNER_ONLY: 'Only the account owner can do this.',
  SAME_OWNER: 'The new owner is the current owner.',
  ACCOUNT_NOT_REGISTERED: 'The account is not registered yet. Register it first.',
  BAD_BODY: 'The ledger could not decode the intent body.',
  INVALID_COMMAND: 'The ledger refused the command as malformed.',
  UNSUPPORTED_ACTION: 'The ledger does not support this action.',
  // Admission refusals (the intent never reached the state machine).
  REPLAYED: 'This intent was already submitted.',
  UNAUTHENTICATED: 'The signature does not authorize this account.',
  WRONG_DOMAIN: 'The intent is bound to another chain or network.',
  INVALID_INTENT: 'The intent is malformed or has expired.',
  NOT_AUTHORIZED: 'The signer is not allowed to act for this account.',
  DOMAIN_HALTED: 'The payments domain is halted; only exits are possible.',
  // Domain API errors.
  VAULT_NOT_ACTIVE: 'The vault is not active yet: the L1 tip has not reached its activation slot.',
  L1_TIP_UNKNOWN: 'The node does not know the Cardano tip yet. Wait until it has synced, then retry.',
  L1_PARAMETERS_UNAVAILABLE: 'The node has no Cardano protocol parameters yet. Wait until it has synced, then retry.',
  DATUM_TOO_LARGE: 'The deposit datum is larger than the deposit observer reads.',
  CANNOT_BUILD: 'The node could not build a deposit from this wallet\'s UTxOs (not enough funds?).',
  INVALID_ADDRESS: 'That is not a valid Cardano address.',
  UNSUPPORTED_ADDRESS: 'This address type cannot own an account or receive a payout.',
  WRONG_NETWORK: 'The address is for another network.',
  INVALID_ACCOUNT_ID: 'An account id is 28 bytes of hex.',
  INVALID_QUANTITY: 'The amount is not a valid quantity.',
  INVALID_LIMIT: 'The session limit is not valid.',
  CHAIN_NOT_FOUND: 'The node hosts no chain with this id.',
  NOT_A_PAYMENTS_CHAIN: 'This chain is not an asset-payments ledger.',
  L1_SUBMIT: 'The Cardano node refused the transaction.',
  // Deposit records (the deposit observer decided the output).
  NOT_A_DEPOSIT: 'The output is not a deposit.',
  FLOOR_TOP_UP: 'The output tops up the vault\'s floor and credits nobody.',
  DATUM_MALFORMED: 'The output\'s deposit datum is malformed.',
  UNREGISTERED_ASSET: 'The output carries an asset the registry does not know.',
  MIXED_ASSETS: 'The output carries more than one asset.',
  ZERO_AMOUNT: 'The output deposits nothing.',
  UNKNOWN_BENEFICIARY: 'The beneficiary account was not registered when the deposit was observed.',
  INCONSISTENT_VALUE: 'The output\'s value is inconsistent.',
  // ADR-065: the open vault, held deposits, claims and releases.
  // Reason texts state what the ledger recorded; what to do next is only ever the node's current guidance.
  PENDING_LISTING: 'Held: recorded uncredited because the token was not listed, or its lane not creditable, when '
    + 'the deposit was observed.',
  RELEASED: 'Released by its owner: it can never be credited.',
  NOT_A_TOKEN: 'A lovelace-only output at the open vault; it is never credited.',
  DEDICATED_ASSET: 'This asset has its own vault; sent to the open vault it is never credited.',
  LANE_NOT_LISTED: 'The token is not listed as a lane.',
  LANE_NOT_FUNDED: 'The lane\'s floor is not funded.',
  NOT_BOOTSTRAPPED: 'The vault\'s settlement shards are not bootstrapped yet.',
  NOT_ANCHORED: 'The chain\'s L1 anchor gate has not opened yet.',
  THREAD_NOT_PLACED: 'The gateway\'s exit-mode thread is not verified on L1 yet.',
  NOT_HELD: 'The deposit is not held: it was already credited, released, or never claimable.',
  NOT_BENEFICIARY: 'Only the deposit\'s beneficiary account can do this.',
  NOT_RELEASABLE: 'The deposit cannot be released: it is credited, already released, or of a kind that is swept.',
  NOT_OPEN_VAULT: 'Only an open-vault deposit can be released; a dedicated vault\'s record never changes.',
  UNKNOWN_DEPOSIT: 'No deposit is recorded under this id.',
  EXIT_MODE: 'The ledger has recorded exit mode: no claim, release, transfer or credit is possible; exits run on L1.',
  UNLISTED_ASSET: 'This token is not listed, and this chain has no open vault to hold it.',
  LANES_FULL: 'Every lane under the open vault\'s max-lanes is taken: no further token can ever be listed here.',
  CIP113_POLICY: 'A token under a CIP-113 asset\'s policy can never be listed as a lane.',
  NEVER_CREDITED: 'The ledger would never credit this deposit.',
  PROGRAMMABLE_VAULT: 'This vault holds a programmable (CIP-113) asset; this client does not build its deposits.',
  CREDITED_IF_FITS: 'Credited once Cardano is stable, if the amount fits the account\'s balance limits.',
  UNPAYABLE_REFUND_ADDRESS: 'The open vault cannot refund to this wallet\'s address.',
  // ADR-066: asset controls. A control never stops a deposit, a forced withdrawal or an exit (I59, I62).
  ACCOUNT_FROZEN: 'The asset\'s issuer has frozen this account for this asset: it cannot send or withdraw it. '
    + 'Ledger controls never block deposits, forced withdrawals or exits; the asset\'s own L1 rules and the vault\'s '
    + 'status still apply.',
  RECIPIENT_FROZEN: 'The asset\'s issuer has frozen the recipient\'s account for this asset: it cannot receive it.',
  ACCOUNT_HELD: 'The ledger\'s members have put this account on hold: it cannot send or withdraw any asset. '
    + 'Ledger controls never block deposits, forced withdrawals or exits; the asset\'s own L1 rules and the vault\'s '
    + 'status still apply.',
  RECIPIENT_HELD: 'The ledger\'s members have put the recipient\'s account on hold: it cannot receive any asset.',
  ASSET_PAUSED_BY_ISSUER: 'The asset\'s issuer has paused its transfers and withdrawals in the ledger. Ledger '
    + 'controls never block deposits, forced withdrawals or exits; the asset\'s own L1 rules and the vault\'s status '
    + 'still apply.',
  ISSUER_POWER_ABSENT: 'The asset does not give its issuer this power, or the ledger\'s members have removed it.',
  THRESHOLD_TOO_LOW: 'With forced transfers enabled, the issuer admin and every forced-transfer authority need at '
    + 'least two signatures.',
  NO_ESCAPE_HATCH: 'This ledger has no forced-withdrawal escape hatch, so an account cannot be put on hold.',
  KYC_REQUIRED: 'This asset requires the sender to hold a valid KYC attestation from one of its trusted verifiers, '
    + 'and this account has none now (none, expired or revoked). KYC never gates deposits, withdrawals, forced '
    + 'withdrawals or exits; the asset\'s own L1 rules and the vault\'s status still apply.',
  RECIPIENT_KYC_REQUIRED: 'This asset requires the recipient to hold a valid KYC attestation from one of its trusted '
    + 'verifiers, and the recipient has none now.',
  ASSET_HELD: 'The ledger\'s members hold this asset after an issuer event: its transfers and withdrawals are paused.',
  NOT_FROZEN: 'The account is not frozen for this asset.',
  NOT_PAUSED: 'The asset is not paused by its issuer.',
  UNKNOWN_ACCOUNT: 'The source account is not registered on this ledger.',
  BAD_AMOUNT: 'The amount must be positive.',
  OUT_OF_RANGE: 'A value is larger than the ledger stores (0 to 2^63-1).'
};

/** The node's own words for each refusal code (payments/refusal-codes), once read; preferred over the table above. */
let nodeWords: Record<string, string> = {};

export function setNodeRefusals(words: Record<string, string> | undefined): void {
  nodeWords = Object.fromEntries(Object.entries(words ?? {}).filter(([code, text]) =>
    /^[A-Z0-9_]{1,64}$/.test(code) && typeof text === 'string' && text.length > 0 && text.length <= 600));
}

/**
 * W10: codes whose text qualifies what still works (deposits, forced withdrawals, exits). Until the node words them
 * with their scope ("the asset's own L1 rules and the vault's status still apply"), this client's text wins.
 */
const LOCAL_FIRST = new Set(['ACCOUNT_FROZEN', 'ACCOUNT_HELD', 'ASSET_PAUSED_BY_ISSUER', 'KYC_REQUIRED']);

/** The explanation of a ledger or API code: the node's words, else this client's table, else undefined. */
export function describeCode(code: string | undefined | null): string | undefined {
  if (!code) return undefined;
  return LOCAL_FIRST.has(code) ? MESSAGES[code] ?? nodeWords[code] : nodeWords[code] ?? MESSAGES[code];
}

/** Thrown when the user closes a review without signing; never shown as an error. */
export class Cancelled extends Error {
  constructor() {
    super('cancelled');
  }
}

/** A readable message for any error a flow throws (null for a user cancel). */
export function errorMessage(error: unknown): string | null {
  if (error instanceof Cancelled) return null;
  if (error instanceof ControlsRefusal) return `${error.message} (${error.code})`;
  if (error instanceof ApiError) {
    const known = describeCode(error.code);
    return known ? `${known} (${error.code})` : `${error.code}: ${error.message}`;
  }
  const text = error instanceof Error ? error.message : String(error);
  // CIP-30 wallets reject with {code, info} objects rather than Errors.
  if (typeof error === 'object' && error !== null && 'info' in error) {
    return `The wallet refused: ${String((error as { info: unknown }).info)}`;
  }
  return text;
}
