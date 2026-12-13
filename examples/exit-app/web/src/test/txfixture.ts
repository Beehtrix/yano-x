/**
 * Test transactions, written with the test encoder (cborenc.ts), and a wallet and deployment to check them against.
 * No key material: key hashes are fixed patterns, and the "vkey" used for signatures is arbitrary bytes whose
 * blake2b-224 is the wallet's payment key hash (nobody has a private key for it).
 */
import { blake2b } from '@noble/hashes/blake2.js';
import type { Deployment } from '../lib/deployment';
import { fromHex, toHex } from '../lib/hex';
import type { WalletView } from '../lib/ownership';
import type { BuildResponse } from '../lib/txcheck';
import { cbor, map, raw, tag, type Cbor } from './cborenc';

const h = (byte: string, n: number) => byte.repeat(n);

/** Arbitrary 32 bytes standing in for the wallet's public key; it has no private key. */
export const FAKE_VKEY = fromHex(h('11', 32));
export const PAY_KEY = toHex(blake2b(FAKE_VKEY, { dkLen: 28 }));
export const STAKE_KEY = h('bb', 28);
export const STRANGER_KEY = h('cc', 28);
export const VAULT_SCRIPT = h('dd', 28);
export const SHARD_SCRIPT = h('de', 28);
export const INBOX_SCRIPT = h('ef', 28);
export const INBOX_POLICY = h('ee', 28);
export const PLB_SCRIPT = h('f0', 28);
/** A second CIP-113 vault on another programmable logic base. */
export const PLB_SCRIPT_2 = h('f2', 28);
export const CIP113_VAULT = h('9c', 32);
export const CIP113_VAULT_2 = h('9d', 32);
export const DELEGATE_SCRIPT = h('d1', 28);
export const TOKEN_POLICY = h('ab', 28);
export const TOKEN_UNIT = TOKEN_POLICY + '544f4b';

export const base = (pay: string, stake: string, net = 0, type = 0) => fromHex(((type << 4) | net).toString(16)
  .padStart(2, '0') + pay + stake);
export const enterprise = (pay: string, net = 0, script = false) => fromHex((script ? '7' : '6') + net + pay);
export const rewardAddr = (hash: string, script = false, net = 0) => fromHex((script ? 'f' : 'e') + net + hash);

export const WALLET_ADDR = base(PAY_KEY, STAKE_KEY);
export const STRANGER_ADDR = enterprise(STRANGER_KEY);
export const VAULT_ADDR = enterprise(VAULT_SCRIPT, 0, true);
export const SHARD_ADDR = enterprise(SHARD_SCRIPT, 0, true);
export const INBOX_ADDR = enterprise(INBOX_SCRIPT, 0, true);
export const SMART_WALLET_ADDR = base(PLB_SCRIPT, PAY_KEY, 0, 1);

export const TX_A = h('a1', 32);
export const TX_B = h('b2', 32);
export const ADA = 1_000_000;

export type Assets = Record<string, Record<string, number | bigint>>;

/** A value: lovelace only, or [lovelace, multi-asset]. */
export function value(lovelace: number | bigint, assets?: Assets): Cbor {
  if (!assets) return lovelace;
  return [lovelace, map(...Object.entries(assets).map(([policy, names]) =>
    [fromHex(policy), map(...Object.entries(names).map(([name, q]) => [fromHex(name), q] as [Cbor, Cbor]))] as
      [Cbor, Cbor]))];
}

export const output = (address: Uint8Array, v: Cbor, extra: [Cbor, Cbor][] = []) =>
  map([0, address], [1, v], ...extra);

export const utxo = (tx: string, index: number, out: Cbor) => toHex(cbor([[fromHex(tx), index], out]));

/**
 * A transaction that created outputs the wallet does not report (rule 12): a Conway-shaped body whose key 1 holds
 * {@code outputs}, with {@code nonce} as its fee. Its id is the blake2b-256 of the body bytes, computed here exactly as
 * the page does, so an input naming that id is an output of these bytes.
 */
export function sourceTx(outputs: Cbor[], nonce = 0): { hex: string; txId: string } {
  const body = cbor(map([0, tag(258, [[fromHex(h('e1', 32)), 0]])], [1, outputs], [2, nonce]));
  return { hex: toHex(cbor([raw(body), map(), true, null])), txId: toHex(blake2b(body, { dkLen: 32 })) };
}

/**
 * The deployment's script UTxOs the fixtures spend: #0 the vault (an exit claim's input), #1 the vault's reference
 * script, #2 an inbox request (a burn's input). The nonce is the first that puts the id after TX_B and before 'f0..',
 * so the sorted-input indexes the fixtures' redeemers use are those of the earlier fixed id.
 */
export const VAULT_SOURCE = (() => {
  const outs = [output(VAULT_ADDR, value(100 * ADA)), output(VAULT_ADDR, value(20 * ADA)),
    output(INBOX_ADDR, value(2 * ADA, { [INBOX_POLICY]: { ['56'.repeat(32)]: 1 } }))];
  for (let nonce = 0; ; nonce++) {
    const source = sourceTx(outs, nonce);
    if (source.txId > TX_B && source.txId < 'f0') return source;
  }
})();
export const TX_V = VAULT_SOURCE.txId;

