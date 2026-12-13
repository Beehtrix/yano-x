/**
 * The explorer's view of a finalized message: a strict, bounded decoder for the asset-payments ledger's message
 * forms, and the checks that bind a receipt or deposit record to the message it is shown with.
 *
 *   asset-payments.intents        PaymentsMessageV1 [1, 0, cose_sign1, cose_key] / [1, 1, envelope, signature]
 *                                 / [1, 2, current_sign1, current_key, new_sign1, new_key], over IntentEnvelopeV1
 *   ~l1/<observer>                L1Observation [1, observer_id, [0, tx_id] / [1, epoch], ordinal, slot, block_hash,
 *                                 claim], the claim an AssetDepositClaimV1 or a PayoutObservationV1
 *   ~governance/asset-payments    PaymentsGovernanceV1 [1, sequence, [0, vault_id, status] / [1] / [2]
 *                                 / [7, account_id, reason_hash] / [8, account_id] / [9, vault_id, powers]]
 *   asset-payments.kyc            KycAttestationV1 [domain_id, account, verifier, seq, issued_at_ms, expires_at_ms,
 *                                 claims_hash, cose_sign1, cose_key] (ADR-066 D6a)
 *   asset-payments.issuer         IssuerCommandV1 [[domain_id, vault_id, action, command_id, not_after_ms],
 *                                 [+ [key_hash, cose_sign1, cose_key]]] (ADR-066 D3)
 *
 * Every input is node data. A body is decoded only up to MAX_BODY_BYTES and MAX_DEPTH, every error is caught, and
 * a message that does not decode is an "unknown message" with its topic and size. Nothing decoded here is verified:
 * a receipt's outcome proof (verified here, ADR-059 D14) or a deposit record's state proof makes an outcome
 * verified, and the explorer says so.
 */
import { encode, readAll, type Item } from './cbor';
import { MAX_BODY_BYTES, type ChainMessage } from './chain';
import { parseCoseSign1 } from './cose';
import { describeCode } from './errors';
import { fromHex, toHex } from './hex';
import { ACTIONS, INTENT_TAG, INTENT_TOPIC, intentId as computeIntentId, type IntentDomain } from './intents';
import type { ReceiptView } from './api';
import type { Fact } from './proof';
import { checkReceipt, notIndexedText, type VerifiedCheck } from './receipts';

/** Deeper than any form above (the session limits are three levels down). */
export const MAX_DEPTH = 8;
export const GOVERNANCE_TOPIC = '~governance/asset-payments';
export const ASSET_STATUSES = ['ACTIVE', 'DEPOSITS_PAUSED', 'TRANSFERS_PAUSED', 'WIND_DOWN', 'RETIRED'] as const;
/** VaultOutputShape codes 0-6. */
export const VAULT_OUTPUT_SHAPES = ['DEPOSIT', 'CONTINUATION', 'FLOOR_TOP_UP', 'MIGRATION_IN', 'OTHER',
  'LANE_CONTINUATION', 'LANE_TOP_UP'] as const;
export const DEPOSIT_STATUSES = ['CREDITED', 'UNCREDITED', 'UNATTRIBUTED', 'OPERATIONAL'] as const;
export const DEPOSIT_REASONS = ['NONE', 'NOT_A_DEPOSIT', 'FLOOR_TOP_UP', 'DATUM_MALFORMED', 'UNKNOWN_VAULT',
  'DEPOSITS_PAUSED', 'UNREGISTERED_ASSET', 'MIXED_ASSETS', 'ZERO_AMOUNT', 'UNKNOWN_BENEFICIARY', 'BALANCE_OVERFLOW',
  'INCONSISTENT_VALUE', 'WIRING_UNPINNED', 'INELIGIBLE_ACTION', 'UNKNOWN_ACTION', 'ASSET_HELD',
  // ADR-065 D7, D9 (codes 16-19).
  'PENDING_LISTING', 'RELEASED', 'NOT_A_TOKEN', 'DEDICATED_ASSET'] as const;

export type TxKind = 'register' | 'transfer' | 'session-pay' | 'session-authorize' | 'revoke' | 'withdraw' | 'rotate'
  | 'claim-deposit' | 'release-deposit' | 'deposit' | 'payout' | 'observation' | 'governance' | 'issuer'
  | 'forced-transfer' | 'kyc' | 'unknown';

/** ADR-066 D6a: the KYC attestation topic. */
export const KYC_TOPIC = 'asset-payments.kyc';

/** A decoded KYC attestation or revocation. Nothing here is verified: the ledger checks the verifier's signature. */
export interface KycStatement {
  domainId: string;
  account: string;
  verifier: string;
  seq: bigint;
  issuedAtMs: bigint;
  /** 0 is a revocation. */
  expiresAtMs: bigint;
  claimsHash: string;
  revocation: boolean;
  /** The raw address in the signature's protected header, as reported. */
  signerAddress?: string;
}

/** ADR-066 D3: the issuer command topic. */
export const ISSUER_TOPIC = 'asset-payments.issuer';
/** IssuerCommandV1 action codes 0-6. */
export const ISSUER_ACTIONS = ['FREEZE_ACCOUNT', 'UNFREEZE_ACCOUNT', 'FORCED_TRANSFER', 'ROTATE_ADMIN', 'SET_ROLE',
  'PAUSE_TRANSFERS', 'SET_KYC_POLICY'] as const;
export const ISSUER_ROLES = ['FREEZER', 'FORCED_TRANSFER', 'PAUSER', 'KYC_MANAGER'] as const;
/** The power bits of ADR-066 D2. */
export const POWER_NAMES = ['FREEZE', 'FORCED_TRANSFER', 'PAUSE', 'KYC'] as const;

export function powerNames(powers: number): string[] {
  return POWER_NAMES.filter((_, bit) => (powers & (1 << bit)) !== 0);
}

export interface Authority {
  threshold: number;
  keys: string[];
}

