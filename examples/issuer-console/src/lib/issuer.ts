/**
 * ADR-066 D3 issuer commands, byte for byte as the Java contracts encode them (IssuerCommandV1, AssetControlsV1), and
 * tested against vectors those contracts produced (src/test/issuer-vectors-v1.json):
 *
 *   IssuerCommandV1 = [body : IssuerBodyV1, [+ [key_hash(28), cose_sign1, cose_key]]]
 *   IssuerBodyV1    = [domain_id(32), vault_id(32), action, command_id(32), not_after_ms]
 *   action = [0, account(28), reason_hash(32)]                 FreezeAccount    (freezer or admin)
 *          / [1, account(28)]                                  UnfreezeAccount  (freezer or admin)
 *          / [2, from(28), to(28), amount, reason_hash(32)]    ForcedTransfer   (forcedTransfer or admin)
 *          / [3, new_admin : Authority]                        RotateAdmin      (current admin AND new admin)
 *          / [4, role : 0..3, holder : Authority / []]         SetRole          (admin)
 *          / [5, paused : 0 / 1, reason_hash(32)]              PauseTransfers   (pauser or admin)
 *          / [6, policy : KycPolicyV1]                         SetKycPolicy     (kycManager or admin; M1b)
 *   Authority = [threshold, [+ key_hash(28)]]                  M-of-N, 1 <= M <= N <= 8, keys ascending
 *
 * The strict contract CBOR subset has no null and no booleans: an absent holder is [] and a flag is 0 or 1. Each
 * signer signs the exact body bytes with CIP-30 signData (CIP-8 COSE_Sign1); {@code domain_id} is the chain's
 * GatewayDomain id (payments/info {@code domainId}), which binds the network, chain, genesis and application.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { concat, encode, head, readAll, type CborValue, type Item } from './cbor';
import { fromHex, randomBytes, toHex } from './hex';

export const ISSUER_TOPIC = 'asset-payments.issuer';
export const MAX_KEYS = 8;
/** 2 x 8: the current and the new admin both sign a RotateAdmin. */
export const MAX_SIGNATURES = 16;
/** IssuerCommandV1.MAX_PART_BYTES: each COSE part. */
export const MAX_PART_BYTES = 4_096;
/** AssetCbor.MAX_WIRE_BYTES: a whole message. */
export const MAX_MESSAGE_BYTES = 65_536;
const MAX_U64 = (1n << 64n) - 1n;
/** The contracts read notAfterMs as a Java long (AssetCbor.uintLong): 2^63 and above do not decode. */
export const MAX_NOT_AFTER = (1n << 63n) - 1n;

export const ACTION_TYPES = ['FREEZE_ACCOUNT', 'UNFREEZE_ACCOUNT', 'FORCED_TRANSFER', 'ROTATE_ADMIN', 'SET_ROLE',
  'PAUSE_TRANSFERS', 'SET_KYC_POLICY'] as const;
export type ActionType = (typeof ACTION_TYPES)[number];

export const ROLES = ['FREEZER', 'FORCED_TRANSFER', 'PAUSER', 'KYC_MANAGER'] as const;
export type Role = (typeof ROLES)[number];

/** The roles' names in the domain API's controls view. */
export const ROLE_KEYS: Record<Role, 'freezer' | 'forcedTransfer' | 'pauser' | 'kycManager'> = {
  FREEZER: 'freezer', FORCED_TRANSFER: 'forcedTransfer', PAUSER: 'pauser', KYC_MANAGER: 'kycManager',
};

/** The power bit each action needs (ADR-066 D2); RotateAdmin needs any power. */
export const ACTION_POWER: Record<ActionType, string | null> = {
  FREEZE_ACCOUNT: 'FREEZE', UNFREEZE_ACCOUNT: 'FREEZE', FORCED_TRANSFER: 'FORCED_TRANSFER', ROTATE_ADMIN: null,
  SET_ROLE: null, PAUSE_TRANSFERS: 'PAUSE', SET_KYC_POLICY: 'KYC',
};

