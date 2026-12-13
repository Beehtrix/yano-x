// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import type { AppConfig } from './lib/config';
import { documentPin, manifestPin } from './lib/deployment';
import { fromHex, toHex } from './lib/hex';
import { txIdOf } from './lib/witness';
import { bareCollateral, build, discovery, fakeWalletData, installFakeWallet, manifest, status, VAULT_ID }
  from './test/scenario';
import { FAKE_VKEY } from './test/txfixture';

type Call = { path: string; body: Record<string, unknown> | null };
let calls: Call[] = [];

function mockBuilder(): void {
  calls = [];
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const path = String(url);
    const body = init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null;
    calls.push({ path, body });
    const now = Date.now();
    const json = (data: unknown, code = 200) => new Response(JSON.stringify(data), { status: code });
    if (path === '/api/manifest') return json(manifest());
    if (path === '/api/status') return json(status(now));
    if (path === '/api/discover') return json(discovery(now));
    if (path === '/api/build') return json(build(body!.action as { claimId?: unknown; kind?: unknown }, now));
    if (path === '/api/submit') return json({ txId: txIdOf(fromHex(String(body!.signedTxCborHex))) });
    if (path.startsWith('/api/tx/')) return json({ confirmed: true, slot: 123 });
    return json({ error: { code: 'NOT_FOUND', message: path } }, 404);
  }));
}

function renderApp(config: Partial<AppConfig> = {}) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}>
    <App initialConfig={{ builderUrl: '', builderSource: 'file', maxFeeLovelace: 10_000_000n, ...config }} />
  </QueryClientProvider>);
}

async function connect(): Promise<void> {
  const button = await screen.findByTestId('connect-wallet');
  await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  fireEvent.click(button);
  fireEvent.click(await screen.findByTestId('wallet-fakewallet'));
  await screen.findByTestId('wallet-connected');
}

function walletGlobals() {
  return window as unknown as { __signed: string[]; __submitted: string[] };
}

beforeEach(() => mockBuilder());
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  delete (window as { cardano?: unknown }).cardano;
});