/** A decoded issuer command (ADR-066 D3). Nothing here is verified: the ledger checks every signature. */
export interface IssuerCommand {
  domainId: string;
  vaultId: string;
  commandId: string;
  action: typeof ISSUER_ACTIONS[number];
  notAfterMs: bigint;
  /** The key hashes the command says signed it. */
  signers: string[];
  account?: string;
  reasonHash?: string;
  paused?: boolean;
  role?: typeof ISSUER_ROLES[number];
  /** SetRole's holder; null hands the role back to the admin. */
  holder?: Authority | null;
  newAdmin?: Authority;
}

export const KIND_LABELS: Record<TxKind, string> = {
  register: 'Register', transfer: 'Transfer', 'session-pay': 'Session pay', 'session-authorize': 'Session authorize',
  revoke: 'Revoke session', withdraw: 'Withdraw', rotate: 'Rotate owner', 'claim-deposit': 'Claim deposit',
  'release-deposit': 'Release deposit', deposit: 'Deposit (L1)',
  payout: 'Payout (L1)', observation: 'L1 observation', governance: 'Governance', issuer: 'Issuer command',
  'forced-transfer': 'Forced transfer', kyc: 'KYC attestation', unknown: 'Unknown message',
};

export interface SessionTerms {
  sessionKey: string;
  actions: string[];
  limits: { vaultId: string; perPayment: bigint; cumulative: bigint }[];
  recipients: string[];
  notAfterMs: bigint;
}

export interface DecodedTx {
  /** `${height}:${index}`, unique on the chain. */
  key: string;
  messageId: string;
  height: number;
  index: number;
  topic: string;
  sender: string;
  senderSeq: string;
  size: number;
  bodyHex: string;
  kind: TxKind;
  /** Why the message, or the action body inside a decoded envelope, did not decode. */
  error?: string;
  /** The account that signed an intent. */
  from?: string;
  /** The receiving account: a transfer's recipient, a deposit's beneficiary. */
  to?: string;
  /** The L1 address (raw hex) a withdrawal pays. */
  toAddress?: string;
  /** A transfer names its asset by id; withdrawals, deposits and payouts name the vault. */
  asset?: { policyId: string; assetName: string };
  vaultId?: string;
  /** Base units of the asset (lovelace for ADA). */
  amount?: bigint;
  /** Lovelace that travels with a token: a withdrawal's vault lovelace, a deposit output's lovelace. */
  lovelace?: bigint;
  // Intents
  intentId?: string;
  action?: string;
  authorizer?: 'OWNER' | 'SESSION';
  grantId?: string;
  nonce?: string;
  notAfterMs?: bigint;
  domain?: IntentDomain;
  envelopeHex?: string;
  session?: SessionTerms;
  newOwner?: { credentialKind: number; keyHash: string };
  /** The raw address (hex) in an owner signature's COSE protected header: the key that signed, as reported. */
  signerAddress?: string;
  // L1 observations
  observerId?: string;
  l1TxId?: string;
  outputIndex?: number;
  slot?: bigint;
  l1BlockHash?: string;
  depositId?: string;
  deposit?: { shape: number; beneficiary: 'ACCOUNT' | 'MALFORMED' | 'NONE'; otherAssetCount: bigint };
  payout?: { claimIds: string[] };
  epoch?: bigint;
  // Governance
  governance?: { sequence: bigint; command: 'ASSET_STATUS' | 'PAUSE' | 'RESUME' | 'ACCOUNT_HOLD' | 'ACCOUNT_RESUME'
    | 'ASSET_CONTROLS_RELAX' | 'OTHER'; vaultId?: string; status?: string; accountId?: string; reasonHash?: string;
    powers?: string[]; code?: number };
  // Issuer commands (ADR-066 D3)
  issuer?: IssuerCommand;
  // KYC attestations (ADR-066 D6a)
  kyc?: KycStatement;
}

/** What the decoder needs to know about the chain: its topics. */
export interface DecodeContext {
  intentTopic: string;
  /** ADR-066: the issuer command topic (asset-payments.issuer when absent). */
  issuerTopic?: string;
  /** ADR-066 D6a: the KYC attestation topic (asset-payments.kyc when absent). */
  kycTopic?: string;
  depositTopic?: string;
  payoutTopic?: string;
}

export function contextOf(info: { intentTopic?: string; depositObserverId?: string; payoutObserverId?: string }):
  DecodeContext {
  return {
    intentTopic: info.intentTopic || INTENT_TOPIC,
    depositTopic: info.depositObserverId ? `~l1/${info.depositObserverId}` : undefined,
    payoutTopic: info.payoutObserverId ? `~l1/${info.payoutObserverId}` : undefined,
  };
}

// ------------------------------------------------------------------ strict item readers

class Malformed extends Error {}

function fail(what: string): never {
  throw new Malformed(what);
}

/** Throws when {@code item} nests deeper than MAX_DEPTH (checked level by level, so a wide item costs no stack). */
function checkDepth(item: Item, level = 0): void {
  if (level > MAX_DEPTH) fail('nested too deeply');
  if (item.kind === 'array') for (const child of item.items) checkDepth(child, level + 1);
  else if (item.kind === 'map') for (const [key, value] of item.entries) {
    checkDepth(key, level + 1);
    checkDepth(value, level + 1);
  } else if (item.kind === 'tag') checkDepth(item.item, level + 1);
}

/** One CBOR item spanning all of {@code bytes}, within the size and depth bounds. */
export function readBounded(bytes: Uint8Array): Item {
  if (bytes.length > MAX_BODY_BYTES) fail(`larger than ${MAX_BODY_BYTES} bytes`);
  let item: Item;
  try {
    item = readAll(bytes);
  } catch (error) {
    fail(`not CBOR (${error instanceof Error ? error.message : 'unreadable'})`);
  }
  checkDepth(item);
  return item;
}

function array(item: Item | undefined, min: number, max: number, what: string): Item[] {
  if (!item || item.kind !== 'array' || item.items.length < min || item.items.length > max) fail(what);
  return item.items;
}

function uint(item: Item | undefined, what: string): bigint {
  if (!item || item.kind !== 'uint') fail(what);
  return item.value;
}