export const ROLE_POWER: Record<Role, string> = {
  FREEZER: 'FREEZE', FORCED_TRANSFER: 'FORCED_TRANSFER', PAUSER: 'PAUSE', KYC_MANAGER: 'KYC',
};

/** The role whose holder (or the admin) authorizes the action; null for RotateAdmin and SetRole (admin only). */
export const ACTION_ROLE: Record<ActionType, Role | null> = {
  FREEZE_ACCOUNT: 'FREEZER', UNFREEZE_ACCOUNT: 'FREEZER', FORCED_TRANSFER: 'FORCED_TRANSFER', ROTATE_ADMIN: null,
  SET_ROLE: null, PAUSE_TRANSFERS: 'PAUSER', SET_KYC_POLICY: 'KYC_MANAGER',
};

/** An M-of-N set of key hashes, in canonical (ascending) key order. */
export interface Authority {
  threshold: number;
  keys: string[];
}

export interface KycPolicy {
  requireSender: boolean;
  requireReceiver: boolean;
  verifiers: string[];
}

export type IssuerAction =
  | { type: 'FREEZE_ACCOUNT'; account: string; reasonHash: string }
  | { type: 'UNFREEZE_ACCOUNT'; account: string }
  | { type: 'FORCED_TRANSFER'; from: string; to: string; amount: bigint; reasonHash: string }
  | { type: 'ROTATE_ADMIN'; newAdmin: Authority }
  | { type: 'SET_ROLE'; role: Role; holder: Authority | null }
  | { type: 'PAUSE_TRANSFERS'; paused: boolean; reasonHash: string }
  | { type: 'SET_KYC_POLICY'; policy: KycPolicy };

export interface IssuerBody {
  domainId: string;
  vaultId: string;
  action: IssuerAction;
  commandId: string;
  notAfterMs: bigint;
}

export interface IssuerSignature {
  keyHash: string;
  coseSign1Hex: string;
  coseKeyHex: string;
}

// ------------------------------------------------------------------ helpers

function hex28(value: string, what: string): string {
  const clean = value.trim().toLowerCase();
  if (!/^[0-9a-f]{56}$/.test(clean)) throw new Error(`${what} is 28 bytes of hex`);
  return clean;
}

function hex32(value: string, what: string): string {
  const clean = value.trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(clean)) throw new Error(`${what} is 32 bytes of hex`);
  return clean;
}

/**
 * An authority in canonical form: 1 <= M <= N <= 8 distinct key hashes, sorted ascending (byte order, which is the
 * order of their lowercase hex), as AssetControlsV1.Authority keeps them.
 */
export function authority(threshold: number, keys: string[]): Authority {
  const clean = keys.map((key) => hex28(key, 'a key hash'));
  if (new Set(clean).size !== clean.length) throw new Error('a key appears once in an authority');
  if (clean.length < 1 || clean.length > MAX_KEYS) throw new Error(`an authority has 1 to ${MAX_KEYS} keys`);
  if (!Number.isInteger(threshold) || threshold < 1 || threshold > clean.length) {
    throw new Error(`the threshold is 1 to ${clean.length} (the number of keys)`);
  }
  return { threshold, keys: [...clean].sort() };
}

/** "2-of-3". */
export function mOfN(value: Authority): string {
  return `${value.threshold}-of-${value.keys.length}`;
}

/** The reason hash a command commits to: blake2b-256 of the reason's UTF-8 bytes. Only the hash goes on the ledger. */
export function reasonHash(text: string): string {
  return toHex(blake2b(new TextEncoder().encode(text), { dkLen: 32 }));
}

/** A fresh single-use command id (32 random bytes). */
export function newCommandId(): string {
  return toHex(randomBytes(32));
}

// ------------------------------------------------------------------ encoding

function authorityValue(value: Authority): CborValue {
  const canonical = authority(value.threshold, value.keys);
  return [canonical.threshold, canonical.keys.map((key) => fromHex(key, 28))];
}

