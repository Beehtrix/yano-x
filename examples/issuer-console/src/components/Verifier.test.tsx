// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fromHex, toHex } from '../lib/hex';
import { ApiError, type KycEntryView } from '../lib/api';
import { encode } from '../lib/cbor';
import { encodeAttestationBody, kycKeyHex } from '../lib/kyc';
import { INFO } from '../test/fixtures';
import { signDataWith } from '../test/testWallet';
import { V } from '../test/vectors';
import { VerifierPage } from './Verifier';

const W3 = V.wallets[2];
const ACCOUNT = '11'.repeat(28);
const api = {
  chainId: 'c',
  kycVerifiers: vi.fn(async () => ({ verifiers: [{ verifier: W3.keyHash, knownSinceHeight: 1, trustedBy: ['v'] }],
    nextBefore: null })),
  account: vi.fn(async (id: string) => ({ accountId: id, committed: INFO.committed, registered: true, balances: [] })),
  kycEntry: vi.fn(async (_account: string, _verifier: string): Promise<KycEntryView> => {
    throw new ApiError(404, 'KYC_ENTRY_NOT_FOUND', 'none');
  }),
  encodeAttestation: vi.fn(async (request: { account: string; verifier: string; seq: string; issuedAtMs: string;
    expiresAtMs: string; claimsHash: string }) => ({ revocation: false, bodyHex: toHex(encodeAttestationBody({
    domainId: INFO.domainId!, account: request.account, verifier: request.verifier, seq: BigInt(request.seq),
    issuedAtMs: BigInt(request.issuedAtMs), expiresAtMs: BigInt(request.expiresAtMs), claimsHash: request.claimsHash
  })) })),
};
const state = vi.hoisted(() => ({ api: undefined as unknown, info: undefined as unknown, wallets: [] as unknown[],
  rescanWallets: () => {}, walletSdkError: null }));
vi.mock('../state', () => ({ useConsole: () => state }));

/** A CIP-30 wallet whose signData waits until the test releases it: a prompt left open. */
let release: () => void = () => {};
/** A stored entry for (ACCOUNT, W3) as kyc/entries answers it, with its proven value. */
function entry(seq: bigint, trustedBy: string[]): KycEntryView {
  return { accountId: ACCOUNT, verifier: W3.keyHash, committed: INFO.committed, seq: Number(seq), issuedAtMs: 1,
    expiresAtMs: 4_102_444_800_000, claimsHash: 'c1'.repeat(32), revoked: false, verifierKnown: true,
    verifierTrusted: trustedBy.length > 0, trustedBy, proof: { keyHex: kycKeyHex(ACCOUNT, W3.keyHash),
      valueHex: toHex(encode([1, fromHex(ACCOUNT), fromHex(W3.keyHash), seq, 1n, 4_102_444_800_000n,
        fromHex('c1'.repeat(32))])), height: 7, proofPath: '' } };
}

beforeEach(() => {
  api.kycEntry.mockReset().mockImplementation(async () => { throw new ApiError(404, 'KYC_ENTRY_NOT_FOUND', 'none'); });
  api.kycVerifiers.mockReset().mockImplementation(async () => ({ verifiers: [{ verifier: W3.keyHash,
    knownSinceHeight: 1, trustedBy: ['v'] }], nextBefore: null }));
  state.api = api;
  state.info = INFO;
  state.wallets = [{ key: 'verifier', name: 'Verifier Wallet', icon: '' }];
  (window as unknown as { cardano: unknown }).cardano = { verifier: { name: 'Verifier Wallet', enable: async () => ({
    getNetworkId: async () => 0, getUsedAddresses: async () => [W3.address], getChangeAddress: async () => W3.address,
    getRewardAddresses: async () => [],
    signData: async (_address: string, payloadHex: string) => {
      await new Promise<void>((resolve) => { release = resolve; });
      return signDataWith(W3, fromHex(payloadHex));
    },
  }) } };
});
afterEach(cleanup);

