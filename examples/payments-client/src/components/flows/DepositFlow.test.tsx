// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../../lib/api';
import { concat, encode, head } from '../../lib/cbor';
import { inputTicker } from '../../lib/display';
import { fromHex, toHex } from '../../lib/hex';
import { laneId } from '../../lib/lanes';
import type { Guidance } from '../../lib/recovery';
import { ACCOUNT, NEWT, OPEN_DOMAIN_ID, OPEN_INFO } from '../../test/fixtures';
import { DepositFlow, DepositTracker, MIN_ADA_HINTS, sheetOutcome, SUBTITLES } from './DepositFlow';

/** A wallet UTxO holding 2 ADA and 40 of a token the registry does not list (e3..e3.ONE). */
const tokenUtxo = toHex(concat(head(4, 2n), encode([fromHex('aa'.repeat(32)), 0]), head(4, 2n),
  encode(fromHex(ACCOUNT.addressHex)), head(4, 2n), encode(2_000_000), head(5, 1n), encode(fromHex('e3'.repeat(28))),
  head(5, 1n), encode(fromHex('4f4e45')), encode(40)));

const payments = vi.hoisted(() => ({ info: undefined as unknown, wallet: undefined as unknown, flow: vi.fn(),
  track: vi.fn(), api: undefined as unknown, account: { accountId: 'cd'.repeat(28) }, now: 0, config: undefined,
  record: (async () => ({ found: false })) as () => Promise<unknown> }));
vi.mock('../../state', () => ({
  usePayments: () => payments,
  useAccountView: () => ({ data: undefined }),
  depositQuery: (_api: unknown, _info: unknown, _item: unknown, point: string) => ({ queryKey: ['deposit', point],
    queryFn: () => payments.record(), retry: false }),
}));

afterEach(cleanup);

/** The sheet against a node whose deposit-instructions verdict is {@code verdict}. */
function open(verdict: (unit: string) => Promise<unknown>, info = OPEN_INFO) {
  payments.info = info;
  payments.api = { chainId: 'c', assetDepositInstructions: vi.fn(verdict) };
  payments.wallet = { key: 'w', name: 'W', changeAddress: fromHex(ACCOUNT.addressHex),
    api: { getUtxos: async () => [tokenUtxo] } };
  return render(<QueryClientProvider client={new QueryClient()}><DepositFlow onClose={() => {}} /></QueryClientProvider>);
}

/** The target of a unit: its lane id (every token in these tests is a lane or unlisted). */
const target = (unit: string) => laneId(OPEN_DOMAIN_ID, { policyId: unit.slice(0, 56), assetName: unit.slice(56) });
const credited = async (unit: string) => ({ vaultId: target(unit), resolution: 'LANE', outcome: 'CREDITED_IF_FITS',
  held: false, committed: OPEN_INFO.committed, warnings: [] });
const held = async (unit: string) => ({ vaultId: target(unit), resolution: 'UNLISTED', outcome: 'HELD', held: true,
  committed: OPEN_INFO.committed, warnings: ['HELD_UNTIL_LISTED: held until governance lists the token'] });

