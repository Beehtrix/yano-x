/**
 * CIP-8 / CIP-30 signData results: a COSE_Sign1 and a COSE_Key. The console checks each signature before it is
 * collected or counted, with the acceptance profile of the ledger's CoseSign1Verifier (ADR-059 D13 §1):
 *
 *   - each part is 1 to 4,096 bytes (IssuerCommandV1.MAX_PART_BYTES), 16 KiB together, and reads under the rules
 *     of the ledger's StrictCbor (strictCbor.ts: definite lengths, unique map keys, a tag only at the root);
 *   - COSE_Key: kty OKP (1), alg EdDSA (-8), crv Ed25519 (6), x 32 bytes;
 *   - protected header: exactly alg -8 and "address" (plus an optional kid), no crit;
 *   - unprotected header: "hashed" absent or false; the payload attached and exactly the body bytes;
 *   - the address carries a key credential on the chain's network, whose key hash is blake2b-224 of x;
 *   - the Ed25519 signature verifies over Sig_structure ["Signature1", protected, h'', payload] (RFC 9052 §4.4),
 *     with WebCrypto, or with @noble/curves where the browser has no Ed25519.
 *
 * A signature that fails any check is never collected, so only verified signatures count toward a threshold. The
 * ledger verifies every signature again at block time.
 */
import { ed25519 } from '@noble/curves/ed25519.js';
import { concat, encode, readAll, type Item } from './cbor';
import { strictDecode } from './strictCbor';
import { credentialFromAddress, keyHashOf } from './credential';
import { equalBytes, fromHex } from './hex';

export const MAX_PART_BYTES = 4_096;
const MAX_TOTAL_BYTES = 16 * 1_024;

export interface CoseSign1View {
  protectedBytes: Uint8Array;
  protectedAddress: Uint8Array | null;
  algorithm: number | null;
  payload: Uint8Array | null;
  hashed: boolean | null;
  signature: Uint8Array;
}

function isLabel(key: Item, label: number | string): boolean {
  if (typeof label === 'string') return key.kind === 'text' && key.value === label;
  return label >= 0 ? key.kind === 'uint' && key.value === BigInt(label) : key.kind === 'nint' && key.value === BigInt(label);
}

/** Parses a COSE_Sign1 without judging it (the wallet output checks in wallet.ts use this). */
export function parseCoseSign1(bytes: Uint8Array): CoseSign1View {
  let item: Item = readAll(bytes);
  if (item.kind === 'tag') {
    if (item.tag !== 18n) throw new Error('COSE_Sign1 must be untagged or tag 18');
    item = item.item;
  }
  if (item.kind !== 'array' || item.items.length !== 4) throw new Error('COSE_Sign1 is a 4-element array');
  const [protectedItem, unprotectedItem, payloadItem, signatureItem] = item.items;
  if (protectedItem.kind !== 'bytes') throw new Error('COSE_Sign1 protected header is a byte string');
  if (signatureItem.kind !== 'bytes') throw new Error('COSE_Sign1 signature is a byte string');
  let protectedAddress: Uint8Array | null = null;
  let algorithm: number | null = null;
  if (protectedItem.value.length > 0) {
    const header = readAll(protectedItem.value);
    if (header.kind !== 'map') throw new Error('COSE_Sign1 protected header is a map');
    for (const [key, value] of header.entries) {
      if (isLabel(key, 'address') && value.kind === 'bytes') protectedAddress = value.value;
      if (isLabel(key, 1) && value.kind === 'nint') algorithm = Number(value.value);
    }
  }
  let hashed: boolean | null = null;
  if (unprotectedItem.kind === 'map') {
    for (const [key, value] of unprotectedItem.entries) {
      if (isLabel(key, 'hashed') && value.kind === 'simple') hashed = value.value === 21;
    }
  }
  const payload = payloadItem.kind === 'bytes' ? payloadItem.value : null;
  return { protectedBytes: protectedItem.value, protectedAddress, algorithm, payload, hashed,
    signature: signatureItem.value };
}

/** The strict checks of CoseSign1Verifier.checkProtected and checkUnprotected; throws the reason. */
function checkHeaders(sign1: Uint8Array): void {
  let item: Item = strictDecode(sign1, true);
  if (item.kind === 'tag') {
    if (item.tag !== 18n) throw new Error('unexpected tag');
    item = item.item;
  }
  if (item.kind !== 'array' || item.items.length !== 4) throw new Error('COSE_Sign1 must be a 4-element array');
  const [protectedItem, unprotectedItem, payloadItem] = item.items;
  if (protectedItem.kind !== 'bytes' || protectedItem.value.length === 0) throw new Error('protected header is empty');
  const header = strictDecode(protectedItem.value);
  if (header.kind !== 'map') throw new Error('protected header must hold a map');
  for (const [key] of header.entries) {
    if (isLabel(key, 2)) throw new Error('crit is not supported');
    if (!isLabel(key, 1) && !isLabel(key, 4) && !isLabel(key, 'address')) {
      throw new Error('unexpected protected header label');
    }
  }
  const alg = header.entries.find(([key]) => isLabel(key, 1))?.[1];
  if (!alg || alg.kind !== 'nint' || alg.value !== -8n) throw new Error('alg must be EdDSA (-8)');
  const address = header.entries.find(([key]) => isLabel(key, 'address'))?.[1];
  if (!address || address.kind !== 'bytes') throw new Error('protected address header is required');
  if (unprotectedItem.kind !== 'map') throw new Error('unprotected header must be a map');
  const hashed = unprotectedItem.entries.find(([key]) => isLabel(key, 'hashed'))?.[1];
  if (hashed && (hashed.kind !== 'simple' || (hashed.value !== 20 && hashed.value !== 21))) {
    throw new Error('hashed must be a boolean');
  }
  if (hashed && hashed.kind === 'simple' && hashed.value === 21) {
    throw new Error('the signature is over a hash of the payload, not the body');
  }
  if (payloadItem.kind !== 'bytes') throw new Error('the payload must be attached');
}