function small(item: Item | undefined, what: string): number {
  const value = uint(item, what);
  if (value > BigInt(Number.MAX_SAFE_INTEGER)) fail(what);
  return Number(value);
}

function bytes(item: Item | undefined, what: string, length?: number): Uint8Array {
  if (!item || item.kind !== 'bytes' || (length !== undefined && item.value.length !== length)) fail(what);
  return item.value;
}

function text(item: Item | undefined, what: string, max = 64): string {
  if (!item || item.kind !== 'text' || item.value.length > max) fail(what);
  return item.value;
}

// ------------------------------------------------------------------ intents

interface Envelope {
  domain: IntentDomain;
  action: string;
  accountId: string;
  authorizer: 'OWNER' | 'SESSION';
  grantId?: string;
  nonce: string;
  notAfterMs: bigint;
  body: Uint8Array;
}

export function decodeEnvelope(envelope: Uint8Array): Envelope {
  const items = array(readBounded(envelope), 12, 12, 'the intent envelope is not a 12-element array');
  if (text(items[0], 'intent tag') !== INTENT_TAG) fail('not a yano-intent-v1 envelope');
  const action = text(items[6], 'intent action');
  if (!(ACTIONS as readonly string[]).includes(action)) fail(`unknown action ${action}`);
  const who = array(items[8], 1, 2, 'intent authorizer');
  const kind = small(who[0], 'intent authorizer');
  if (!((kind === 0 && who.length === 1) || (kind === 1 && who.length === 2))) fail('intent authorizer');
  return {
    domain: {
      networkMagic: small(items[1], 'network magic'),
      addressNetworkId: small(items[2], 'address network id'),
      chainId: text(items[3], 'chain id', 128),
      genesisId: toHex(bytes(items[4], 'genesis id', 32)),
      applicationId: text(items[5], 'application id', 128),
    },
    action,
    accountId: toHex(bytes(items[7], 'account id', 28)),
    authorizer: kind === 1 ? 'SESSION' : 'OWNER',
    ...(kind === 1 ? { grantId: toHex(bytes(who[1], 'grant id', 32)) } : {}),
    nonce: toHex(bytes(items[9], 'nonce', 16)),
    notAfterMs: uint(items[10], 'expiry'),
    body: bytes(items[11], 'intent body'),
  };
}

/** The envelope a COSE_Sign1 signed: its payload, which must be the envelope itself (not its hash). */
function signedParts(coseSign1: Uint8Array): { payload: Uint8Array; address: Uint8Array | null } {
  let cose;
  try {
    cose = parseCoseSign1(coseSign1);
  } catch (error) {
    fail(`the COSE_Sign1 is malformed (${error instanceof Error ? error.message : 'unreadable'})`);
  }
  if (cose.hashed === true || !cose.payload) fail('the COSE_Sign1 carries no plain payload');
  return { payload: cose.payload, address: cose.protectedAddress };
}

function assetOf(item: Item | undefined): { policyId: string; assetName: string } {
  const pair = array(item, 2, 2, 'asset id');
  return { policyId: toHex(bytes(pair[0], 'policy id')), assetName: toHex(bytes(pair[1], 'asset name')) };
}

/** The action body's fields; a body that does not decode leaves the envelope's fields and sets an error. */
function bodyFields(action: string, body: Uint8Array): Partial<DecodedTx> {
  const items = (min: number, max: number) => array(readBounded(body), min, max, `the ${action} body is malformed`);
  switch (action) {
    case 'REGISTER_ACCOUNT':
      items(0, 0);
      return {};
    case 'TRANSFER': {
      const [asset, to, amount] = items(3, 3);
      return { asset: assetOf(asset), to: toHex(bytes(to, 'recipient account', 28)), amount: uint(amount, 'amount') };
    }
    case 'AUTHORIZE_SESSION': {
      const [key, actions, limits, recipients, notAfter] = items(5, 5);
      return {
        session: {
          sessionKey: toHex(bytes(key, 'session key', 32)),
          actions: array(actions, 0, 16, 'session actions').map((entry) => text(entry, 'session action')),
          limits: array(limits, 0, 64, 'session limits').map((entry) => {
            const [vault, per, total] = array(entry, 3, 3, 'session limit');
            return { vaultId: toHex(bytes(vault, 'limit vault', 32)), perPayment: uint(per, 'per-payment limit'),
              cumulative: uint(total, 'cumulative limit') };
          }),
          recipients: array(recipients, 0, 256, 'session recipients')
            .map((entry) => toHex(bytes(entry, 'session recipient', 28))),
          notAfterMs: uint(notAfter, 'session expiry'),
        },
      };
    }
    case 'REVOKE_SESSION':
      return { grantId: toHex(bytes(items(1, 1)[0], 'grant id', 32)) };
    case 'REQUEST_WITHDRAWAL': {
      const [vault, recipient, amount, lovelace] = items(4, 4);
      const address = bytes(recipient, 'withdrawal address');
      if (address.length < 1 || address.length > 128) fail('withdrawal address');
      return { vaultId: toHex(bytes(vault, 'vault id', 32)), toAddress: toHex(address), amount: uint(amount, 'amount'),
        lovelace: uint(lovelace, 'vault lovelace') };
    }
    case 'CLAIM_DEPOSIT':
    case 'RELEASE_DEPOSIT':
      return { depositId: toHex(bytes(items(1, 1)[0], 'deposit id', 32)) };
    case 'ROTATE_OWNER': {
      const [kind, keyHash] = items(2, 2);
      return { newOwner: { credentialKind: small(kind, 'credential kind'), keyHash: toHex(bytes(keyHash, 'key hash', 28)) } };
    }
    default:
      fail(`unknown action ${action}`);
  }
}

function intentKind(action: string, authorizer: 'OWNER' | 'SESSION'): TxKind {
  switch (action) {
    case 'REGISTER_ACCOUNT': return 'register';
    case 'TRANSFER': return authorizer === 'SESSION' ? 'session-pay' : 'transfer';
    case 'AUTHORIZE_SESSION': return 'session-authorize';
    case 'REVOKE_SESSION': return 'revoke';
    case 'REQUEST_WITHDRAWAL': return 'withdraw';
    case 'ROTATE_OWNER': return 'rotate';
    case 'CLAIM_DEPOSIT': return 'claim-deposit';
    case 'RELEASE_DEPOSIT': return 'release-deposit';
    default: return 'unknown';
  }
}