export const WALLET_UTXOS = [
  utxo(TX_A, 0, output(WALLET_ADDR, value(50 * ADA))),
  // Legacy array form, with a token.
  utxo(TX_A, 1, [WALLET_ADDR, value(2 * ADA, { [TOKEN_POLICY]: { '544f4b': 100 } })]),
  utxo(TX_A, 2, output(WALLET_ADDR, value(60 * ADA)))
];
export const WALLET_COLLATERAL = [utxo(TX_B, 0, output(WALLET_ADDR, value(5 * ADA)))];

export function wallet(overrides: Partial<WalletView> = {}): WalletView {
  return { utxos: WALLET_UTXOS, collateral: WALLET_COLLATERAL, addresses: [WALLET_ADDR],
    rewardAddresses: [rewardAddr(STAKE_KEY)], ...overrides };
}

export function deployment(overrides: Partial<Deployment> = {}): Deployment {
  return {
    networkId: 0, chainId: 'exit-test', slotConfig: { zeroTimeMs: 0, zeroSlot: 0, slotLengthMs: 1000 },
    inboxPolicyId: INBOX_POLICY, inboxAddress: toHex(INBOX_ADDR),
    scriptAddresses: new Set([VAULT_ADDR, SHARD_ADDR, INBOX_ADDR].map(toHex)),
    withdrawalScriptHashes: new Set([DELEGATE_SCRIPT]),
    plbByVault: new Map([[CIP113_VAULT, PLB_SCRIPT], [CIP113_VAULT_2, PLB_SCRIPT_2]]),
    plbScriptHashes: new Set([PLB_SCRIPT, PLB_SCRIPT_2]), ...overrides
  };
}

export interface TxParts {
  /** Body entries in order; replace or add with set(). */
  body: [number, Cbor][];
  witnesses: [number, Cbor][];
  valid: boolean;
  aux: Cbor;
}

export const input = (tx: string, index: number) => [fromHex(tx), index] as Cbor;

/**
 * An EXIT_CLAIM paying the wallet 10 ADA from the vault (output 0), with the wallet's 50 ADA input paying the 0.3 ADA
 * fee. It is permissionless, so it has no required signer; the vault input (TX_V#0, index 1 in the ledger's sorted
 * input order) carries the spend redeemer.
 */
export function exitClaim(): TxParts {
  return {
    body: [
      [0, tag(258, [input(TX_V, 0), input(TX_A, 0)])],
      [1, [
        output(WALLET_ADDR, value(10 * ADA)),
        output(VAULT_ADDR, value(90 * ADA), [[2, [1, tag(24, cbor(tag(121, [])))]]]),
        [WALLET_ADDR, value(50 * ADA - 300_000)]
      ]],
      [2, 300_000],
      [3, 1000],
      [8, 500],
      [11, fromHex(h('5d', 32))],
      [13, tag(258, [input(TX_B, 0)])],
      [15, 0],
      [16, output(WALLET_ADDR, value(5 * ADA - 450_000))],
      [17, 450_000],
      [18, tag(258, [input(TX_V, 1)])]
    ],
    // Redeemers, as a builder writes them: the merge must keep these bytes.
    witnesses: [[5, [[0, 1, tag(121, []), [1000, 2000]]]]],
    valid: true,
    aux: null
  };
}

export function set(parts: TxParts, key: number, item: Cbor | undefined): TxParts {
  const body = parts.body.filter(([k]) => k !== key);
  if (item !== undefined) body.push([key, item]);
  return { ...parts, body };
}

export function get(parts: TxParts, key: number): Cbor | undefined {
  return parts.body.find(([k]) => k === key)?.[1];
}

export function encodeTx(parts: TxParts): { tx: Uint8Array; body: Uint8Array; txId: string } {
  const body = cbor(map(...parts.body));
  const tx = cbor([raw(body), map(...parts.witnesses), parts.valid, parts.aux]);
  return { tx, body, txId: toHex(blake2b(body, { dkLen: 32 })) };
}

export function response(parts: TxParts, extra: Partial<BuildResponse> = {}): BuildResponse {
  const { tx, txId } = encodeTx(parts);
  const fee = get(parts, 2);
  return { unsignedTxCborHex: toHex(tx), txId, fee: String(fee), validFromSlot: 500, ttlSlot: 1000,
    requiredSigners: [PAY_KEY], expected: null, inputTxs: [VAULT_SOURCE.hex], ...extra };
}

/** A witness set as a wallet returns it: one vkey witness for FAKE_VKEY with a dummy signature. */
export function walletWitnessSet(vkey = FAKE_VKEY): Uint8Array {
  return cbor(map([0, tag(258, [[vkey, fromHex(h('22', 64))]])]));
}
