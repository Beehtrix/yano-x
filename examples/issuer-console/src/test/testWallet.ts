/**
 * Test signers: the ledger tests' TestWallet keys (seed = one byte repeated 32 times, an enterprise address on network
 * 0) signing CIP-30 signData results exactly as TestWallet.signData does, with WebCrypto Ed25519 (deterministic, so
 * the bytes equal the Java vectors'). Test code only: a real signer uses a wallet, and the console never handles keys.
 */
import { concat, encode } from '../lib/cbor';
import { coseParts } from '../lib/cose';
import { fromHex, toHex } from '../lib/hex';

const PKCS8_ED25519 = '302e020100300506032b657004220420';

export interface TestKey {
  seed: string;
  publicKey: string;
  keyHash: string;
  address: string;
}

export async function signDataWith(key: TestKey, payload: Uint8Array): Promise<{ signature: string; key: string }> {
  const address = fromHex(key.address);
  const { protectedBytes, toSign } = coseParts(address, payload);
  const privateKey = await crypto.subtle.importKey('pkcs8', fromHex(PKCS8_ED25519 + key.seed) as Uint8Array<ArrayBuffer>,
    { name: 'Ed25519' }, false, ['sign']);
  const signature = new Uint8Array(await crypto.subtle.sign({ name: 'Ed25519' }, privateKey,
    toSign as Uint8Array<ArrayBuffer>));
  const sign1 = concat(Uint8Array.of(0x84), encode(protectedBytes), Uint8Array.of(0xa0), encode(payload),
    encode(signature));
  const coseKey = concat(Uint8Array.of(0xa4, 0x01, 0x01, 0x03, 0x27, 0x20, 0x06, 0x21), encode(fromHex(key.publicKey)));
  return { signature: toHex(sign1), key: toHex(coseKey) };
}