function decodeIntent(body: Uint8Array): Partial<DecodedTx> {
  const items = array(readBounded(body), 4, 6, 'not a payments message');
  if (uint(items[0], 'payments message version') !== 1n) fail('unknown payments message version');
  const form = uint(items[1], 'payments message kind');
  let envelopeBytes: Uint8Array;
  let signer: Uint8Array | null = null;
  if (form === 0n && items.length === 4) {
    ({ payload: envelopeBytes, address: signer } = signedParts(bytes(items[2], 'COSE_Sign1')));
    bytes(items[3], 'COSE_Key');
  } else if (form === 1n && items.length === 4) {
    envelopeBytes = bytes(items[2], 'envelope');
    bytes(items[3], 'session signature', 64);
  } else if (form === 2n && items.length === 6) {
    ({ payload: envelopeBytes, address: signer } = signedParts(bytes(items[2], 'current owner COSE_Sign1')));
    for (const i of [3, 4, 5]) bytes(items[i], 'rotation part');
  } else {
    fail('unknown payments message kind');
  }
  const envelope = decodeEnvelope(envelopeBytes);
  if ((form === 1n) !== (envelope.authorizer === 'SESSION')) fail('the signature form does not match the authorizer');
  const fields: Partial<DecodedTx> = {
    kind: intentKind(envelope.action, envelope.authorizer),
    intentId: computeIntentId(envelopeBytes),
    envelopeHex: toHex(envelopeBytes),
    action: envelope.action,
    from: envelope.accountId,
    authorizer: envelope.authorizer,
    ...(envelope.grantId ? { grantId: envelope.grantId } : {}),
    nonce: envelope.nonce,
    notAfterMs: envelope.notAfterMs,
    domain: envelope.domain,
    ...(signer && signer.length > 0 && signer.length <= 128 ? { signerAddress: toHex(signer) } : {}),
  };
  try {
    return { ...fields, ...bodyFields(envelope.action, envelope.body) };
  } catch (error) {
    // The ledger rejects such an intent (BAD_BODY); the envelope is still worth showing.
    return { ...fields, error: error instanceof Error ? error.message : 'the action body is malformed' };
  }
}

// ------------------------------------------------------------------ L1 observations

function decodeDepositClaim(items: Item[]): Partial<DecodedTx> {
  // [1, deposit_id, vault_id, tx_id, output_index, slot, block_hash, shape, beneficiary, registered_quantity,
  //  lovelace, other_asset_count, value_hash]
  const beneficiary = array(items[8], 1, 2, 'deposit beneficiary');
  const tag = small(beneficiary[0], 'deposit beneficiary');
  let account: string | undefined;
  if (tag === 0 && beneficiary.length === 2) account = toHex(bytes(beneficiary[1], 'beneficiary account', 28));
  else if (!((tag === 1 && beneficiary.length === 2) || (tag === 2 && beneficiary.length === 1))) {
    fail('deposit beneficiary');
  }
  bytes(items[12], 'deposit value hash', 32);
  return {
    kind: 'deposit',
    depositId: toHex(bytes(items[1], 'deposit id', 32)),
    vaultId: toHex(bytes(items[2], 'vault id', 32)),
    l1TxId: toHex(bytes(items[3], 'L1 transaction id', 32)),
    outputIndex: small(items[4], 'output index'),
    ...(account ? { to: account } : {}),
    deposit: { shape: small(items[7], 'output shape'), beneficiary: tag === 0 ? 'ACCOUNT' : tag === 1 ? 'MALFORMED'
      : 'NONE', otherAssetCount: uint(items[11], 'other asset count') },
    amount: uint(items[9], 'registered quantity'),
    lovelace: uint(items[10], 'lovelace'),
  };
}

function decodePayout(items: Item[]): Partial<DecodedTx> {
  // [1, 0, domain_id, vault_id, tx_id, slot, block_hash, shard_index, shard_output_index, source, [+ claim_id],
  //  [+ payout], summary]
  return {
    kind: 'payout',
    vaultId: toHex(bytes(items[3], 'vault id', 32)),
    l1TxId: toHex(bytes(items[4], 'L1 transaction id', 32)),
    payout: { claimIds: array(items[10], 1, 256, 'payout claim ids').map((id) => toHex(bytes(id, 'claim id', 32))) },
  };
}

function decodeObservation(body: Uint8Array, ctx: DecodeContext, topic: string): Partial<DecodedTx> {
  const items = array(readBounded(body), 7, 7, 'not an L1 observation');
  if (uint(items[0], 'observation version') !== 1n) fail('unknown observation version');
  const anchor = array(items[2], 2, 2, 'observation anchor');
  const anchorTag = small(anchor[0], 'observation anchor');
  const fields: Partial<DecodedTx> = {
    kind: 'observation',
    observerId: text(items[1], 'observer id', 128),
    slot: uint(items[4], 'slot'),
    l1BlockHash: toHex(bytes(items[5], 'L1 block hash')),
  };
  if (anchorTag === 0) fields.l1TxId = toHex(bytes(anchor[1], 'anchor transaction', 32));
  else if (anchorTag === 1) fields.epoch = uint(anchor[1], 'anchor epoch');
  else fail('unknown observation anchor');
  uint(items[3], 'event ordinal');
  const claimBytes = bytes(items[6], 'observation claim');
  let claim: Item[];
  try {
    claim = array(readBounded(claimBytes), 1, 32, 'claim');
  } catch {
    return fields;
  }
  // Only this chain's deposit and payout topics carry the claims the ledger acts on.
  if (topic === ctx.depositTopic && claim.length === 13 && claim[1]?.kind === 'bytes') {
    const deposit = decodeDepositClaim(claim);
    if (fields.l1TxId !== deposit.l1TxId) fail("the deposit claim's transaction is not the observation's anchor");
    return { ...fields, ...deposit };
  }
  if (topic === ctx.payoutTopic && claim.length === 13 && claim[1]?.kind === 'uint') {
    return { ...fields, ...decodePayout(claim) };
  }
  return fields;
}