/** The Ed25519 public key of a COSE_Key, as CoseSign1Verifier.parseKey accepts it: kty 1, alg -8, crv 6, x. */
export function coseKeyPublicKey(bytes: Uint8Array): Uint8Array {
  const item = strictDecode(bytes);
  if (item.kind !== 'map') throw new Error('COSE_Key must be a map');
  const get = (label: number) => item.entries.find(([key]) => isLabel(key, label))?.[1];
  const kty = get(1);
  if (!kty || kty.kind !== 'uint' || kty.value !== 1n) throw new Error('kty must be OKP (1)');
  const alg = get(3);
  if (!alg || alg.kind !== 'nint' || alg.value !== -8n) throw new Error('key alg must be EdDSA (-8)');
  const crv = get(-1);
  if (!crv || crv.kind !== 'uint' || crv.value !== 6n) throw new Error('crv must be Ed25519 (6)');
  const x = get(-2);
  if (!x || x.kind !== 'bytes' || x.value.length !== 32) throw new Error('x must be a 32-byte public key');
  return x.value;
}

/** RFC 9052 Sig_structure for a COSE_Sign1 without external data. */
export function sigStructure(protectedBytes: Uint8Array, payload: Uint8Array): Uint8Array {
  return encode(['Signature1', protectedBytes, new Uint8Array(0), payload]);
}

/** Whether WebCrypto can verify Ed25519 here (most current browsers and Node 22). */
export async function ed25519Available(): Promise<boolean> {
  try {
    await crypto.subtle.importKey('raw', new Uint8Array(32).fill(1), { name: 'Ed25519' }, false, ['verify']);
    return true;
  } catch {
    return false;
  }
}

/** Ed25519 verification: WebCrypto where available, otherwise the pure-JS @noble/curves. */
export async function verifyEd25519(signature: Uint8Array, message: Uint8Array, publicKey: Uint8Array,
                                    webCrypto?: boolean): Promise<boolean> {
  if (webCrypto ?? await ed25519Available()) {
    const key = await crypto.subtle.importKey('raw', new Uint8Array(publicKey), { name: 'Ed25519' }, false,
      ['verify']);
    return crypto.subtle.verify({ name: 'Ed25519' }, key, new Uint8Array(signature), new Uint8Array(message));
  }
  try {
    return ed25519.verify(signature, message, publicKey, { zip215: false });
  } catch {
    return false;
  }
}

export interface SignatureCheck {
  /** The key hash the signature counts for (blake2b-224 of the COSE_Key). */
  keyHash: string;
  /** Always true: a signature that does not verify is refused, never returned. */
  verified: true;
}

/**
 * Checks one signData result against the exact body bytes and the chain's address network; throws the reason when
 * it would not count. See the file comment for what is checked.
 */
export async function checkSignature(coseSign1Hex: string, coseKeyHex: string, body: Uint8Array,
                                     addressNetworkId: number, webCrypto?: boolean): Promise<SignatureCheck> {
  const sign1Bytes = fromHex(coseSign1Hex);
  const keyBytes = fromHex(coseKeyHex);
  if (sign1Bytes.length < 1 || sign1Bytes.length > MAX_PART_BYTES || keyBytes.length < 1
    || keyBytes.length > MAX_PART_BYTES || sign1Bytes.length + keyBytes.length > MAX_TOTAL_BYTES) {
    throw new Error(`a COSE part is 1 to ${MAX_PART_BYTES} bytes`);
  }
  const publicKey = coseKeyPublicKey(keyBytes);
  checkHeaders(sign1Bytes);
  const sign1 = parseCoseSign1(sign1Bytes);
  if (!sign1.payload || !equalBytes(sign1.payload, body)) {
    throw new Error('the signature is over other bytes than this command\'s body');
  }
  let credential;
  try {
    credential = credentialFromAddress(sign1.protectedAddress!);
  } catch (error) {
    throw new Error(`the signing address has no key credential (${(error as Error).message})`);
  }
  if (credential.addressNetworkId !== addressNetworkId) {
    throw new Error(`the signing address is on network ${credential.addressNetworkId}, the chain on ${addressNetworkId}`);
  }
  const keyHash = keyHashOf(publicKey);
  if (keyHash !== credential.keyHash) throw new Error('the COSE_Key is not the signing address\'s key');
  if (sign1.signature.length !== 64) throw new Error('an Ed25519 signature is 64 bytes');
  if (!await verifyEd25519(sign1.signature, sigStructure(sign1.protectedBytes, sign1.payload), publicKey, webCrypto)) {
    throw new Error('the Ed25519 signature does not verify');
  }
  return { keyHash, verified: true };
}

/** A COSE_Sign1 as a CIP-30 wallet produces it (protected {1: -8, "address": address}), for tests and test wallets. */
export function coseParts(address: Uint8Array, payload: Uint8Array): { protectedBytes: Uint8Array; toSign: Uint8Array } {
  const protectedBytes = concat(Uint8Array.of(0xa2, 0x01, 0x27, 0x67), new TextEncoder().encode('address'),
    encode(address));
  return { protectedBytes, toSign: sigStructure(protectedBytes, payload) };
}