describe('the deposit sheet (ADR-065 D13): the node\'s verdict, never a local guess (W43)', () => {
  it('offers a token from the wallet that the registry does not list, with the node\'s held warning', async () => {
    open(held);
    const option = await screen.findByTestId('deposit-unlisted-option');
    expect(option.textContent).toMatch(/^ONE · policy e3e3e3…e3e3e3 · 40 in wallet · not listed/);
    fireEvent.change(screen.getByTestId('deposit-vault'), { target: { value: (option as HTMLOptionElement).value } });
    expect((await screen.findByTestId('deposit-held-warning')).textContent).toMatch(/HELD_UNTIL_LISTED/);
    expect(await screen.findByText(SUBTITLES.HELD)).toBeTruthy();
    expect(payments.api).toBeTruthy();
    const calls = (payments.api as { assetDepositInstructions: ReturnType<typeof vi.fn> }).assetDepositInstructions
      .mock.calls;
    expect(calls.at(-1)![0]).toBe('e3'.repeat(28) + '4f4e45');
  });

  it('promises credit only on the node\'s verdict, and nothing while it is read or when it refuses (W15, W39)',
    async () => {
      open(credited, { ...OPEN_INFO, vaults: [NEWT] });
      expect(screen.getByText(SUBTITLES.UNAVAILABLE)).toBeTruthy();
      expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
      expect(await screen.findByText(SUBTITLES.CREDITED)).toBeTruthy();
      expect(SUBTITLES.CREDITED).toMatch(/if the amount fits/);
      cleanup();
      open(async (unit) => {
        throw new ApiError(409, 'NEVER_CREDITED', 'the ledger would never credit this deposit',
          { error: 'NEVER_CREDITED', vaultId: target(unit), committed: OPEN_INFO.committed });
      }, { ...OPEN_INFO, vaults: [NEWT] });
      expect(await screen.findByText(SUBTITLES.NEVER)).toBeTruthy();
      expect(screen.getByTestId('deposit-held-warning').textContent).toMatch(/NEVER_CREDITED/);
      for (const text of [SUBTITLES.NEVER, MIN_ADA_HINTS.NEVER]) expect(text).not.toMatch(/credits it|becomes your/);
      fireEvent.change(screen.getByTestId('deposit-amount'), { target: { value: '1' } });
      expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
    });

  it('promises nothing on a verdict for another target, or of an unknown kind (W54)', async () => {
    for (const verdict of [async (unit: string) => ({ ...(await credited(unit)), vaultId: 'ab'.repeat(32) }),
      async (unit: string) => ({ ...(await credited(unit)), outcome: 'MAYBE' })]) {
      open(verdict, { ...OPEN_INFO, vaults: [NEWT] });
      expect(await screen.findByTestId('deposit-verdict-error')).toBeTruthy();
      expect(screen.getByText(SUBTITLES.UNAVAILABLE)).toBeTruthy();
      expect(screen.queryByText(SUBTITLES.CREDITED)).toBeNull();
      cleanup();
    }
  });

  it('shows a pre-target refusal as definitive, with its message and no retry (A25)', async () => {
    for (const code of ['ACCOUNT_NOT_REGISTERED', 'UNSUPPORTED_ADDRESS', 'WRONG_NETWORK', 'PROGRAMMABLE_VAULT',
      'DATUM_TOO_LARGE', 'UNLISTED_ASSET', 'UNKNOWN_VAULT']) {
      const verdict = vi.fn(async () => {
        throw new ApiError(code === 'UNLISTED_ASSET' ? 404 : 409, code, `no: ${code}`);
      });
      open(verdict, { ...OPEN_INFO, vaults: [NEWT] });
      expect(await screen.findByText(SUBTITLES.REFUSED)).toBeTruthy();
      expect(screen.getByTestId('deposit-held-warning').textContent).toContain(`${code}: no: ${code}`);
      expect(screen.queryByTestId('deposit-verdict-error')).toBeNull();
      expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
      cleanup();
    }
  });

  it('shows a failed verdict read with Retry, and reads again (A23)', async () => {
    let fail = true;
    open(async (unit) => {
      if (fail) throw new Error('connection reset');
      return credited(unit);
    }, { ...OPEN_INFO, vaults: [NEWT] });
    expect((await screen.findByTestId('deposit-verdict-error')).textContent).toMatch(/connection reset/);
    fail = false;
    fireEvent.click(screen.getByTestId('deposit-verdict-retry'));
    expect(await screen.findByText(SUBTITLES.CREDITED)).toBeTruthy();
    expect(screen.queryByTestId('deposit-verdict-error')).toBeNull();
  });

  it('lists no unlisted tokens on a chain without an open vault, and refuses in exit mode', async () => {
    open(credited, { ...OPEN_INFO, openVault: null, exitMode: { frozen: true, proof: NEWT.proof! } });
    expect(screen.queryByTestId('deposit-unlisted-option')).toBeNull();
    expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByText(/recorded exit mode/)).toBeTruthy();
  });

  it('says why a gateway vault takes no deposit here, and shows the manifest with a pinned exit link (ADR-072 D8)',
    async () => {
      const digest = 'ab'.repeat(32);
      const gateway = { ready: true, unmet: {}, depositsOffered: false,
        depositsNotOffered: 'reference scripts not verified', roles: null,
        manifest: { digest, path: 'payments/deployment' } };
      payments.config = { exitAppUrl: 'https://exit.example/' } as never;
      open(credited, { ...OPEN_INFO, gateway, vaults: [{ ...NEWT, ready: true, depositsEnabled: false }] });
      expect((await screen.findByTestId('deposit-unavailable')).textContent)
        .toBe('This node does not offer deposits yet: reference scripts not verified.');
      expect(screen.getByTestId('deposit-manifest').textContent).toContain(digest.slice(0, 10));
      expect(screen.getByTestId('deposit-exit-link').getAttribute('href'))
        .toBe(`https://exit.example/?manifestPin=${digest}`);
      expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
      payments.config = undefined;
    });

  it('maps the verdict to the sheet\'s outcome', () => {
    expect(sheetOutcome(undefined, false)).toBe('UNAVAILABLE');
    expect(sheetOutcome({ instructions: { outcome: 'HELD' } as never }, true)).toBe('UNAVAILABLE');
    expect(sheetOutcome({ instructions: { outcome: 'HELD' } as never }, false)).toBe('HELD');
    expect(sheetOutcome({ instructions: { outcome: 'CREDITED_IF_FITS' } as never }, false)).toBe('CREDITED');
    expect(sheetOutcome({ refused: new ApiError(409, 'EXIT_MODE', 'x') }, false)).toBe('NEVER');
    expect(sheetOutcome({ refused: new ApiError(409, 'ACCOUNT_NOT_REGISTERED', 'x') }, false)).toBe('REFUSED');
  });

  it('never shows a bare lane ticker as an amount suffix (W17)', () => {
    expect(inputTicker(NEWT)).toBe('');
    expect(inputTicker(OPEN_INFO.vaults[1])).toBe('USDM');
  });
});