// ------------------------------------------------------------------ governance

function decodeGovernance(body: Uint8Array): Partial<DecodedTx> {
  const items = array(readBounded(body), 3, 3, 'not a governance command');
  if (uint(items[0], 'governance version') !== 1n) fail('unknown governance version');
  const action = array(items[2], 1, 6, 'governance action');
  const code = small(action[0], 'governance action');
  const sequence = uint(items[1], 'governance sequence');
  if (code === 0 && action.length === 3) {
    const status = small(action[2], 'asset status');
    if (status >= ASSET_STATUSES.length) fail('unknown asset status');
    return { kind: 'governance', vaultId: toHex(bytes(action[1], 'vault id', 32)),
      governance: { sequence, command: 'ASSET_STATUS', vaultId: toHex(bytes(action[1], 'vault id', 32)),
        status: ASSET_STATUSES[status] } };
  }
  if (code === 0) fail('asset status takes a vault and a status');
  if ((code === 1 || code === 2) && action.length === 1) {
    return { kind: 'governance', governance: { sequence, command: code === 1 ? 'PAUSE' : 'RESUME' } };
  }
  // ADR-066 D6: the members' account hold and resume, and the relaxation of an asset's issuer powers.
  if (code === 7 && action.length === 3) {
    return { kind: 'governance', governance: { sequence, command: 'ACCOUNT_HOLD',
      accountId: toHex(bytes(action[1], 'account id', 28)), reasonHash: toHex(bytes(action[2], 'reason hash', 32)) } };
  }
  if (code === 8 && action.length === 2) {
    return { kind: 'governance', governance: { sequence, command: 'ACCOUNT_RESUME',
      accountId: toHex(bytes(action[1], 'account id', 28)) } };
  }
  if (code === 9 && action.length === 3) {
    const powers = small(action[2], 'powers');
    if (powers > 15) fail('powers');
    return { kind: 'governance', vaultId: toHex(bytes(action[1], 'vault id', 32)), governance: { sequence,
      command: 'ASSET_CONTROLS_RELAX', vaultId: toHex(bytes(action[1], 'vault id', 32)), powers: powerNames(powers) } };
  }
  // ASSET_HOLD, ASSET_RESUME, ASSET_REWIRE and ASSET_REGISTER (codes 3-6): shown by code only.
  if (code >= 3 && code <= 6) return { kind: 'governance', governance: { sequence, command: 'OTHER', code } };
  fail('unknown governance action');
}

// ------------------------------------------------------------------ issuer commands (ADR-066 D3)

function authorityOf(item: Item | undefined, what: string): Authority {
  const [threshold, keys] = array(item, 2, 2, what);
  const list = array(keys, 1, 8, what).map((key) => toHex(bytes(key, `${what} key`, 28)));
  const m = small(threshold, what);
  if (m < 1 || m > list.length) fail(what);
  return { threshold: m, keys: list };
}

/** The body every signer signs: [domain_id, vault_id, action, command_id, not_after_ms]. */
export function decodeIssuerBody(item: Item): Omit<IssuerCommand, 'signers'> {
  const [domain, vault, actionItem, command, notAfter] = array(item, 5, 5, 'the issuer body is not a 5-element array');
  const action = array(actionItem, 2, 5, 'issuer action');
  const code = small(action[0], 'issuer action');
  const name = ISSUER_ACTIONS[code] ?? fail('unknown issuer action');
  const arity = [3, 2, 5, 2, 3, 3, 2][code];
  if (action.length !== arity) fail(`${name} takes ${arity - 1} fields`);
  const base = { domainId: toHex(bytes(domain, 'domain id', 32)), vaultId: toHex(bytes(vault, 'vault id', 32)),
    commandId: toHex(bytes(command, 'command id', 32)), notAfterMs: uint(notAfter, 'expiry'), action: name };
  switch (name) {
    case 'FREEZE_ACCOUNT':
      return { ...base, account: toHex(bytes(action[1], 'account', 28)), reasonHash: toHex(bytes(action[2], 'reason', 32)) };
    case 'UNFREEZE_ACCOUNT':
      return { ...base, account: toHex(bytes(action[1], 'account', 28)) };
    case 'FORCED_TRANSFER':
      return { ...base, account: toHex(bytes(action[1], 'from', 28)), reasonHash: toHex(bytes(action[4], 'reason', 32)) };
    case 'ROTATE_ADMIN':
      return { ...base, newAdmin: authorityOf(action[1], 'new admin') };
    case 'SET_ROLE': {
      const role = ISSUER_ROLES[small(action[1], 'role')] ?? fail('unknown role');
      const holder = action[2]?.kind === 'array' && action[2].items.length === 0 ? null : authorityOf(action[2], 'holder');
      return { ...base, role, holder };
    }
    case 'PAUSE_TRANSFERS': {
      const flag = small(action[1], 'paused');
      if (flag > 1) fail('paused');
      return { ...base, paused: flag === 1, reasonHash: toHex(bytes(action[2], 'reason', 32)) };
    }
    default:
      return base;
  }
}

/**
 * KycAttestationV1: the body's seven elements, then the verifier's COSE_Sign1 and COSE_Key. The signature's payload
 * must be exactly the body (re-encoded here from its elements, the canonical form); a mismatch is reported.
 */
