// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ISSUER_VECTORS } from '../test/issuerVectors';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import type { Info } from '../lib/api';
import { TrustPanel } from './Ledger';
import { ReceiptProof } from './ReceiptProof';

const payments = vi.hoisted(() => ({
  api: { chainId: 'payments-1' } as unknown, config: { explorerTxUrl: 'https://l1.example/tx/{tx}' } as unknown,
}));
vi.mock('../state', () => ({ usePayments: () => payments }));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

const clone = <T,>(value: T): T => JSON.parse(JSON.stringify(value)) as T;

describe('Verify receipt and Save proof (ADR-059 D14)', () => {
  it('shows the verified record, says the root is the node\'s without an L1 check, and saves the proof', async () => {
    const entry = V.receipts[5];
    render(<ReceiptProof intentId={entry.intentId} source={V.source} view={entry.response} />);
    expect(screen.queryByTestId('receipt-save')).toBeNull();
    fireEvent.click(screen.getByTestId('receipt-verify'));
    const verdict = await screen.findByTestId('receipt-verdict');
    expect(verdict.textContent).toMatch(/^Proof valid — root reported by node\. Proof valid in this browser: rejected/);
    expect(verdict.getAttribute('data-authority')).toBe('node');
    expect(screen.getByTestId('receipt-root-kind').getAttribute('data-kind')).toBe('anchored');
    expect(screen.getByTestId('receipt-root').textContent).toMatch(/has not read that anchor on L1/);
    expect(screen.getByTestId('receipt-anchor-link').getAttribute('href')).toBe(`https://l1.example/tx/${V.anchorTx}`);
    expect(screen.getByTestId('receipt-body').textContent).toContain(entry.receipt.reason);
    const created: Blob[] = [];
    URL.createObjectURL = vi.fn((blob: Blob) => { created.push(blob); return 'blob:x'; });
    URL.revokeObjectURL = vi.fn();
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    fireEvent.click(screen.getByTestId('receipt-save'));
    expect(click).toHaveBeenCalled();
    expect(created[0].type).toBe('application/json');
  });

  it('labels a committed root "committed, not anchored"', async () => {
    const entry = V.receipts[0];
    const view = clone(entry.response);
    view.root = { kind: 'committed', label: 'committed, not anchored', height: view.root!.height,
      stateRoot: view.root!.stateRoot };
    render(<ReceiptProof intentId={entry.intentId} source={V.source} view={view} />);
    fireEvent.click(screen.getByTestId('receipt-verify'));
    expect((await screen.findByTestId('receipt-root-kind')).textContent).toMatch(/committed, not anchored/);
  });

  it('refuses a proof of another source, and offers no save', async () => {
    const entry = V.receipts[1];
    render(<ReceiptProof intentId={entry.intentId} source="payments" view={entry.response} />);
    fireEvent.click(screen.getByTestId('receipt-verify'));
    expect((await screen.findByTestId('receipt-verdict')).textContent).toMatch(/source/);
    expect(screen.queryByTestId('receipt-save')).toBeNull();
  });
});

describe('the compact badge and a changed answer (E5, E20)', () => {
  it('shows the node-root wording in the compact badge and its title, and drops the verdict for a new answer',
    async () => {
      const first = V.receipts[0];
      const { rerender } = render(<ReceiptProof intentId={first.intentId} source={V.source} view={first.response}
        compact />);
      fireEvent.click(screen.getByTestId('receipt-verify'));
      const badge = await screen.findByTestId('receipt-verdict');
      expect(badge.textContent).toBe('Proof valid — root reported by node');
      expect(badge.getAttribute('title')).toMatch(/^Proof valid — root reported by node/);
      const second = V.receipts[1];
      rerender(<ReceiptProof intentId={second.intentId} source={V.source} view={second.response} compact />);
      expect(screen.queryByTestId('receipt-verdict')).toBeNull();
      expect(screen.queryByTestId('receipt-save')).toBeNull();
    });

  it('says "Verified on L1" when the anchor transaction on L1 carries this root', async () => {
    const entry = V.receipts[3];
    const unit = `${'ab'.repeat(28)}74`;
    const info = clone(ISSUER_VECTORS.responses.info) as Info;
    info.chainId = V.chainId;
    payments.config = { explorerTxUrl: '', l1ApiUrl: 'http://l1', anchorThreadUnit: unit };
    (payments as { info?: unknown }).info = info;
    const enc = new TextEncoder();
    const hex = (bytes: Uint8Array) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
    const bstr = (bytes: Uint8Array) => (bytes.length < 24 ? (0x40 | bytes.length).toString(16) : `58${bytes.length
      .toString(16).padStart(2, '0')}`) + hex(bytes);
    const datum = `d8798c02${bstr(enc.encode(V.chainId))}${bstr(Uint8Array.from(info.intentDomain.genesisId
      .match(/../g)!.map((p) => parseInt(p, 16))))}${bstr(enc.encode('a'))}${bstr(enc.encode('p'))}`
      + `${bstr(new Uint8Array(32))}${(V.rootHeight).toString(16).padStart(2, '0')}${bstr(new Uint8Array(32))}`
      + `${bstr(Uint8Array.from(V.trustedRoot.match(/../g)!.map((p) => parseInt(p, 16))))}800100`;
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ outputs: [{ amount: [{ unit, quantity: '1' }],
      inline_datum: datum }] }))));
    render(<ReceiptProof intentId={entry.intentId} source={V.source} view={entry.response} />);
    fireEvent.click(screen.getByTestId('receipt-verify'));
    const verdict = await screen.findByTestId('receipt-verdict');
    expect(verdict.getAttribute('data-authority')).toBe('l1');
    expect(verdict.textContent).toMatch(/^Verified on L1/);
    vi.unstubAllGlobals();
    payments.config = { explorerTxUrl: 'https://l1.example/tx/{tx}' };
    delete (payments as { info?: unknown }).info;
  });
});

describe('the trust label (D18)', () => {
  it('shows the data-availability mode, its meaning and the node\'s notices', () => {
    const info = clone(ISSUER_VECTORS.responses.info) as Info;
    info.trust = { label: 'FEDERATED_COSIGNED_WITH_ESCAPE_HATCH', dataAvailability: { mode: 'published',
      label: 'PUBLISHED', meaning: 'Exits work with every operator gone.', notices: ['local files only (demo)',
        'no independent store declared'], checkpointIntervalBlocks: 86_400, receiptsRetention: '365' } };
    render(<TrustPanel info={info} />);
    expect(screen.getByTestId('trust-label').textContent).toBe('FEDERATED_COSIGNED_WITH_ESCAPE_HATCH');
    expect(screen.getByTestId('trust-da').textContent).toMatch(/PUBLISHED/);
    expect(screen.getByTestId('trust-da-meaning').textContent).toMatch(/every operator gone/);
    expect(screen.getByTestId('trust-notices').textContent).toMatch(/local files only \(demo\)/);
  });

  it('renders the node\'s real info answer, and nothing without a label', () => {
    const info = clone(ISSUER_VECTORS.responses.info) as Info;
    const { unmount } = render(<TrustPanel info={info} />);
    expect(screen.getByTestId('trust-da').textContent).toMatch(/MEMBER_RETENTION/);
    unmount();
    delete info.trust;
    render(<TrustPanel info={info} />);
    expect(screen.queryByTestId('trust')).toBeNull();
  });
});
