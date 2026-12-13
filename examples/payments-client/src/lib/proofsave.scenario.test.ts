import { describe, expect, it } from 'vitest';
import { WALLET_SCENARIO as W } from '../test/walletScenario';
import type { AccountView, Info } from './api';
import { dedicatedDepositKey, keyHex, LocalKeys, openDepositKey } from './keys';
import { buildSavedProofs, MAX_CLAIMS_SCANNED, MAX_SAVED_PROOFS, newClaimCache, supersedes, type ProofEnvelope,
  type SaveSources, type SavedProofs } from './proofsave';

const S = W.scenario;

describe('state keys derived here equal the Java derivations (E6, P5-8)', () => {
  it('matches every key vector, standalone and composite', () => {
    expect(W.keyVectors.length).toBeGreaterThan(20);
    for (const v of W.keyVectors) {
      const component = v.layout.startsWith('composite:') ? v.layout.slice('composite:'.length) : null;
      const derived = (() => {
        switch (v.kind) {
          case 'exitLeaf': return keyHex(LocalKeys.exitLeaf(v.vaultId!, v.accountId!), component);
          case 'claimLeaf': return keyHex(LocalKeys.claimLeaf(v.claimId!), component);
          case 'claimStatus': return keyHex(LocalKeys.claimStatus(v.claimId!), component);
          case 'claimSeq': return keyHex(LocalKeys.claimSequence(), component);
          case 'claimIndex': return keyHex(LocalKeys.claimIndex(v.sequence!), component);
          case 'domainStatus': return keyHex(LocalKeys.domainStatus(), component);
          case 'forced': return keyHex(LocalKeys.forced(v.requestId!), component);
          case 'dedicatedDeposit': return dedicatedDepositKey(v.scope!, v.txId!, v.index!, component);
          case 'openDeposit': {
            const derivedKey = openDepositKey(S.domainId, v.units!, v.txId!, v.index!, component);
            expect(derivedKey.scope, 'laneOf').toBe(v.scope);
            return derivedKey.keyHex;
          }
          default: throw new Error(`unknown kind ${v.kind}`);
        }
      })();
      expect(derived, `${v.layout} ${v.kind}`).toBe(v.keyHex);
    }
  });

  it('scopes a single-token open-vault deposit by its lane, and any other by the OpenVaultId', () => {
    const token = S.vaults[0].asset.unit;
    expect(openDepositKey(S.domainId, [token], '11'.repeat(32), 0).scope).toBe(S.vaults[0].vaultId);
    expect(openDepositKey(S.domainId, [], '11'.repeat(32), 0).scope).toBe(S.openVaultId);
    expect(openDepositKey(S.domainId, [token, S.vaults[1].asset.unit], '11'.repeat(32), 0).scope).toBe(S.openVaultId);
  });
});

const info = {
  chainId: S.chainId, committed: S.anchor, componentId: S.componentId ?? undefined, domainId: S.domainId,
  intentDomain: { networkMagic: 42, addressNetworkId: 0, chainId: S.chainId, genesisId: '00'.repeat(32),
    applicationId: 'asset-payments' },
  vaults: S.vaults, openVault: S.openVault,
} as unknown as Info;

const account: AccountView = {
  accountId: S.holder.accountId, committed: S.anchor, registered: true,
  proof: { keyHex: '', valueHex: null, height: S.anchor.height, proofPath: '' },
  balances: S.balances.map((balance) => ({ ...balance,
    proof: { keyHex: keyHex(LocalKeys.exitLeaf(balance.vaultId, S.holder.accountId)), valueHex: null,
      height: S.anchor.height, proofPath: '' } })),
} as unknown as AccountView;

function sources(overrides: Partial<SaveSources> = {}, asked: string[] = []): SaveSources {
  return {
    target: async () => ({ ...S.anchor, frozen: false }),
    account: async () => account,
    outputsAt: async (address) => ({ outputs: S.outputs[address] ?? [], complete: true }),
    proof: async (key) => {
      asked.push(key);
      const envelope = S.proofs[key];
      if (!envelope) throw new Error(`no proof of ${key} in the scenario`);
      return envelope as ProofEnvelope;
    },
    now: () => 1,
    ...overrides,
  };
}

const holder = { accountId: S.holder.accountId, keyHashes: [S.holder.keyHash] };