function decodeKyc(body: Uint8Array): Partial<DecodedTx> {
  const items = array(readBounded(body), 9, 9, 'not a KYC attestation');
  // X2: KycAttestationV1's own bounds: seq and the times are Java longs; each COSE part is 1 to 4,096 bytes.
  const long = (item: Item | undefined, what: string) => {
    const value = uint(item, what);
    if (value > (1n << 63n) - 1n) fail(`${what} is above 2^63-1`);
    return value;
  };
  const part = (item: Item | undefined, what: string) => {
    const value = bytes(item, what);
    if (value.length < 1 || value.length > 4_096) fail(`${what} is 1 to 4,096 bytes`);
    return value;
  };
  const statement: KycStatement = {
    domainId: toHex(bytes(items[0], 'domain id', 32)), account: toHex(bytes(items[1], 'account', 28)),
    verifier: toHex(bytes(items[2], 'verifier', 28)), seq: long(items[3], 'seq'),
    issuedAtMs: long(items[4], 'issuedAtMs'), expiresAtMs: long(items[5], 'expiresAtMs'),
    claimsHash: toHex(bytes(items[6], 'claims hash', 32)), revocation: false,
  };
  statement.revocation = statement.expiresAtMs === 0n;
  part(items[8], 'COSE_Key');
  const { payload, address } = signedParts(part(items[7], 'COSE_Sign1'));
  if (address && address.length > 0 && address.length <= 128) statement.signerAddress = toHex(address);
  const signed = encode([fromHex(statement.domainId), fromHex(statement.account), fromHex(statement.verifier),
    statement.seq, statement.issuedAtMs, statement.expiresAtMs, fromHex(statement.claimsHash)]);
  const fields: Partial<DecodedTx> = { kind: 'kyc', kyc: statement, to: statement.account };
  return toHex(payload) === toHex(signed) ? fields
    : { ...fields, error: 'the signature covers other bytes than this attestation' };
}

function decodeIssuer(body: Uint8Array): Partial<DecodedTx> {
  const [bodyItem, signatures] = array(readBounded(body), 2, 2, 'not an issuer command');
  const command = decodeIssuerBody(bodyItem);
  const signers = array(signatures, 1, 16, 'issuer signatures').map((entry) => {
    const [key, sign1, coseKey] = array(entry, 3, 3, 'issuer signature');
    bytes(sign1, 'COSE_Sign1');
    bytes(coseKey, 'COSE_Key');
    return toHex(bytes(key, 'signer key hash', 28));
  });
  const issuer: IssuerCommand = { ...command, signers };
  if (command.action === 'FORCED_TRANSFER') {
    const action = array(array(bodyItem, 5, 5, 'issuer body')[2], 5, 5, 'forced transfer');
    return { kind: 'forced-transfer', issuer, vaultId: command.vaultId, from: toHex(bytes(action[1], 'from', 28)),
      to: toHex(bytes(action[2], 'to', 28)), amount: uint(action[3], 'amount') };
  }
  return { kind: 'issuer', issuer, vaultId: command.vaultId,
    ...(command.account ? { to: command.account } : {}) };
}

// ------------------------------------------------------------------ entry point

/** Decodes one finalized message. Never throws: anything it cannot read is an unknown message with the reason. */
export function decodeMessage(message: ChainMessage, ctx: DecodeContext): DecodedTx {
  const base: DecodedTx = {
    key: `${message.height}:${message.index}`, messageId: message.messageId, height: message.height,
    index: message.index, topic: message.topic, sender: message.sender, senderSeq: message.senderSeq,
    size: message.size, bodyHex: message.bodyHex, kind: 'unknown',
  };
  if (message.malformed) return { ...base, error: `the node's message entry is malformed (${message.malformed})` };
  if (message.size > MAX_BODY_BYTES) return { ...base, error: `larger than ${MAX_BODY_BYTES} bytes` };
  try {
    const body = fromHex(message.bodyHex);
    if (message.topic === ctx.intentTopic) return { ...base, ...decodeIntent(body) };
    if (message.topic.startsWith('~l1/')) return { ...base, ...decodeObservation(body, ctx, message.topic) };
    if (message.topic === GOVERNANCE_TOPIC) return { ...base, ...decodeGovernance(body) };
    if (message.topic === (ctx.issuerTopic ?? ISSUER_TOPIC)) return { ...base, ...decodeIssuer(body) };
    if (message.topic === (ctx.kycTopic ?? KYC_TOPIC)) return { ...base, ...decodeKyc(body) };
    return { ...base, error: 'not a topic this ledger reads' };
  } catch (error) {
    return { ...base, kind: 'unknown', error: error instanceof Malformed || error instanceof Error ? error.message
      : 'undecodable' };
  }
}

/** Whether a decoded message names an account: as signer, recipient, beneficiary or session recipient. */
export function involves(tx: DecodedTx, accountId: string): boolean {
  return tx.from === accountId || tx.to === accountId || !!tx.session?.recipients.includes(accountId)
    || tx.issuer?.account === accountId || tx.governance?.accountId === accountId;
}

// ------------------------------------------------------------------ outcomes bound to the message

const ascii = new TextEncoder();
export const depositKeyHex = (depositId: string): string => toHex(ascii.encode('ap/deposit/')) + depositId;
export const issuerReceiptKeyHex = (vaultId: string, commandId: string): string =>
  toHex(ascii.encode('ap/issuer-receipt/')) + vaultId + commandId;

export interface IssuerReceiptValue {
  vaultId: string;
  commandId: string;
  action: string;
  /** The command's reason hash, for the actions that carry one. */
  reasonHash: string | null;
  outcome: 'ACCEPTED' | 'REJECTED';
  reason: string;
  height: number;
}

/** IssuerReceiptV1 [1, vault_id, command_id, action, reason_hash / h'', outcome, reason, height] from its value. */
export function decodeIssuerReceiptValue(valueHex: string): IssuerReceiptValue {
  const items = array(readBounded(fromHex(valueHex)), 8, 8, 'the issuer receipt is malformed');
  if (uint(items[0], 'issuer receipt version') !== 1n) fail('unknown issuer receipt version');
  const reasonHash = bytes(items[4], 'issuer receipt reason hash');
  if (reasonHash.length !== 0 && reasonHash.length !== 32) fail('issuer receipt reason hash');
  const outcome = small(items[5], 'issuer receipt outcome');
  if (outcome > 1) fail('issuer receipt outcome');
  return {
    vaultId: toHex(bytes(items[1], 'issuer receipt vault', 32)),
    commandId: toHex(bytes(items[2], 'issuer receipt command', 32)),
    action: ISSUER_ACTIONS[small(items[3], 'issuer receipt action')] ?? fail('issuer receipt action'),
    reasonHash: reasonHash.length ? toHex(reasonHash) : null,
    outcome: outcome === 0 ? 'ACCEPTED' : 'REJECTED',
    reason: text(items[6], 'issuer receipt reason'),
    height: small(items[7], 'issuer receipt height'),
  };
}

