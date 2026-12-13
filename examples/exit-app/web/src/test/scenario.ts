/**
 * A mocked builder and a fake CIP-30 wallet, shared by the component tests (vitest) and the Playwright e2e. The
 * wallet holds no key material: signTx returns a canned witness set (an arbitrary "vkey" and a dummy signature) and
 * the mocked builder accepts anything.
 */
import { fromHex, toHex } from '../lib/hex';
import { cbor, map, tag } from './cborenc';
import { ADA, exitClaim, input, INBOX_ADDR, INBOX_POLICY, output, response, rewardAddr, set, SHARD_ADDR, STAKE_KEY,
  STRANGER_ADDR, TX_A, TX_B, value, VAULT_ADDR, WALLET_ADDR, WALLET_COLLATERAL, WALLET_UTXOS, walletWitnessSet, PAY_KEY,
  type TxParts } from './txfixture';

export const VAULT_ID = '7a'.repeat(32);

export function manifest() {
  return {
    format: 'yano-x-exit-manifest/v1', builderVersion: 'test', networkId: 0, chainId: 'exit-demo',
    slotConfig: { zeroTimeMs: 0, zeroSlot: 0, slotLengthMs: 1000 },
    forcedInbox: { policyId: INBOX_POLICY, address: toHex(INBOX_ADDR) },
    vaults: [{ kind: 'DEDICATED', vaultId: VAULT_ID, unit: 'lovelace', address: toHex(VAULT_ADDR),
      shardAddress: toHex(SHARD_ADDR) }],
    dataAvailability: { mode: 'published', checkpointIntervalBlocks: 86_400 },
    // The builder's own, unpinned description of itself (ADR-059 D8g §7).
    dataAvailabilityLabel: { mode: 'published', label: 'PUBLISHED' },
    proofSources: { snapshot: true, nodes: false, published: true },
    l1: { networkId: 0 }
  };
}

export function status(now: number) {
  return {
    mode: 'NORMAL', anchor: { height: 42, root: 'ab'.repeat(32), postedAtMs: now - 120_000 },
    exitModeTriggers: [
      { name: 'STALE_ANCHOR', satisfied: false, atMs: now + 3_600_000 },
      { name: 'CENSORED_FORCED_REQUEST', satisfied: false },
      { name: 'PROLONGED_PAUSE', satisfied: false }
    ]
  };
}

const exit = (id: string, state: string, extra: Record<string, unknown> = {}) => ({
  id, kind: 'EXIT_CLAIM', vault: { kind: 'DEDICATED', index: 0, unit: 'lovelace', vaultId: VAULT_ID },
  amount: { unit: 'lovelace', quantity: String(10 * ADA) }, state, signer: PAY_KEY,
  action: { kind: 'EXIT_CLAIM', claimId: id }, ...extra
});

export function discovery(now: number) {
  return {
    mode: 'NORMAL',
    exits: [
      exit('claim-1', 'READY'),
      exit('claim-evil', 'READY'),
      exit('claim-later', 'NOT_YET', { readyAtMs: now + 90 * 60_000 }),
      { id: 'deposit-1', kind: 'REFUND_UNCREDITED', amount: { unit: 'lovelace', quantity: String(3 * ADA) },
        state: 'BLOCKED', reason: 'No proof source covers this deposit: load a snapshot.', signer: PAY_KEY,
        action: { kind: 'REFUND_UNCREDITED', deposit: 'x' } }
    ]
  };
}

/** The exit-claim fixture, valid around {@code now}. */
function honest(now: number): TxParts {
  const slot = Math.floor(now / 1000);
  return set(set(exitClaim(), 3, slot + 3_600), 8, slot - 60);
}