describe('wallet export of the exit app\'s scenario (E6, E7, E8, P5-1)', () => {
  it('saves every key FrozenSnapshotPlan names, the domain status and the forced request, complete', async () => {
    const saved = (await buildSavedProofs(info, holder, sources(), { inbox: S.forcedInbox }))!;
    expect(saved.complete).toBe(true);
    for (const key of S.expectedKeys) expect(Object.keys(saved.proofs), key).toContain(key);
    // Another depositor's credited lane output, which the BalanceExit needs accepted first.
    const [otherTx, otherIndex] = S.outpoints.otherCredited.split('#');
    const other = openDepositKey(S.domainId, [S.vaults[0].asset.unit], otherTx, Number(otherIndex)).keyHex;
    expect(saved.proofs[other]?.presence).toBe('PRESENT');
    // The reserved claim from the anchored claim index, with its unit; the forced request, recorded or absent.
    expect(saved.claims).toEqual(Object.fromEntries(Object.entries(S.reservedClaims).map(([id, c]) => [id, c.unit])));
    expect(Object.values(saved.requests)).toHaveLength(1);
    expect(saved).toMatchObject({ version: 1, mode: 'ANCHORED', height: S.anchor.height,
      stateRoot: S.anchor.stateRoot });
  });

  it('keeps the exit leaf of a listed zero balance, but saves no other user\'s deposit there', async () => {
    const saved = (await buildSavedProofs(info, holder, sources(), { inbox: S.forcedInbox }))!;
    const laneB = S.vaults[1].vaultId;
    expect(Object.keys(saved.proofs)).toContain(keyHex(LocalKeys.exitLeaf(laneB, S.holder.accountId)));
    const notHeld = { ...account, balances: account.balances.map((b) => ({ ...b, available: '0', minAdaCredit: '0',
      reserved: '0', reservedMinAda: '0' })) } as AccountView;
    const bare = (await buildSavedProofs(info, holder, sources({ account: async () => notHeld }),
      { inbox: S.forcedInbox }))!;
    const [otherTx, otherIndex] = S.outpoints.otherCredited.split('#');
    expect(Object.keys(bare.proofs)).not.toContain(openDepositKey(S.domainId, [S.vaults[0].asset.unit], otherTx,
      Number(otherIndex)).keyHex);
  });

  it('reads no address for a gateway vault that is not ready yet (ADR-072 D6: the node omits it)', async () => {
    const notReady = { ...S.vaults[0], kind: 'DEDICATED', ready: false, address: undefined, proof: undefined };
    const asked: string[] = [];
    const saved = await buildSavedProofs({ ...info, vaults: [notReady, ...S.vaults.slice(1)] } as unknown as Info,
      holder, sources({ outputsAt: async (address) => {
        asked.push(String(address));
        return { outputs: S.outputs[address] ?? [], complete: true };
      } }), { inbox: S.forcedInbox });
    expect(saved).not.toBeNull();
    expect(asked).not.toContain('undefined');
  });

  it('saves the holder\'s deposits when the account is not registered (E19: refund-only)', async () => {
    const saved = (await buildSavedProofs(info, holder, sources({ account: async () => null }),
      { inbox: S.forcedInbox }))!;
    const [tx, index] = S.outpoints.holderUnrecorded.split('#');
    const key = openDepositKey(S.domainId, [S.vaults[1].asset.unit], tx, Number(index)).keyHex;
    expect(saved.proofs[key]?.presence).toBe('ABSENT');
  });

  it('marks a truncated output listing partial, and fetches only what a same-root set lacks (E10, P5-3)', async () => {
    const partial = (await buildSavedProofs(info, holder, sources({ outputsAt: async (address) =>
      ({ outputs: S.outputs[address] ?? [], complete: false }) }), { inbox: S.forcedInbox }))!;
    expect(partial.complete).toBe(false);
    expect(partial.notes.join(' ')).toMatch(/not every output/);
    const asked: string[] = [];
    const previous: SavedProofs = (await buildSavedProofs(info, holder, sources(), { inbox: S.forcedInbox }))!;
    await buildSavedProofs(info, holder, sources({}, asked), { inbox: S.forcedInbox, previous });
    expect(asked).toEqual([]);
    const moved: SavedProofs = { ...previous, stateRoot: '00'.repeat(32) };
    const again: string[] = [];
    await buildSavedProofs(info, holder, sources({}, again), { inbox: S.forcedInbox, previous: moved });
    expect(again.length).toBeGreaterThan(0);
  });

  it('keeps nothing from an attempt with a proof that does not verify', async () => {
    const domainStatus = keyHex(LocalKeys.domainStatus());
    const bad = sources({ proof: async (key) => {
      const envelope = { ...(S.proofs[key] as ProofEnvelope) };
      if (key === domainStatus) envelope.proofWireHex = envelope.proofWireHex.slice(0, -2);
      return envelope;
    } });
    await expect(buildSavedProofs(info, holder, bad, { inbox: S.forcedInbox })).rejects
      .toThrow(/nothing from this attempt was kept/);
  });

  it('at the cap saves the essential set first, then notes what it left out instead of failing (P5-1)', async () => {
    const saved = (await buildSavedProofs(info, holder, sources(), { inbox: S.forcedInbox, maxProofs: 1 }))!;
    expect(saved.complete).toBe(false);
    expect(saved.notes.join(' ')).toMatch(/other users' deposits beyond/);
    const [otherTx, otherIndex] = S.outpoints.otherCredited.split('#');
    expect(Object.keys(saved.proofs)).not.toContain(openDepositKey(S.domainId, [S.vaults[0].asset.unit], otherTx,
      Number(otherIndex)).keyHex);
    for (const key of S.expectedKeys.filter((k) => k !== openDepositKey(S.domainId, [S.vaults[0].asset.unit], otherTx,
      Number(otherIndex)).keyHex)) {
      expect(Object.keys(saved.proofs), key).toContain(key);
    }
  });

  it('keeps a spent output\'s proof and adds a new deposit at the same root (V-1)', async () => {
    const address = S.openVault.address;
    const [otherTx, otherIndex] = S.outpoints.otherCredited.split('#');
    const [newTx, newIndex] = S.outpoints.holderUnrecorded.split('#');
    const at = (key: string) => (out: { txId: string; index: number }) => `${out.txId}#${out.index}` === key;
    const before = S.outputs[address].filter((out) => !at(S.outpoints.holderUnrecorded)(out));
    const after = S.outputs[address].filter((out) => !at(S.outpoints.otherCredited)(out));
    const listing = (outputs: typeof before) => sources({ outputsAt: async (a) => ({ outputs: a === address ? outputs
      : S.outputs[a] ?? [], complete: true }) });
    const first = (await buildSavedProofs(info, holder, listing(before), { inbox: S.forcedInbox }))!;
    const spentKey = openDepositKey(S.domainId, [S.vaults[0].asset.unit], otherTx, Number(otherIndex)).keyHex;
    const newKey = openDepositKey(S.domainId, [S.vaults[1].asset.unit], newTx, Number(newIndex)).keyHex;
    expect(Object.keys(first.proofs)).toContain(spentKey);
    expect(Object.keys(first.proofs)).not.toContain(newKey);
    const second = (await buildSavedProofs(info, holder, listing(after), { inbox: S.forcedInbox, previous: first }))!;
    expect(Object.keys(second.proofs)).toContain(spentKey);
    expect(Object.keys(second.proofs)).toContain(newKey);
    expect(second.claims).toEqual(first.claims);
    expect(second.requests).toEqual(first.requests);
    expect(supersedes(second, first)).toBe(true);
  });

  it('derives the exit-leaf key itself, whatever key the node names', async () => {
    const lying = { ...account, balances: account.balances.map((b) => ({ ...b, proof: { ...b.proof,
      keyHex: '00'.repeat(20) } })) } as AccountView;
    const saved = (await buildSavedProofs(info, holder, sources({ account: async () => lying }),
      { inbox: S.forcedInbox }))!;
    for (const balance of S.balances) {
      expect(Object.keys(saved.proofs)).toContain(keyHex(LocalKeys.exitLeaf(balance.vaultId, S.holder.accountId)));
    }
    expect(Object.keys(saved.proofs)).not.toContain('00'.repeat(20));
  });

  it('scans the newest 256 claims, and reuses verified claim-index facts across anchors', async () => {
    expect(MAX_CLAIMS_SCANNED).toBe(256);
    const cache = newClaimCache();
    await buildSavedProofs(info, holder, sources(), { inbox: S.forcedInbox, claimCache: cache });
    expect(cache.index.size).toBe(1);
    const asked: string[] = [];
    const saved = (await buildSavedProofs(info, holder, sources({}, asked), { inbox: S.forcedInbox,
      claimCache: cache }))!;
    expect(asked).not.toContain(keyHex(LocalKeys.claimIndex(0)));
    expect(saved.claims).toEqual(Object.fromEntries(Object.entries(S.reservedClaims).map(([id, c]) => [id, c.unit])));
    // A claim known not to pay the holder (or final) is not read again.
    const settled = newClaimCache();
    settled.index.set('0', Object.keys(S.reservedClaims)[0]);
    settled.settled.add(Object.keys(S.reservedClaims)[0]);
    const skipped: string[] = [];
    const none = (await buildSavedProofs(info, holder, sources({}, skipped), { inbox: S.forcedInbox,
      claimCache: settled }))!;
    expect(none.claims).toEqual({});
    expect(skipped).not.toContain(keyHex(LocalKeys.claimLeaf(Object.keys(S.reservedClaims)[0])));
  });

  it('notes that forced requests are not saved without the inbox', async () => {
    const saved = (await buildSavedProofs(info, holder, sources()))!;
    expect(saved.notes.join(' ')).toMatch(/forcedInboxAddress/);
    expect(MAX_SAVED_PROOFS).toBe(2_000);
  });
});
