// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render as renderBare, screen, within } from '@testing-library/react';
import type { ReactElement } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { AccountView, Balance, ForcedTransferView } from '../lib/api';
import { accountIdBech32 } from '../lib/ids';
import { ACCOUNT, accountControls, CONTROLLED_USDM, INFO, USDM } from '../test/fixtures';
import { BalanceCard } from './Balances';
import { ForcedTransfers, HoldBanner, IssuerControls, KycLine } from './Controls';
import { ISSUER_VECTORS } from '../test/issuerVectors';
import { DeploymentPanel, LedgerPanel } from './Ledger';

const payments = vi.hoisted(() => ({
  api: { chainId: 'c' } as unknown, info: undefined as unknown,
  config: { exitAppUrl: 'https://exit.example/help' },
}));
vi.mock('../state', () => ({ usePayments: () => payments }));

afterEach(cleanup);

const render = (ui: ReactElement) => renderBare(<QueryClientProvider client={new QueryClient()}>{ui}
</QueryClientProvider>);

const proof = { keyHex: 'aa', valueHex: 'bb', height: 7, proofPath: '' };
const balance: Balance = { ...CONTROLLED_USDM, available: '5000000', minAdaCredit: '1500000', reserved: '0',
  reservedMinAda: '0', proof };
const view: AccountView = { accountId: ACCOUNT.accountId, committed: INFO.committed, registered: true,
  balances: [balance], proof };

describe('the gateway deployment panel (ADR-072 D8)', () => {
  const digest = 'ab'.repeat(32);

  it('shows readiness, this node\'s deposit offer and its manifest digest, with an exit link pinned to it', () => {
    payments.info = { ...INFO, gateway: { ready: true, unmet: {}, depositsOffered: true, roles: { owner: true },
      manifest: { digest, path: 'payments/deployment' } } };
    render(<DeploymentPanel info={payments.info as typeof INFO} />);
    expect(screen.getByTestId('gateway-ready').textContent).toBe('ready');
    expect(screen.getByTestId('gateway-deposits').textContent).toBe('this node offers deposits');
    expect(screen.getByTestId('manifest-digest').textContent).toContain(digest);
    expect(screen.getByTestId('manifest-exit-link').getAttribute('href'))
      .toBe(`https://exit.example/help?manifestPin=${digest}`);
  });

  it('says why this node offers no deposits yet, and that it serves no manifest', () => {
    const info = { ...INFO, gateway: { ready: false, unmet: { ['11'.repeat(32)]: ['NOT_BOOTSTRAPPED'] },
      depositsOffered: false, depositsNotOffered: 'reference scripts not verified', roles: null, manifest: null } };
    render(<DeploymentPanel info={info} />);
    expect(screen.getByTestId('gateway-ready').textContent).toBe('not ready');
    expect(screen.getByTestId('gateway-deposits-reason').textContent).toBe('reference scripts not verified');
    expect(screen.getByTestId('manifest-digest-none')).toBeTruthy();
    expect(screen.queryByTestId('manifest-exit-link')).toBeNull();
  });

  it('lists a gateway vault that is not ready without its proof, and says what it waits for', () => {
    const notReady = { ...INFO.vaults[0], ready: false, unmet: ['NOT_BOOTSTRAPPED'], address: undefined as never,
      proof: undefined, depositsEnabled: false };
    const info = { ...INFO, vaults: [notReady, ...INFO.vaults.slice(1)], gateway: { ready: false,
      unmet: { [notReady.vaultId]: ['NOT_BOOTSTRAPPED'] }, depositsOffered: true, roles: null, manifest: null } };
    payments.info = info;
    render(<LedgerPanel info={info} />);
    expect(screen.getByTestId('registry-not-ready').textContent).toMatch(/not ready yet\s*\(NOT_BOOTSTRAPPED\)/);
    expect(screen.getByTestId('gateway-ready').textContent).toBe('not ready');
  });

  it('shows nothing on a chain without a gateway plan', () => {
    render(<DeploymentPanel info={{ ...INFO, gateway: { ready: true, unmet: {}, depositsOffered: true, roles: null,
      manifest: null } }} />);
    expect(screen.queryByTestId('deployment')).toBeNull();
  });
});