function actionValue(action: IssuerAction): CborValue {
  switch (action.type) {
    case 'FREEZE_ACCOUNT':
      return [0, fromHex(hex28(action.account, 'account'), 28), fromHex(hex32(action.reasonHash, 'reason hash'))];
    case 'UNFREEZE_ACCOUNT':
      return [1, fromHex(hex28(action.account, 'account'), 28)];
    case 'FORCED_TRANSFER':
      // As the contracts: any u64 encodes and decodes; the ledger refuses a zero amount (BAD_AMOUNT).
      if (action.amount < 0n || action.amount > MAX_U64) throw new Error('the amount is 0 to 2^64-1 base units');
      return [2, fromHex(hex28(action.from, 'from'), 28), fromHex(hex28(action.to, 'to'), 28), action.amount,
        fromHex(hex32(action.reasonHash, 'reason hash'))];
    case 'ROTATE_ADMIN':
      return [3, authorityValue(action.newAdmin)];
    case 'SET_ROLE':
      return [4, ROLES.indexOf(action.role), action.holder ? authorityValue(action.holder) : []];
    case 'PAUSE_TRANSFERS':
      return [5, action.paused ? 1 : 0, fromHex(hex32(action.reasonHash, 'reason hash'))];
    case 'SET_KYC_POLICY': {
      const verifiers = action.policy.verifiers.map((key) => hex28(key, 'a verifier key')).sort();
      if (verifiers.length > MAX_KEYS) throw new Error(`a KYC policy trusts at most ${MAX_KEYS} verifiers`);
      if (new Set(verifiers).size !== verifiers.length) throw new Error('a verifier appears once in a KYC policy');
      return [6, [action.policy.requireSender ? 1 : 0, action.policy.requireReceiver ? 1 : 0,
        verifiers.map((key) => fromHex(key, 28))]];
    }
  }
}

/** The canonical IssuerBodyV1 bytes every signer signs. */
export function encodeBody(body: IssuerBody): Uint8Array {
  if (body.notAfterMs < 0n || body.notAfterMs > MAX_NOT_AFTER) throw new Error('notAfterMs is out of range');
  return encode([fromHex(hex32(body.domainId, 'domain id')), fromHex(hex32(body.vaultId, 'vault id')),
    actionValue(body.action), fromHex(hex32(body.commandId, 'command id')), body.notAfterMs]);
}

/**
 * The IssuerCommandV1 message: the body bytes spliced in as the first element, unchanged, then one entry per signer.
 * A key signs at most once.
 */
export function encodeCommand(bodyBytes: Uint8Array, signatures: IssuerSignature[]): Uint8Array {
  checkSignatureList(signatures.map((entry) => ({ keyHash: hex28(entry.keyHash, 'key hash'),
    coseSign1: fromHex(entry.coseSign1Hex), coseKey: fromHex(entry.coseKeyHex) })));
  decodeBody(bodyBytes);
  const list = encode(signatures.map((entry) => [fromHex(hex28(entry.keyHash, 'key hash'), 28),
    fromHex(entry.coseSign1Hex), fromHex(entry.coseKeyHex)]));
  const message = concat(head(4, 2n), bodyBytes, list);
  if (message.length > MAX_MESSAGE_BYTES) throw new Error(`an issuer command is at most ${MAX_MESSAGE_BYTES} bytes`);
  return message;
}

/**
 * IssuerCommandV1's envelope limits, both ways: 1 to 16 signatures, each key (normalised lower-case hex) once, each
 * COSE part 1 to 4,096 bytes (IssuerCommandV1.MAX_PART_BYTES). The whole message is at most 65,536 bytes
 * (AssetCbor.MAX_WIRE_BYTES).
 */
function checkSignatureList(entries: { keyHash: string; coseSign1: Uint8Array; coseKey: Uint8Array }[]): void {
  if (entries.length < 1 || entries.length > MAX_SIGNATURES) {
    throw new Malformed(`an issuer command carries 1 to ${MAX_SIGNATURES} signatures`);
  }
  if (new Set(entries.map((entry) => entry.keyHash.toLowerCase())).size !== entries.length) {
    throw new Malformed('a key signs an issuer command at most once');
  }
  for (const entry of entries) {
    for (const part of [entry.coseSign1, entry.coseKey]) {
      if (part.length < 1 || part.length > MAX_PART_BYTES) {
        throw new Malformed(`COSE parts are 1-${MAX_PART_BYTES} bytes`);
      }
    }
  }
}

