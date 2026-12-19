// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactElement } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fromHex } from '../lib/hex';
import { accountIdBech32 } from '../lib/ids';
import { addSignatures, exportRequest, newRequest, type SigningRequest } from '../lib/signing';
import { INFO, W1, W2 } from '../test/fixtures';
import { signDataWith } from '../test/testWallet';
import { V } from '../test/vectors';
import { SigningSession } from './Session';

const state = vi.hoisted(() => ({
  info: undefined as unknown, api: { chainId: 'c', issuerReceipt: () => new Promise(() => {}) } as unknown,
  session: null as unknown, setSession: (() => {}) as (request: unknown) => void, wallets: [], rescanWallets: () => {},
  walletSdkError: null, remember: () => {}, now: 0, history: [],
}));
vi.mock('../state', () => ({ useConsole: () => state }));

afterEach(cleanup);

function renderUi(ui: ReactElement) {
  return render(<QueryClientProvider client={new QueryClient()}>{ui}</QueryClientProvider>);
}

/** The vectors' FreezeAccount body, re-dated so it has not expired. */
async function request(...keys: typeof V.wallets): Promise<SigningRequest> {
  const base = newRequest(INFO.chainId, 0, V.signed.body, 'case 42');
  const entries = await Promise.all(keys.map(async (key) => {
    const result = await signDataWith(key, fromHex(V.signed.body));
    return { keyHash: key.keyHash, coseSign1Hex: result.signature, coseKeyHex: result.key };
  }));
  return (await addSignatures(base, entries, 0)).request;
}

beforeEach(() => {
  state.info = INFO;
  state.now = V.notAfterMs - 120_000;
});

describe('the signing session', () => {
  it('shows exactly what is signed, decoded from the body: account (bech32 and hex), reason hash, expiry', async () => {
    renderUi(<SigningSession request={await request()} />);
    const facts = screen.getByTestId('command-facts');
    expect(within(facts).getByTestId('fact-action').textContent).toBe('Freeze account');
    expect(within(facts).getByTestId('fact-account').getAttribute('data-bech32')).toBe(accountIdBech32('11'.repeat(28), 0));
    expect(within(facts).getByTestId('fact-account').textContent).toContain('11'.repeat(28));
    expect(within(facts).getByTestId('fact-reason-hash').textContent).toBe(V.reasonHash);
    expect(within(facts).getByTestId('fact-expiry').textContent).toContain('in 2m 00s');
    expect(within(facts).getByTestId('fact-domain').textContent).toBe('this chain');
    expect(screen.getByTestId('body-hex').textContent).toBe(V.signed.body);
  });

  it('tracks which admin keys signed and turns on submit once the threshold is met', async () => {
    const { rerender } = renderUi(<SigningSession request={await request(W1)} />);
    expect(screen.getByTestId('threshold-status').getAttribute('data-met')).toBe('false');
    expect(screen.getByTestId(`key-${W1.keyHash}`).getAttribute('data-signed')).toBe('true');
    expect(screen.getByTestId(`key-${W2.keyHash}`).getAttribute('data-signed')).toBe('false');
    expect((screen.getByTestId('submit') as HTMLButtonElement).disabled).toBe(true);
    const both = await request(W1, W2);
    rerender(<QueryClientProvider client={new QueryClient()}><SigningSession request={both} /></QueryClientProvider>);
    // The fixture's freezer is 1-of-1 (wallet 3), so the admin path is the one met.
    expect(screen.getByTestId('path-1').textContent).toContain('2 of 2 needed');
    expect(screen.getByTestId('threshold-status').getAttribute('data-met')).toBe('true');
    expect((screen.getByTestId('submit') as HTMLButtonElement).disabled).toBe(false);
  });

  it('refuses to go on once the command has expired', async () => {
    state.now = V.notAfterMs + 1;
    renderUi(<SigningSession request={await request(W1, W2)} />);
    expect(screen.getByTestId('session-expired')).toBeTruthy();
    expect((screen.getByTestId('submit') as HTMLButtonElement).disabled).toBe(true);
  });

  it('exports the request with or without the reason text, and merges a co-signer\'s copy', async () => {
    const mine = await request(W1);
    const setSession = vi.fn();
    state.session = mine;
    state.setSession = setSession;
    renderUi(<SigningSession request={mine} />);
    expect(JSON.parse((screen.getByTestId('export-text') as HTMLTextAreaElement).value).reasonText).toBe('case 42');
    const theirs = await request(W2);
    const panel = screen.getByTestId('import-merge');
    fireEvent.change(within(panel).getByTestId('import-text'), { target: { value: exportRequest(theirs) } });
    fireEvent.click(within(panel).getByTestId('import-go'));
    await waitFor(() => expect(setSession).toHaveBeenCalled());
    // The merge is an update of the latest session (V5).
    const update = setSession.mock.calls[0][0] as (latest: SigningRequest | null) => SigningRequest | null;
    expect(update(mine)!.signatures.map((entry) => entry.keyHash)).toEqual([W1.keyHash, W2.keyHash]);
    expect(screen.getByTestId('import-result').textContent).toBe('Added 1 signature(s).');
  });

  it('refuses to open or merge a request bound to another chain\'s domain or network', async () => {
    const mine = await request(W1);
    const setSession = vi.fn();
    state.session = mine;
    state.setSession = setSession;
    renderUi(<SigningSession request={mine} />);
    const panel = screen.getByTestId('import-merge');
    const otherNetwork = { ...JSON.parse(exportRequest(mine)), addressNetworkId: 1 };
    fireEvent.change(within(panel).getByTestId('import-text'), { target: { value: JSON.stringify(otherNetwork) } });
    fireEvent.click(within(panel).getByTestId('import-go'));
    await waitFor(() => expect(screen.getByTestId('import-result').textContent).toMatch(/address network 1/));
    state.info = { ...INFO, domainId: '00'.repeat(32) };
    fireEvent.change(within(panel).getByTestId('import-text'), { target: { value: exportRequest(mine) } });
    fireEvent.click(within(panel).getByTestId('import-go'));
    await waitFor(() => expect(screen.getByTestId('import-result').textContent).toMatch(/another chain's domain/));
    expect(setSession).not.toHaveBeenCalled();
  });
});