describe('the exit app', () => {
  it('shows the deployment, its mode and the trust label before a wallet connects', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    expect((await screen.findByTestId('mode-banner')).getAttribute('data-mode')).toBe('NORMAL');
    expect(screen.getByTestId('deployment').textContent).toMatch(/exit-demo/);
    expect(screen.getByTestId('trust').textContent).toMatch(/FEDERATED_COSIGNED_WITH_ESCAPE_HATCH/);
    // ADR-059 D8g §9 (r28): the data-availability field, from the pinned manifest, and this builder's proof sources.
    const da = await screen.findByTestId('data-availability');
    expect(da.getAttribute('data-label')).toBe('PUBLISHED');
    expect(da.textContent).toMatch(/every operator gone/);
    expect(screen.getByTestId('proof-sources').textContent).toMatch(/published data rebuilt from L1/);
    expect(screen.getByTestId('triggers').textContent).toMatch(/stale anchor/);
  });

  it('connects, discovers, checks, signs, submits and follows an exit to confirmation', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    const card = await screen.findByTestId('exit-claim-1');
    expect(within(card).getByTestId('exit-amount').textContent).toBe('10 ADA');
    expect(screen.getByTestId('exit-claim-later').textContent).toMatch(/ready in 1 h 30 min|ready in 1 h 29 min/);
    expect(screen.getByTestId('exit-deposit-1').textContent).toMatch(/load a snapshot/);
    const discover = calls.find((c) => c.path === '/api/discover')!;
    expect(discover.body!.addresses).toContain(fakeWalletData().changeAddress);

    fireEvent.click(within(card).getByTestId('exit-act'));
    const sign = await screen.findByTestId('sheet-sign');
    // The builder's real summary shape ({kind, mode, height, vault, ...}) is shown as text, never as a React child.
    expect(screen.getByTestId('builder-summary').textContent).toContain('kind: EXIT_CLAIM · mode: NORMAL · '
      + `height: 42 · vault: {"kind":"DEDICATED","index":0,"unit":"lovelace","vaultId":"${VAULT_ID}"}`);
    fireEvent.click(sign);
    const tx = await screen.findByTestId('tx-status');
    await waitFor(() => expect(tx.getAttribute('data-confirmed')).toBe('true'));
    const built = calls.find((c) => c.path === '/api/build')!;
    expect(built.body!.wallet).toMatchObject({ changeAddress: fakeWalletData().changeAddress });
    expect((built.body!.wallet as Record<string, unknown>).collateral).toBeUndefined();
    const { __signed, __submitted } = walletGlobals();
    expect(__signed).toHaveLength(1);
    expect(__submitted).toHaveLength(1);
    expect(__submitted[0]).toContain(toHex(FAKE_VKEY));
  });

  it('refuses a tampered transaction and never asks the wallet to sign it', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    fireEvent.click(within(await screen.findByTestId('exit-claim-evil')).getByTestId('exit-act'));
    expect((await screen.findByTestId('refused')).textContent).toMatch(/not sent to your wallet/);
    expect(screen.getByTestId('rule-outputs').getAttribute('data-ok')).toBe('false');
    expect(screen.queryByTestId('sheet-sign')).toBeNull();
    expect(walletGlobals().__signed).toHaveLength(0);
  });

  it('refuses a wallet on another network', async () => {
    installFakeWallet({ ...fakeWalletData(), networkId: 1 });
    renderApp();
    const button = await screen.findByTestId('connect-wallet');
    await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
    fireEvent.click(button);
    fireEvent.click(await screen.findByTestId('wallet-fakewallet'));
    expect((await screen.findByTestId('wallet-error')).textContent).toMatch(/network id 1.*network id 0/);
  });

  it('sends a loaded snapshot with discovery and submits through the builder when the wallet cannot', async () => {
    installFakeWallet({ ...fakeWalletData(), submitFails: true });
    renderApp();
    await connect();
    const file = new File([JSON.stringify({ version: 1, height: 42, mode: 'EXIT', proofs: [], claims: [] })],
      'snapshot.json', { type: 'application/json' });
    fireEvent.change(await screen.findByTestId('snapshot-file'), { target: { files: [file] } });
    expect((await screen.findByTestId('snapshot-loaded')).textContent).toMatch(/height 42/);
    await waitFor(() => expect(calls.some((c) => c.path === '/api/discover' && c.body?.snapshot)).toBe(true));
    fireEvent.click(within(await screen.findByTestId('exit-claim-1')).getByTestId('exit-act'));
    fireEvent.click(await screen.findByTestId('sheet-sign'));
    expect((await screen.findByTestId('tx-status')).textContent).toMatch(/the builder \(the wallet could not/);
    expect(calls.find((c) => c.path === '/api/build')!.body!.snapshot).toMatchObject({ height: 42 });
    expect(calls.some((c) => c.path === '/api/submit')).toBe(true);
  });

  it('reviews a forced withdrawal whose inbox datum is exactly what the user entered', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    fireEvent.change(await screen.findByTestId('forced-vault'), { target: { value: VAULT_ID } });
    fireEvent.change(screen.getByTestId('forced-amount'), { target: { value: '2500000' } });
    fireEvent.click(screen.getByTestId('forced-submit'));
    await screen.findByTestId('sheet-sign');
    expect(screen.getByTestId('builder-summary').textContent).toContain('kind: FORCED_WITHDRAW · mode: NORMAL');
    expect(screen.getByTestId('rule-request').getAttribute('data-ok')).toBe('true');
    expect(screen.getByTestId('rule-mint').getAttribute('data-ok')).toBe('true');
    const action = calls.find((c) => c.path === '/api/build')!.body!.action as Record<string, unknown>;
    expect(action).toMatchObject({ kind: 'FORCED_WITHDRAW', vaultId: VAULT_ID, amount: '2500000',
      recipient: fakeWalletData().changeAddress });
  });

  it('shows the served manifest\'s pin and refuses a builder serving another manifest than the site pins', async () => {
    installFakeWallet(fakeWalletData());
    renderApp({ manifestPin: manifestPin(manifest()) });
    expect((await screen.findByTestId('manifest-pin')).getAttribute('data-pinned')).toBe('true');
    cleanup();
    renderApp({ manifestPin: 'ab'.repeat(32) });
    expect((await screen.findByTestId('pin-mismatch')).textContent).toContain(manifestPin(manifest()));
    expect(screen.queryByTestId('deployment')).toBeNull();
    expect(screen.getByTestId('connect-wallet').hasAttribute('disabled')).toBe(true);
  });

  it('refuses a builder serving another manifest than the link\'s pin, and accepts the one it names', async () => {
    installFakeWallet(fakeWalletData());
    renderApp({ linkPin: documentPin(manifest()) });
    await screen.findByTestId('deployment');
    expect(screen.queryByTestId('link-pin-mismatch')).toBeNull();
    const digest = screen.getByTestId('manifest-node-digest');
    expect(digest.textContent).toContain(documentPin(manifest()));
    expect(digest.getAttribute('data-link-pinned')).toBe('true');
    cleanup();
    renderApp({ linkPin: 'cd'.repeat(32) });
    const refusal = await screen.findByTestId('link-pin-mismatch');
    expect(refusal.textContent).toMatch(/different manifest than\s+the link expects/);
    expect(refusal.textContent).toContain(documentPin(manifest()));
    expect(screen.queryByTestId('deployment')).toBeNull();
    expect(screen.getByTestId('connect-wallet').hasAttribute('disabled')).toBe(true);
    cleanup();
    // The site's pin is checked first; a link pin cannot lift its refusal.
    renderApp({ manifestPin: 'ab'.repeat(32), linkPin: documentPin(manifest()) });
    await screen.findByTestId('pin-mismatch');
    expect(screen.queryByTestId('deployment')).toBeNull();
  });

  it('warns about a saved builder and an ignored ?builder= link when the site pins no manifest', async () => {
    installFakeWallet(fakeWalletData());
    renderApp({ builderSource: 'saved', ignoredBuilderUrl: 'https://evil.example' });
    expect((await screen.findByTestId('builder-override-warning')).textContent).toMatch(/pins\s+no deployment/);
    expect(screen.getByTestId('builder-url-ignored').textContent).toContain('https://evil.example');
    cleanup();
    renderApp({ builderSource: 'url', manifestPin: manifestPin(manifest()) });
    await screen.findByTestId('deployment');
    expect(screen.queryByTestId('builder-override-warning')).toBeNull();
  });

  it('shows an error and nothing that can build or sign when exit-app.json does not load (item 32)', async () => {
    installFakeWallet(fakeWalletData());
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(<QueryClientProvider client={client}><App /></QueryClientProvider>);
    expect((await screen.findByTestId('config-error')).textContent)
      .toMatch(/exit-app\.json could not be loaded \(HTTP 404\)/);
    expect(screen.getByTestId('config-reload')).toBeTruthy();
    expect(screen.queryByTestId('connect-wallet')).toBeNull();
    expect(screen.queryByTestId('builder-url')).toBeNull();
    expect(calls.some((c) => c.path.startsWith('/api/'))).toBe(false);
  });

  it('shows the collateral at risk when the build names no total collateral and no return (item 42)', async () => {
    const mocked = fetch;
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => String(url) === '/api/build'
      ? new Response(JSON.stringify(bareCollateral(Date.now())), { status: 200 }) : mocked(url, init)));
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    fireEvent.click(within(await screen.findByTestId('exit-claim-1')).getByTestId('exit-act'));
    await screen.findByTestId('sheet-sign');
    expect(screen.getByTestId('review-facts').textContent).toMatch(/Collateral at risk\s*5 ADA \(only if a script/);
  });

  it('sends entered claim ids with discovery', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    const id = 'c1'.repeat(32);
    const field = await screen.findByTestId('claim-ids');
    fireEvent.change(field, { target: { value: id } });
    fireEvent.blur(field);
    await waitFor(() => expect(calls.some((c) => c.path === '/api/discover'
      && JSON.stringify(c.body?.claimIds) === JSON.stringify([id]))).toBe(true));
  });
});