/** The JSON form the domain API's issuer-commands/encode route parses (ControlsJson.parseAction). */
export function actionJson(action: IssuerAction): Record<string, unknown> {
  switch (action.type) {
    case 'FORCED_TRANSFER':
      return { ...action, amount: action.amount.toString() };
    case 'SET_ROLE':
      return { type: action.type, role: action.role, holder: action.holder };
    default:
      return { ...action };
  }
}

// ------------------------------------------------------------------ strict decoding

class Malformed extends Error {}

function fail(what: string): never {
  throw new Malformed(what);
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
  if (value > 1_000n) fail(what);
  return Number(value);
}

function bytes(item: Item | undefined, length: number, what: string): string {
  if (!item || item.kind !== 'bytes' || item.value.length !== length) fail(what);
  return toHex(item.value);
}

function flag(item: Item | undefined, what: string): boolean {
  const value = small(item, what);
  if (value > 1) fail(what);
  return value === 1;
}

function authorityOf(item: Item | undefined, what: string): Authority {
  const [threshold, keys] = array(item, 2, 2, what);
  const list = array(keys, 1, MAX_KEYS, what).map((key) => bytes(key, 28, `${what} key`));
  const value = authority(small(threshold, what), list);
  if (value.keys.join() !== list.join()) fail(`${what} keys are not in canonical order`);
  return value;
}

function actionOf(item: Item): IssuerAction {
  const fields = array(item, 2, 5, 'issuer action');
  const code = small(fields[0], 'issuer action');
  const arity = [3, 2, 5, 2, 3, 3, 2][code];
  if (arity === undefined) fail('unknown issuer action');
  if (fields.length !== arity) fail(`${ACTION_TYPES[code]} takes ${arity - 1} fields`);
  switch (code) {
    case 0: return { type: 'FREEZE_ACCOUNT', account: bytes(fields[1], 28, 'account'),
      reasonHash: bytes(fields[2], 32, 'reason hash') };
    case 1: return { type: 'UNFREEZE_ACCOUNT', account: bytes(fields[1], 28, 'account') };
    case 2: {
      const amount = uint(fields[3], 'amount');
      return { type: 'FORCED_TRANSFER', from: bytes(fields[1], 28, 'from'), to: bytes(fields[2], 28, 'to'), amount,
        reasonHash: bytes(fields[4], 32, 'reason hash') };
    }
    case 3: return { type: 'ROTATE_ADMIN', newAdmin: authorityOf(fields[1], 'new admin') };
    case 4: {
      const role = ROLES[small(fields[1], 'role')] ?? fail('unknown role');
      const holder = fields[2]?.kind === 'array' && fields[2].items.length === 0 ? null
        : authorityOf(fields[2], 'role holder');
      return { type: 'SET_ROLE', role, holder };
    }
    case 5: return { type: 'PAUSE_TRANSFERS', paused: flag(fields[1], 'paused'),
      reasonHash: bytes(fields[2], 32, 'reason hash') };
    default: {
      const [sender, receiver, verifiers] = array(fields[1], 3, 3, 'KYC policy');
      const keys = array(verifiers, 0, MAX_KEYS, 'verifiers').map((key) => bytes(key, 28, 'verifier'));
      for (let i = 1; i < keys.length; i++) if (keys[i - 1] >= keys[i]) fail('verifiers are strictly ascending');
      return { type: 'SET_KYC_POLICY', policy: { requireSender: flag(sender, 'requireSender'),
        requireReceiver: flag(receiver, 'requireReceiver'), verifiers: keys } };
    }
  }
}