async function openPage() {
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <VerifierPage /></QueryClientProvider>);
  fireEvent.click(screen.getByTestId('verifier-connect'));
  fireEvent.click(await screen.findByTestId('wallet-verifier'));
  await screen.findByTestId('verifier-key');
  fireEvent.change(screen.getByTestId('verifier-account'), { target: { value: ACCOUNT } });
  fireEvent.change(screen.getByTestId('verifier-notes'), { target: { value: 'checked' } });
}

describe('the verifier page\'s stored entry (W3, kyc/entries)', () => {
  it('shows an untrusted-but-known verifier\'s entry after trust is removed, and proposes its next seq', async () => {
    const big = (1n << 60n) + 5n;
    api.kycVerifiers.mockImplementation(async () => ({ verifiers: [{ verifier: W3.keyHash, knownSinceHeight: 1,
      trustedBy: [] }], nextBefore: null }));
    api.kycEntry.mockImplementation(async () => entry(big, []));
    await openPage();
    await waitFor(() => expect(screen.getByTestId('verifier-stored').textContent).toContain(`seq ${big}`));
    expect(screen.getByTestId('verifier-stored').textContent).toMatch(/no asset trusts this verifier now/);
    expect((screen.getByTestId('verifier-seq') as HTMLInputElement).placeholder).toBe((big + 1n).toString());
    // An untrusted verifier may update its existing entry: review is allowed.
    await waitFor(() => expect((screen.getByTestId('verifier-encode') as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId('verifier-seq'), { target: { value: big.toString() } });
    expect(screen.getByTestId('verifier-problem').textContent).toMatch(/STALE_SEQ/);
  });

  it('refuses to create a pair for an untrusted verifier with nothing stored (404)', async () => {
    api.kycVerifiers.mockImplementation(async () => ({ verifiers: [{ verifier: W3.keyHash, knownSinceHeight: 1,
      trustedBy: [] }], nextBefore: null }));
    await openPage();
    await waitFor(() => expect(screen.getByTestId('verifier-problem').textContent).toMatch(/UNTRUSTED_VERIFIER/));
    expect(screen.getByTestId('verifier-stored').textContent).toBe('Nothing stored from this verifier for the account '
      + 'yet.');
  });

  it('asks for seq only when the entry cannot be read', async () => {
    api.kycEntry.mockImplementation(async () => { throw new ApiError(503, 'BUSY', 'try again'); });
    await openPage();
    await waitFor(() => expect(screen.getByTestId('verifier-problem').textContent)
      .toMatch(/Cannot read the stored entry.*enter seq yourself/));
    expect((screen.getByTestId('verifier-seq') as HTMLInputElement).placeholder).toBe('required');
    fireEvent.change(screen.getByTestId('verifier-seq'), { target: { value: '9' } });
    await waitFor(() => expect((screen.getByTestId('verifier-encode') as HTMLButtonElement).disabled).toBe(false));
  });
});

describe('the verifier page (X1)', () => {
  it('discards a signature for a body that changed during the prompt, and keeps Encode disabled meanwhile', async () => {
    render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <VerifierPage /></QueryClientProvider>);
    fireEvent.click(screen.getByTestId('verifier-connect'));
    fireEvent.click(await screen.findByTestId('wallet-verifier'));
    await screen.findByTestId('verifier-key');
    fireEvent.change(screen.getByTestId('verifier-account'), { target: { value: ACCOUNT } });
    fireEvent.change(screen.getByTestId('verifier-notes'), { target: { value: 'checked' } });
    await waitFor(() => expect((screen.getByTestId('verifier-encode') as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId('verifier-encode'));
    fireEvent.click(await screen.findByTestId('verifier-sign'));
    // The prompt is open: Encode is disabled.
    await waitFor(() => expect((screen.getByTestId('verifier-encode') as HTMLButtonElement).disabled).toBe(true));
    // A signed field changes while the wallet is still signing: the review is dropped.
    fireEvent.change(screen.getByTestId('verifier-notes'), { target: { value: 'checked again' } });
    await waitFor(() => expect(screen.queryByTestId('attestation-review')).toBeNull());
    release();
    await waitFor(() => expect(screen.getByTestId('verifier-error').textContent).toMatch(/changed while the wallet/));
    expect(screen.queryByTestId('verifier-submit')).toBeNull();
  });
});