export interface ForcedTransferValue {
  vaultId: string;
  commandId: string;
  from: string;
  to: string;
  amount: bigint;
  reasonHash: string;
  height: number;
}

/** ForcedTransferRecordV1 [1, vault_id, command_id, from, to, amount, reason_hash, height] from its state value. */
export function decodeForcedTransferValue(valueHex: string): ForcedTransferValue {
  const items = array(readBounded(fromHex(valueHex)), 8, 8, 'the forced transfer record is malformed');
  if (uint(items[0], 'forced transfer version') !== 1n) fail('unknown forced transfer version');
  return {
    vaultId: toHex(bytes(items[1], 'vault id', 32)), commandId: toHex(bytes(items[2], 'command id', 32)),
    from: toHex(bytes(items[3], 'from', 28)), to: toHex(bytes(items[4], 'to', 28)), amount: uint(items[5], 'amount'),
    reasonHash: toHex(bytes(items[6], 'reason hash', 32)), height: small(items[7], 'height'),
  };
}

export interface DepositValue {
  depositId: string;
  vaultId: string;
  txId: string;
  outputIndex: number;
  slot: number;
  shape: string;
  status: string;
  reason: string;
  beneficiary: string;
  registeredQuantity: bigint;
  lovelace: bigint;
  creditedAmount: bigint;
  creditedLovelace: bigint;
  height: number;
}

/** DepositRecordV1 [1, deposit_id, vault_id, tx_id, index, slot, height, shape, status, reason, …, credited_amount,
 *  credited_lovelace] from its state value. */
export function decodeDepositValue(valueHex: string): DepositValue {
  const items = array(readBounded(fromHex(valueHex)), 17, 17, 'the deposit record is malformed');
  if (uint(items[0], 'deposit record version') !== 1n) fail('unknown deposit record version');
  const status = small(items[8], 'deposit status');
  const reason = small(items[9], 'deposit reason');
  if (status >= DEPOSIT_STATUSES.length || reason >= DEPOSIT_REASONS.length) fail('unknown deposit status');
  return {
    depositId: toHex(bytes(items[1], 'deposit id', 32)),
    vaultId: toHex(bytes(items[2], 'vault id', 32)),
    txId: toHex(bytes(items[3], 'tx id', 32)),
    outputIndex: small(items[4], 'output index'),
    slot: small(items[5], 'slot'),
    shape: VAULT_OUTPUT_SHAPES[small(items[7], 'shape')] ?? fail('unknown output shape'),
    status: DEPOSIT_STATUSES[status],
    reason: DEPOSIT_REASONS[reason],
    beneficiary: toHex(bytes(items[10], 'beneficiary')),
    registeredQuantity: uint(items[11], 'registered quantity'),
    lovelace: uint(items[12], 'lovelace'),
    creditedAmount: uint(items[15], 'credited amount'),
    creditedLovelace: uint(items[16], 'credited lovelace'),
    height: small(items[6], 'deposit height'),
  };
}

export type OutcomeState = 'accepted' | 'rejected' | 'credited' | 'uncredited' | 'none' | 'pending' | 'inconsistent'
  /** ADR-059 D14: the historical outcome is not indexed on this node (never "not executed"). */
  | 'unknown'
  /** ADR-059 D14: this message repeats an intent decided in an earlier block; it changed nothing. */
  | 'replayed';

export interface Outcome {
  state: OutcomeState;
  /** The ledger's code (a rejection or deposit reason), when there is one. */
  code?: string;
  /** A readable explanation. */
  text: string;
  /** The state fact a Verify check proves: the record's key and value at the view's height and root. */
  fact?: Fact;
  /** NOT_INDEXED: whether the intent's single-use (replay-window) marker is in state (it was decided). */
  used?: boolean;
  /** An intent's receipt (ADR-059 D14): an outcome record whose proof verified in this browser. */
  receipt?: { intentId: string; source: string; view: ReceiptView; check: VerifiedCheck };
}

interface RecordView {
  committed: { height: number; stateRoot: string };
  found: boolean;
  proof: { keyHex: string; valueHex: string | null };
}

function factOfView(view: RecordView): Fact {
  return { keyHex: view.proof.keyHex, valueHex: view.proof.valueHex, height: view.committed.height,
    stateRoot: view.committed.stateRoot };
}

function wellFormed(view: unknown): view is RecordView {
  const v = view as RecordView | undefined;
  return !!v && typeof v === 'object' && typeof v.found === 'boolean' && !!v.committed && !!v.proof
    && Number.isSafeInteger(v.committed.height) && typeof v.committed.stateRoot === 'string'
    && typeof v.proof.keyHex === 'string' && (v.proof.valueHex === null || typeof v.proof.valueHex === 'string');
}

/**
 * The outcome of an intent from its receipts route answer (ADR-059 D14, r28). The answer must be for this intent, and
 * a found receipt counts only once its outcome proof verifies here, for this chain's receipt {@code source} and this
 * intent id, under the root the answer names; the outcome is read from the verified ReceiptV1 body, whose inner
 * intent id must be this one. A JSON outcome that disagrees with the verified body is reported as inconsistent.
 * NOT_INDEXED is not an authenticated absence, and says so.
 */