/**
 * Decodes IssuerBodyV1 bytes strictly: the exact arity of every element, and re-encoding must give back the same
 * bytes, so what is displayed is exactly what is signed.
 */
export function decodeBody(bodyBytes: Uint8Array): IssuerBody {
  let item: Item;
  try {
    item = readAll(bodyBytes);
  } catch (error) {
    throw new Malformed(`the body is not CBOR (${error instanceof Error ? error.message : 'unreadable'})`);
  }
  const [domain, vault, action, command, notAfter] = array(item, 5, 5, 'the issuer body is not a 5-element array');
  const body: IssuerBody = { domainId: bytes(domain, 32, 'domain id'), vaultId: bytes(vault, 32, 'vault id'),
    action: actionOf(action), commandId: bytes(command, 32, 'command id'), notAfterMs: uint(notAfter, 'notAfterMs') };
  if (body.notAfterMs > MAX_NOT_AFTER) fail('notAfterMs is above 2^63-1');
  if (toHex(encodeBody(body)) !== toHex(bodyBytes)) fail('the body is not in canonical form');
  return body;
}

/** Decodes an assembled IssuerCommandV1: the body and each signer's entry. */
export function decodeCommand(message: Uint8Array): { body: IssuerBody; bodyHex: string; signatures: IssuerSignature[] } {
  if (message.length > MAX_MESSAGE_BYTES) fail(`an issuer command is at most ${MAX_MESSAGE_BYTES} bytes`);
  const item = readAll(message);
  const [, signatures] = array(item, 2, 2, 'not an issuer command');
  // The body's own bytes: the message minus its 1-byte array head and the signature list.
  const list = encode(array(signatures, 1, MAX_SIGNATURES, 'issuer signatures').map((entry) => {
    const [key, sign1, coseKey] = array(entry, 3, 3, 'issuer signature');
    if (sign1.kind !== 'bytes' || coseKey.kind !== 'bytes') fail('issuer signature');
    return [fromHex(bytes(key, 28, 'signer key hash')), sign1.value, coseKey.value];
  }));
  checkSignatureList((signatures as Extract<Item, { kind: 'array' }>).items.map((entry) => {
    const [key, sign1, coseKey] = (entry as Extract<Item, { kind: 'array' }>).items;
    return { keyHash: toHex((key as Extract<Item, { kind: 'bytes' }>).value),
      coseSign1: (sign1 as Extract<Item, { kind: 'bytes' }>).value, coseKey: (coseKey as Extract<Item, { kind: 'bytes' }>).value };
  }));
  const bodyBytes = message.slice(1, message.length - list.length);
  if (message[0] !== 0x82 || toHex(message.slice(message.length - list.length)) !== toHex(list)) {
    fail('the command is not in canonical form');
  }
  return {
    body: decodeBody(bodyBytes), bodyHex: toHex(bodyBytes),
    signatures: (signatures as Extract<Item, { kind: 'array' }>).items.map((entry) => {
      const [key, sign1, coseKey] = (entry as Extract<Item, { kind: 'array' }>).items;
      return { keyHash: toHex((key as Extract<Item, { kind: 'bytes' }>).value),
        coseSign1Hex: toHex((sign1 as Extract<Item, { kind: 'bytes' }>).value),
        coseKeyHex: toHex((coseKey as Extract<Item, { kind: 'bytes' }>).value) };
    }),
  };
}

// ------------------------------------------------------------------ display

export const ACTION_TITLES: Record<ActionType, string> = {
  FREEZE_ACCOUNT: 'Freeze account', UNFREEZE_ACCOUNT: 'Unfreeze account', FORCED_TRANSFER: 'Forced transfer',
  ROTATE_ADMIN: 'Rotate admin', SET_ROLE: 'Set role', PAUSE_TRANSFERS: 'Pause or resume transfers',
  SET_KYC_POLICY: 'Set KYC policy',
};

export function actionTitle(action: IssuerAction): string {
  if (action.type === 'PAUSE_TRANSFERS') return action.paused ? 'Pause transfers' : 'Resume transfers';
  return ACTION_TITLES[action.type];
}