describe('the deposit tracker (W53, A22)', () => {
  const item = { vaultId: NEWT.vaultId, txId: 'c1'.repeat(32), outputIndex: 0, label: '10 NEWT', submittedAtMs: 0 };
  const credit = { status: 'CREDITED', reason: 'NONE', creditedAmount: '1000', height: 9 };
  const exit: Guidance = { mode: 'EXIT', options: [{ action: 'BALANCE_EXIT', when: 'NOW' }], refundNeeds: null,
    anchorHeight: null, note: null };
  const frozen = { ...OPEN_INFO, committed: { height: 60, stateRoot: '3e'.repeat(32) },
    exitMode: { frozen: true, frozenHeight: 50, height: 60, proof: NEWT.proof! } };
  const tracker = () => <DepositTracker item={item} testId="deposit-state" />;

  it('shows the node\'s guidance for a credited record too, only at the current point', async () => {
    payments.api = { chainId: 'c' };
    payments.info = frozen;
    payments.record = async () => ({ found: true, deposit: credit, recovery: exit, committed: frozen.committed });
    const client = new QueryClient();
    const view = render(<QueryClientProvider client={client}>{tracker()}</QueryClientProvider>);
    await waitFor(() => expect(screen.getByTestId('deposit-recovery').textContent).toMatch(/BalanceExit/));
    expect(screen.getByTestId('deposit-state').textContent).toMatch(/^CREDITED/);
    // A new point: the credit stays shown, its guidance is re-read, and a failed re-read is never "not found".
    payments.info = { ...frozen, committed: { height: 61, stateRoot: '3f'.repeat(32) } };
    payments.record = async () => { throw new Error('connection reset'); };
    view.rerender(<QueryClientProvider client={client}>{tracker()}</QueryClientProvider>);
    await waitFor(() => expect(screen.getByTestId('deposit-recovery').textContent).toMatch(/re-read failed/));
    expect(screen.getByTestId('deposit-state').textContent).toMatch(/^CREDITED/);
  });
});
