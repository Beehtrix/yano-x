/**
 * ADR-066 D6a KYC attestations, byte for byte as KycAttestationV1 encodes them (pinned by the shared vectors):
 *
 *   Body             = [domain_id(32), account(28), verifier(28), seq, issued_at_ms, expires_at_ms, claims_hash(32)]
 *   KycAttestationV1 = [domain_id, account, verifier, seq, issued_at_ms, expires_at_ms, claims_hash,
 *                       cose_sign1, cose_key]                     (the body's seven elements, then the signature)
 *
 * The verifier signs the body with CIP-30 signData; {@code verifier} is its key hash. {@code expires_at_ms = 0} is a
 * revocation. {@code claims_hash} commits to the verifier's own record of the check: the ledger stores only these
 * fields, never personal data (I65). The record is hashed here and never leaves the browser.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { concat, encode, head, readAll } from './cbor';
import { fromHex, toHex } from './hex';

export const KYC_TOPIC = 'asset-payments.kyc';
const MAX_LONG = (1n << 63n) - 1n;
export const MAX_PART_BYTES = 4_096;

export interface Attestation {
  domainId: string;
  account: string;
  verifier: string;
  seq: bigint;
  issuedAtMs: bigint;
  expiresAtMs: bigint;
  claimsHash: string;
}

function long(value: bigint, what: string): bigint {
  if (value < 0n || value > MAX_LONG) throw new Error(`${what} is 0 to 2^63-1`);
  return value;
}

export function encodeAttestationBody(body: Attestation): Uint8Array {
  return encode([fromHex(body.domainId, 32), fromHex(body.account, 28), fromHex(body.verifier, 28),
    long(body.seq, 'seq'), long(body.issuedAtMs, 'issuedAtMs'), long(body.expiresAtMs, 'expiresAtMs'),
    fromHex(body.claimsHash, 32)]);
}

export function decodeAttestationBody(bytes: Uint8Array): Attestation {
  const item = readAll(bytes);
  if (item.kind !== 'array' || item.items.length !== 7) throw new Error('an attestation body is a 7-element array');
  const [domain, account, verifier, seq, issued, expires, claims] = item.items;
  const b = (value: typeof domain, length: number, what: string) => {
    if (value.kind !== 'bytes' || value.value.length !== length) throw new Error(what);
    return toHex(value.value);
  };
  const u = (value: typeof domain, what: string) => {
    if (value.kind !== 'uint') throw new Error(what);
    return long(value.value, what);
  };
  const body = { domainId: b(domain, 32, 'domain id'), account: b(account, 28, 'account'),
    verifier: b(verifier, 28, 'verifier'), seq: u(seq, 'seq'), issuedAtMs: u(issued, 'issuedAtMs'),
    expiresAtMs: u(expires, 'expiresAtMs'), claimsHash: b(claims, 32, 'claims hash') };
  if (toHex(encodeAttestationBody(body)) !== toHex(bytes)) throw new Error('the body is not in canonical form');
  return body;
}

/** The message: the body's seven elements spliced in unchanged, then the COSE_Sign1 and COSE_Key. */
export function encodeAttestation(bodyBytes: Uint8Array, coseSign1: Uint8Array, coseKey: Uint8Array): Uint8Array {
  decodeAttestationBody(bodyBytes);
  for (const part of [coseSign1, coseKey]) {
    if (part.length < 1 || part.length > MAX_PART_BYTES) throw new Error(`COSE parts are 1-${MAX_PART_BYTES} bytes`);
  }
  // A 7-element array head is the single byte 0x87.
  return concat(head(4, 9n), bodyBytes.slice(1), encode(coseSign1), encode(coseKey));
}

/** The claims hash of the verifier's own record (free text or a file's bytes): blake2b-256, computed locally. */
export function claimsHash(record: Uint8Array | string): string {
  const bytes = typeof record === 'string' ? new TextEncoder().encode(record) : record;
  return toHex(blake2b(bytes, { dkLen: 32 }));
}

/** A stored entry, ap/kyc/<account>/<verifier>: [1, account, verifier, seq, issued_at_ms, expires_at_ms, claims_hash]. */
export interface StoredEntry {
  account: string;
  verifier: string;
  seq: bigint;
  issuedAtMs: bigint;
  expiresAtMs: bigint;
  claimsHash: string;
}

/** Decodes a stored entry from its proven state value (KycAttestationV1.EntryV1), seq as bigint. */
export function decodeStoredEntry(valueHex: string): StoredEntry {
  const item = readAll(fromHex(valueHex));
  if (item.kind !== 'array' || item.items.length !== 7) throw new Error('a KYC entry is a 7-element array');
  const [version, account, verifier, seq, issued, expires, claims] = item.items;
  if (version.kind !== 'uint' || version.value !== 1n) throw new Error('unknown KYC entry version');
  const b = (value: typeof account, length: number) => {
    if (value.kind !== 'bytes' || value.value.length !== length) throw new Error('malformed KYC entry');
    return toHex(value.value);
  };
  const u = (value: typeof account) => {
    if (value.kind !== 'uint') throw new Error('malformed KYC entry');
    return value.value;
  };
  return { account: b(account, 28), verifier: b(verifier, 28), seq: u(seq), issuedAtMs: u(issued),
    expiresAtMs: u(expires), claimsHash: b(claims, 32) };
}

/** What the stored entry says about a submitted statement (W1): recorded as signed, superseded, or not yet there. */
export type Confirmation =
  | { state: 'recorded' }
  | { state: 'superseded'; seq: bigint; text: string }
  | { state: 'waiting'; storedSeq: bigint | null };

export function confirmation(statement: Attestation, stored: StoredEntry | null): Confirmation {
  if (!stored || stored.seq < statement.seq) return { state: 'waiting', storedSeq: stored?.seq ?? null };
  if (stored.seq === statement.seq && stored.issuedAtMs === statement.issuedAtMs
    && stored.expiresAtMs === statement.expiresAtMs && stored.claimsHash === statement.claimsHash
    && stored.account === statement.account && stored.verifier === statement.verifier) {
    return { state: 'recorded' };
  }
  return { state: 'superseded', seq: stored.seq, text: stored.seq > statement.seq
    ? `Superseded: a later statement (seq ${stored.seq}) is stored for this pair.`
    : `A different statement with seq ${stored.seq} is stored for this pair; this one was not recorded.` };
}

/** ap/kyc/<account>/<verifier>: the state key of a pair's entry (AssetPaymentsContract.kycKey). */
export function kycKeyHex(account: string, verifier: string): string {
  const ascii = (text: string) => toHex(new TextEncoder().encode(text));
  return `${ascii('ap/kyc/')}${account}${ascii('/')}${verifier}`;
}