/** A forced withdrawal built from the action's fields, as an honest builder would (postedAtMs = the TTL's time). */
function forced(action: Record<string, unknown>, now: number) {
  const slot = Math.floor(now / 1000);
  const ttl = slot + 600;
  const amount = action.amount === 'ALL' ? tag(122, []) : tag(121, [BigInt(String(action.amount))]);
  const datum = cbor(tag(121, [fromHex(String(action.accountId)), fromHex(String(action.vaultId)), amount,
    fromHex(String(action.recipient)), fromHex(String(action.requesterKeyHash)), ttl * 1000]));
  const requestId = fromHex('56'.repeat(32));
  const parts: TxParts = {
    body: [
      [0, tag(258, [input(TX_A, 0)])],
      [1, [output(INBOX_ADDR, value(2 * ADA, { [INBOX_POLICY]: { [toHex(requestId)]: 1 } }), [[2, [1, tag(24, datum)]]]),
        [WALLET_ADDR, value(48 * ADA - 400_000)]]],
      [2, 400_000], [3, ttl], [8, slot - 60],
      [9, map([fromHex(INBOX_POLICY), map([requestId, 1])])],
      [11, fromHex('5d'.repeat(32))],
      [13, [input(TX_B, 0)]],
      [14, tag(258, [fromHex(String(action.requesterKeyHash))])]
    ],
    witnesses: [[5, [[1, 0, tag(121, []), [1, 2]]]]],
    valid: true,
    aux: null
  };
  // The builder's summary is an object of plain fields (ExitPlanner.summary).
  return response(parts, { summary: { kind: 'FORCED_WITHDRAW', mode: 'NORMAL', height: 42, requestId: null,
    lockedLovelace: '2000000' } });
}

/** The build answer: honest for every claim but "claim-evil", which sends 3 ADA of the wallet's to a stranger. */
export function build(action: { claimId?: unknown; kind?: unknown }, now: number) {
  if (action.kind === 'FORCED_WITHDRAW') return forced(action as Record<string, unknown>, now);
  const parts = honest(now);
  // The summary as ExitPlanner.summary writes it: {kind, mode, height, vault} plus the claim id.
  if (action.claimId !== 'claim-evil') {
    return response(parts, { summary: { kind: 'EXIT_CLAIM', mode: 'NORMAL', height: 42, vault: { kind: 'DEDICATED',
      index: 0, unit: 'lovelace', vaultId: VAULT_ID }, claimId: String(action.claimId) } });
  }
  const outputs = parts.body.find(([k]) => k === 1)![1] as unknown[];
  const tampered = set(parts, 1, [outputs[0], outputs[1], [WALLET_ADDR, value(47 * ADA - 300_000)],
    output(STRANGER_ADDR, value(3 * ADA))] as never);
  return response(tampered, { summary: 'Exit claim (looks fine)' });
}

/** An honest exit claim whose 5 ADA collateral has no return and no total-collateral field (item 42). */
export function bareCollateral(now: number) {
  return response(set(set(honest(now), 16, undefined), 17, undefined), { summary: { kind: 'EXIT_CLAIM' } });
}

/** What the fake wallet returns, as plain JSON (it is passed into the page by addInitScript). */
export function fakeWalletData() {
  return {
    networkId: 0,
    utxos: WALLET_UTXOS,
    collateral: WALLET_COLLATERAL,
    changeAddress: toHex(WALLET_ADDR),
    usedAddresses: [toHex(WALLET_ADDR)],
    rewardAddresses: [toHex(rewardAddr(STAKE_KEY))],
    witnessSet: toHex(walletWitnessSet())
  };
}

export type FakeWalletData = ReturnType<typeof fakeWalletData>;

/** Installs window.cardano.fakewallet; runs in the page (Playwright addInitScript) or in jsdom. */
export function installFakeWallet(data: FakeWalletData & { submitFails?: boolean }): void {
  const target = window as unknown as { cardano?: Record<string, unknown>; __signed?: string[];
    __submitted?: string[] };
  target.__signed = [];
  target.__submitted = [];
  const api = {
    getNetworkId: async () => data.networkId,
    getUtxos: async (_amount?: string, paginate?: { page: number; limit: number }) => paginate
      ? data.utxos.slice(paginate.page * paginate.limit, (paginate.page + 1) * paginate.limit) : data.utxos,
    getCollateral: async () => data.collateral,
    getChangeAddress: async () => data.changeAddress,
    getUsedAddresses: async () => data.usedAddresses,
    getUnusedAddresses: async () => [],
    getRewardAddresses: async () => data.rewardAddresses,
    signTx: async (tx: string) => {
      target.__signed!.push(tx);
      return data.witnessSet;
    },
    submitTx: async (tx: string) => {
      if (data.submitFails) throw { code: -2, info: 'wallet cannot submit here' };
      target.__submitted!.push(tx);
      return 'ok';
    }
  };
  target.cardano = { ...(target.cardano ?? {}), fakewallet: { name: 'Fake Wallet', icon: '', apiVersion: '0.1.0',
    enable: async () => api } };
}