describe('a controlled asset\'s balance card (ADR-066 D9)', () => {
  it('shows the issuer\'s powers in plain words and each authority\'s M-of-N', () => {
    payments.info = { ...INFO, vaults: [CONTROLLED_USDM] };
    render(<BalanceCard balance={balance} view={view} vault={CONTROLLED_USDM} controls={accountControls()} />);
    expect(screen.getByTestId('label-ISSUER_CONTROLLED')).toBeTruthy();
    expect(screen.getByTestId('control-labels').textContent).toBe(
      ' Issuer can freeze accounts Issuer can force transfers Issuer can pause transfers');
    const controls = screen.getByTestId('issuer-controls');
    expect(within(controls).getAllByTestId('m-of-n').map((node) => node.textContent))
      .toEqual(['2-of-3', '1-of-1', '2-of-2', '2-of-3']);
    expect(screen.queryByTestId('restriction-notice')).toBeNull();
  });

  it('shows a frozen account\'s badge, the refusal, and that deposits, forced withdrawal and exit still work', () => {
    render(<BalanceCard balance={balance} view={view} vault={CONTROLLED_USDM}
      controls={accountControls({ frozen: true, issuerPaused: true })} />);
    expect(screen.getByTestId('badge-frozen').textContent).toBe(' Frozen');
    expect(screen.getByTestId('badge-paused')).toBeTruthy();
    expect(screen.getByTestId('restriction-notice').textContent).toMatch(/frozen this account for this asset.*paused/);
    expect(screen.getByTestId('escape-note').textContent).toMatch(/never block deposits, forced withdrawals or exits/);
    expect(screen.getByTestId('exit-app-link').getAttribute('href')).toBe('https://exit.example/help');
  });

  it('links the exit app pinned to the node\'s deployment manifest (ADR-072 D8)', () => {
    const digest = 'ab'.repeat(32);
    payments.info = { ...INFO, gateway: { ready: true, unmet: {}, depositsOffered: true, roles: null,
      manifest: { digest, path: 'payments/deployment' } } };
    render(<HoldBanner view={accountControls({ held: true })} />);
    expect(screen.getByTestId('exit-app-link').getAttribute('href'))
      .toBe(`https://exit.example/help?manifestPin=${digest}`);
    payments.info = { ...INFO, gateway: undefined };
    cleanup();
    render(<HoldBanner view={accountControls({ held: true })} />);
    expect(screen.getByTestId('exit-app-link').getAttribute('href')).toBe('https://exit.example/help');
  });

  it('a hold covers the account, with its own banner', () => {
    render(<HoldBanner view={accountControls({ held: true })} />);
    expect(screen.getByTestId('account-held').textContent).toMatch(/members have put this account on hold \(decision 3/);
    expect(screen.getByTestId('escape-note')).toBeTruthy();
  });
});

describe('forced-transfer records', () => {
  it('lists a forced transfer out of the account with its counterparty, reason hash and proof', () => {
    const record: ForcedTransferView = { sequence: 0, vaultId: USDM.vaultId, asset: USDM.asset,
      commandId: 'ab'.repeat(32), from: ACCOUNT.accountId, to: 'cd'.repeat(28), amount: '25000000',
      reasonHash: '5e'.repeat(32), height: 42, proof };
    payments.info = { ...INFO, vaults: [CONTROLLED_USDM] };
    render(<ForcedTransfers accountId={ACCOUNT.accountId} info={{ ...INFO, vaults: [CONTROLLED_USDM] }}
      page={{ forcedTransfers: [record], committed: INFO.committed }} loading={false} />);
    const card = screen.getByTestId('forced-0');
    expect(within(card).getByTestId('forced-amount').textContent).toBe('−25 USDM');
    expect(card.textContent).toContain(accountIdBech32('cd'.repeat(28), 0).slice(0, 15));
    expect(card.textContent).toMatch(/only its hash is recorded/);
    expect(within(card).getByTestId('proof-verify')).toBeTruthy();
  });

  it('continues to older records with nextBefore (W9)', () => {
    const onStart = vi.fn();
    const record: ForcedTransferView = { sequence: 0, vaultId: USDM.vaultId, asset: USDM.asset,
      commandId: 'ab'.repeat(32), from: ACCOUNT.accountId, to: 'cd'.repeat(28), amount: '1', reasonHash: '5e'.repeat(32),
      height: 4, proof };
    render(<ForcedTransfers accountId={ACCOUNT.accountId} info={{ ...INFO, vaults: [CONTROLLED_USDM] }}
      page={{ forcedTransfers: [record], committed: INFO.committed, nextBefore: 40, complete: false }} loading={false}
      onStart={onStart} />);
    fireEvent.click(screen.getByTestId('forced-older'));
    expect(onStart).toHaveBeenCalledWith(40);
  });

  it('keeps an empty section and its continuation while older records remain (W9)', () => {
    const onStart = vi.fn();
    render(<ForcedTransfers accountId={ACCOUNT.accountId} info={INFO} page={{ forcedTransfers: [],
      committed: INFO.committed, nextBefore: 12, complete: false }} loading={false} hideEmpty onStart={onStart} />);
    expect(screen.getByTestId('forced-partial')).toBeTruthy();
    fireEvent.click(screen.getByTestId('forced-older'));
    expect(onStart).toHaveBeenCalledWith(12);
  });

  it('renders nothing in the activity feed until there is a record', () => {
    const { container } = render(<ForcedTransfers accountId={ACCOUNT.accountId} info={INFO}
      page={{ forcedTransfers: [], committed: INFO.committed }} loading={false} hideEmpty />);
    expect(container.textContent).toBe('');
  });
});

describe('the ledger panel', () => {
  it('lists a controlled asset\'s labels and authorities in the registry', () => {
    payments.info = { ...INFO, vaults: [CONTROLLED_USDM] };
    render(<LedgerPanel info={{ ...INFO, vaults: [CONTROLLED_USDM] }} />);
    const row = screen.getByTestId(`registry-${USDM.vaultId}`);
    expect(within(row).getByTestId('control-labels').textContent).toContain('Issuer can force transfers');
    expect(within(row).getByTestId('issuer-controls').textContent).toContain('admin 2-of-3');
  });
});

describe('KYC status per asset (ADR-066 D6a), from the domain API\'s real answers', () => {
  const r = ISSUER_VECTORS.responses;
  const usdm = r.info.vaults.find((vault) => vault.ticker === 'USDM')!;
  const eurc = r.info.vaults.find((vault) => vault.ticker === 'EURC')!;

  it('shows verified, by which verifier and until when', () => {
    render(<KycLine view={r.aliceKyc} vaultId={usdm.vaultId} />);
    const line = screen.getByTestId('kyc-line');
    expect(line.getAttribute('data-verified')).toBe('true');
    expect(screen.getByTestId('kyc-text').textContent).toBe(`KYC verified until ${new Date(4_102_444_800_000)
      .toLocaleDateString()}`);
    expect(line.textContent).toContain('by verifier');
    expect(line.textContent).toContain('no personal data');
  });

  it('shows what is missing where the asset requires KYC, and nothing for an asset without KYC', () => {
    render(<KycLine view={r.aliceKyc} vaultId={eurc.vaultId} />);
    expect(screen.getByTestId('kyc-text').textContent).toBe('Not KYC-verified: needed to send and receive this asset');
    cleanup();
    const { container } = render(<KycLine view={r.aliceKyc} vaultId={'01'.repeat(32)} />);
    expect(container.textContent).toBe('');
  });

  it('shows the ledger\'s KYC policy and the L1 KYC checks apart, from the controls view', () => {
    const controls = r.vaultControls.controls!;
    render(<IssuerControls controls={controls} />);
    expect(screen.getByTestId('kyc-ledger').textContent).toBe('to send and to receive');
    expect(screen.getByTestId('kyc-l1').textContent).toMatch(/^none/);
  });

  it('says when it was judged: at the committed block time', () => {
    render(<KycLine view={r.aliceKyc} vaultId={usdm.vaultId} />);
    expect(screen.getByTestId('kyc-line').textContent).toContain('Judged at the block time of height 3');
  });

  it('adds the CIP-113 exit note to a controlled token\'s restriction', () => {
    render(<BalanceCard balance={balance} view={view} vault={CONTROLLED_USDM} controls={accountControls({ frozen: true })} />);
    expect(screen.getByTestId('cip113-exit-note').textContent).toMatch(/issuer's own rules on Cardano/);
    expect(screen.getByTestId('escape-note').textContent).not.toMatch(/always works/);
  });

  it('lists the trusted verifiers whenever a KYC policy exists, even with both flags off (W13)', () => {
    const controls = { ...r.vaultControls.controls!, kyc: { ledgerRequireSender: false, ledgerRequireReceiver: false,
      l1Kyc: 'NONE' }, kycPolicy: { requireSender: false, requireReceiver: false, verifiers: ['ab'.repeat(28)] } };
    render(<IssuerControls controls={controls} />);
    expect(screen.getByTestId('kyc-ledger').textContent).toBe('not required');
    expect(screen.getByTestId('kyc-verifiers').textContent).toBe('ab'.repeat(28));
    cleanup();
  });

  it('lists the trusted verifiers in the trust label (W13)', () => {
    render(<IssuerControls controls={r.vaultControls.controls!} />);
    expect(screen.getAllByTestId('kyc-verifiers')[0].textContent).toContain(
      r.vaultControls.controls!.kycPolicy!.verifiers[0]);
  });

  it('says deposits credit only when the asset\'s status lets them (W10)', () => {
    render(<BalanceCard balance={{ ...balance, status: 'ISSUER_HOLD' }} view={view} vault={CONTROLLED_USDM}
      controls={accountControls({ frozen: true })} />);
    expect(screen.getByTestId('deposits-credit').textContent).toBe('The vault\'s status (ISSUER_HOLD) does not permit '
      + 'deposits now.');
    cleanup();
    render(<BalanceCard balance={balance} view={view} vault={CONTROLLED_USDM} controls={accountControls({ frozen: true })} />);
    expect(screen.getByTestId('deposits-credit').textContent).toBe('The vault\'s status permits deposits.');
    cleanup();
    // Exit mode credits nothing, whatever the status.
    payments.info = { ...INFO, vaults: [CONTROLLED_USDM], exitMode: { frozen: true, height: 9, proof } };
    render(<BalanceCard balance={balance} view={view} vault={CONTROLLED_USDM} controls={accountControls({ frozen: true })} />);
    expect(screen.getByTestId('deposits-credit').textContent).toBe('The ledger is in exit mode: it credits no deposit.');
    payments.info = { ...INFO, vaults: [CONTROLLED_USDM] };
  });
});
