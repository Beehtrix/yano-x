// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Info } from '../lib/api';
import { keyHex, LocalKeys } from '../lib/keys';
import { saveTarget } from '../lib/proofsave';
import { WALLET_SCENARIO as W } from '../test/walletScenario';
import { ExitProofs } from './ExitProofs';

const S = W.scenario;
const payments = vi.hoisted(() => ({} as Record<string, unknown>));
vi.mock('../state', () => ({ usePayments: () => payments }));

const info = {
  chainId: S.chainId, committed: S.anchor, domainId: S.domainId, vaults: S.vaults, openVault: S.openVault,
  intentDomain: { networkMagic: 42, addressNetworkId: 0, chainId: S.chainId, genesisId: '00'.repeat(32),
    applicationId: 'asset-payments' },
} as unknown as Info;

function api(registered: boolean) {
  return {
    chainId: S.chainId, nodeUrl: 'http://node',
    anchorCommitment: vi.fn(async () => ({ anchoredHeight: S.anchor.height, stateRoot: S.anchor.stateRoot,
      transactionHash: 'aa'.repeat(32), l1Slot: 1 })),
    account: vi.fn(async () => ({ accountId: S.holder.accountId, registered,
      balances: registered ? S.balances.map((b) => ({ ...b, proof: { keyHex: keyHex(LocalKeys.exitLeaf(b.vaultId,
        S.holder.accountId)) } })) : [] })),
    stateProof: vi.fn(async (key: string) => {
      if (!S.proofs[key]) throw new Error(`no proof of ${key}`);
      return S.proofs[key];
    }),
    block: vi.fn(async (height: number) => ({ height, stateRoot: S.anchor.stateRoot })),
  };
}

beforeEach(() => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    const address = decodeURIComponent(url.split('/addresses/')[1].split('/utxos')[0]);
    const rows = (S.outputs[address] ?? []).map((out) => ({ tx_hash: out.txId, output_index: out.index,
      inline_datum: out.datumHex, amount: [{ unit: 'lovelace', quantity: '2000000' },
        ...out.units.map((unit) => ({ unit, quantity: '1' }))] }));
    return new Response(JSON.stringify(url.includes('page=1') ? rows : []));
  }));
  Object.assign(payments, {
    info, account: { accountId: S.holder.accountId, keyHash: S.holder.keyHash, kind: 0, addressNetworkId: 0 },
    credential: { accountId: S.holder.accountId, keyHash: S.holder.keyHash, kind: 0, addressNetworkId: 0 },
    config: { l1ApiUrl: 'http://l1', forcedInboxAddress: S.forcedInbox.address,
      forcedInboxPolicyId: S.forcedInbox.policyId }, activity: [],
  });
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  localStorage.clear();
});

const wrap = () => render(<QueryClientProvider client={new QueryClient()}><ExitProofs /></QueryClientProvider>);

describe('the exit proofs panel', () => {
  it('saves for a wallet whose account is not registered (E19), complete, and keeps it in the browser', async () => {
    payments.api = api(false);
    wrap();
    await waitFor(() => expect(screen.getByTestId('exit-proofs-state').textContent).toMatch(/^saved at anchored height/));
    expect(screen.getByTestId('exit-proofs-state').getAttribute('data-complete')).toBe('true');
    expect(Object.keys(localStorage).some((key) => key.endsWith('.complete'))).toBe(true);
  });

  it('shows the set when the browser cannot keep it, and says to export it (E18)', async () => {
    payments.api = api(true);
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('quota'); });
    wrap();
    await waitFor(() => expect(screen.getByTestId('exit-proofs-kept').textContent).toMatch(/export it/));
    expect(screen.getByTestId('exit-proofs-state').textContent).toMatch(/^saved/);
    expect(screen.getByTestId('exit-proofs-export')).toBeTruthy();
  });

  it('shows a truncated plan as saved in part, with Retry', async () => {
    payments.api = api(true);
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify(Array.from({ length: 100 }, (_, i) => ({
      tx_hash: 'ef'.repeat(32), output_index: i, inline_datum: null, amount: [] }))))));
    wrap();
    await waitFor(() => expect(screen.getByTestId('exit-proofs-state').textContent).toMatch(/saved in part/));
    expect(screen.getByTestId('exit-proofs-retry')).toBeTruthy();
  });
});

describe('the target in exit mode (E9)', () => {
  it('is the frozen height and its block\'s root, never the latest anchor', async () => {
    const node = api(true);
    const target = await saveTarget(node as never, { ...info, exitMode: { frozen: true, frozenHeight: 900,
      txId: 'cc'.repeat(32), proof: {} } } as unknown as Info);
    expect(target).toMatchObject({ height: 900, stateRoot: S.anchor.stateRoot, frozen: true });
    expect(node.anchorCommitment).not.toHaveBeenCalled();
  });
});