export function receiptOutcome(intentId: string, txHeight: number, raw: unknown, source: string): Outcome {
  const view = raw as ReceiptView | undefined;
  if (!view || typeof view !== 'object' || typeof view.found !== 'boolean' || !view.committed
    || !Number.isSafeInteger(view.committed.height)) {
    return { state: 'inconsistent', text: 'The node returned a malformed receipt answer.' };
  }
  if (view.intentId !== intentId) return { state: 'inconsistent', text: 'The node returned the receipt of another intent.' };
  if (!view.found) {
    if (view.status !== undefined && view.status !== 'NOT_INDEXED') {
      return { state: 'inconsistent', text: `The receipt answer says not found with status ${String(view.status)}.` };
    }
    return view.committed.height < txHeight
      ? { state: 'pending', text: `The node's view (height ${view.committed.height}) is behind this block.` }
      : { state: 'unknown', code: 'NOT_INDEXED', text: notIndexedText(view), used: view.used };
  }
  const check = checkReceipt(intentId, source, view);
  if (!check.ok) return { state: 'inconsistent', text: `The receipt does not verify: ${check.text}.` };
  const receipt = { intentId, source, view, check };
  // E14: the receipt binds to the message's block. A receipt of an earlier block is the intent's first decision:
  // this copy was a replay and changed nothing. A later one cannot be this message's.
  const decided = check.receipt.height;
  if (decided < BigInt(txHeight)) {
    return { state: 'replayed', code: 'REPLAY', text: `A replay: this intent was already decided at height ${decided}`
      + ` (${check.receipt.outcome === 'ACCEPTED' ? 'accepted' : `rejected, ${check.receipt.reason}`}); this copy`
      + ' changed nothing.', receipt };
  }
  if (decided > BigInt(txHeight)) {
    return { state: 'inconsistent', text: `The receipt was decided at height ${decided}, after this message's block`
      + ` ${txHeight}.` };
  }
  if (check.receipt.outcome === 'ACCEPTED') {
    return { state: 'accepted', text: `Accepted at height ${check.receipt.height}.`, receipt };
  }
  return { state: 'rejected', code: check.receipt.reason, text: describeCode(check.receipt.reason)
    ?? 'The ledger rejected it.', receipt };
}

/**
 * The outcome of an issuer command from its issuer receipt view (ADR-066 D3), bound the same way: the view must be
 * for this command's receipt key, and the outcome is read from the proven record value. No receipt means the command
 * did not authenticate (below the threshold, expired, a vault without controls) or was a replay: it wrote nothing.
 */
export function issuerReceiptOutcome(vaultId: string, commandId: string, txHeight: number, raw: unknown): Outcome {
  if (!wellFormed(raw)) return { state: 'inconsistent', text: 'The node returned a malformed issuer receipt view.' };
  const view = raw as RecordView & { receipt?: { outcome?: unknown; reason?: unknown } };
  if (view.proof.keyHex !== issuerReceiptKeyHex(vaultId, commandId)) {
    return { state: 'inconsistent', text: 'The node returned the receipt of another issuer command.' };
  }
  const fact = factOfView(view);
  if (!view.found || view.proof.valueHex === null) {
    if (view.found) return { state: 'inconsistent', text: 'The issuer receipt view has no record value.', fact };
    return view.committed.height < txHeight
      ? { state: 'pending', text: `The node's view (height ${view.committed.height}) is behind this block.` }
      : { state: 'none', text: 'No receipt: the command did not authenticate (too few valid signatures, expired, '
        + 'or a vault without controls) or was a replay, so it changed nothing.', fact };
  }
  let value: IssuerReceiptValue;
  try {
    value = decodeIssuerReceiptValue(view.proof.valueHex);
  } catch (error) {
    return { state: 'inconsistent', text: `The issuer receipt does not decode: ${(error as Error).message}.`, fact };
  }
  if (value.vaultId !== vaultId || value.commandId !== commandId) {
    return { state: 'inconsistent', text: 'The issuer receipt names another command.', fact };
  }
  if (view.receipt && (view.receipt.outcome !== value.outcome || (view.receipt.reason ?? '') !== value.reason)) {
    return { state: 'inconsistent', text: 'The issuer receipt view disagrees with its own record value.', fact };
  }
  // One receipt per (vault, command id): it is the command's result. A second copy of the command (a replay, or the
  // same message submitted twice) wrote nothing and shares it.
  if (value.outcome === 'ACCEPTED') {
    return { state: 'accepted', text: `The command was applied at height ${value.height}; a second copy of it `
      + 'changes nothing.', fact };
  }
  return { state: 'rejected', code: value.reason, text: describeCode(value.reason) ?? 'The ledger refused it.', fact };
}

/** The outcome of an observed deposit from its record view, bound to the claim's deposit id the same way. */
export function depositOutcome(depositId: string, txHeight: number, raw: unknown): Outcome {
  if (!wellFormed(raw)) return { state: 'inconsistent', text: 'The node returned a malformed deposit view.' };
  const view = raw as RecordView & { deposit?: { status?: unknown; reason?: unknown } };
  if (view.proof.keyHex !== depositKeyHex(depositId)) {
    return { state: 'inconsistent', text: 'The node returned the record of another deposit.' };
  }
  const fact = factOfView(view);
  if (!view.found || view.proof.valueHex === null) {
    if (view.found) return { state: 'inconsistent', text: 'The deposit view has no record value.', fact };
    return view.committed.height < txHeight
      ? { state: 'pending', text: `The node's view (height ${view.committed.height}) is behind this block.` }
      : { state: 'none', text: 'No deposit record.', fact };
  }
  let value: DepositValue;
  try {
    value = decodeDepositValue(view.proof.valueHex);
  } catch (error) {
    return { state: 'inconsistent', text: `The deposit record does not decode: ${(error as Error).message}.`, fact };
  }
  if (value.depositId !== depositId) return { state: 'inconsistent', text: 'The deposit record names another deposit.', fact };
  if (view.deposit && view.deposit.status !== value.status) {
    return { state: 'inconsistent', text: 'The deposit view disagrees with its own record value.', fact };
  }
  if (value.status === 'CREDITED') return { state: 'credited', text: `Credited at height ${value.height}.`, fact };
  return { state: 'uncredited', code: value.reason === 'NONE' ? value.status : value.reason,
    text: describeCode(value.reason) ?? `The deposit is ${value.status.toLowerCase()}.`, fact };
}
