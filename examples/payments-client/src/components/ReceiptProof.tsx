import clsx from 'clsx';
import { Download, ShieldCheck, ShieldX } from 'lucide-react';
import { useEffect, useState } from 'react';
import type { ReceiptView } from '../lib/api';
import type { ClientConfig } from '../lib/config';
import { explorerLink } from '../lib/display';
import { authenticateRoot, bundleFileName, checkReceipt, receiptBundle, rootText, verdictBadge,
  type AnchorPins, type ReceiptCheck, type ReceiptProofBundle } from '../lib/receipts';
import { usePayments } from '../state';
import { Badge, Button } from '../ui';

/** Hands the browser a JSON file to save. */
export function downloadJson(name: string, data: unknown): void {
  const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1_000);
}

/** The anchor pins of this chain, when the deployment configured its thread token. */
export function anchorPins(config: ClientConfig | undefined, info: { chainId: string;
  intentDomain: { genesisId: string } } | undefined): AnchorPins | null {
  if (!config?.anchorThreadUnit || !info) return null;
  return { chainId: info.chainId, genesisId: info.intentDomain.genesisId, threadUnit: config.anchorThreadUnit };
}

/** A verdict and the bundle captured with it, for exactly the input it was computed from (review E20). */
interface Verdict {
  input: { intentId: string; source: string; view: ReceiptView };
  check: ReceiptCheck;
  bundle: ReceiptProofBundle | null;
}

/**
 * "Verify receipt" and "Save proof" (ADR-059 D14): checks the receipt's outcome proof in this browser, for this
 * chain's receipt source and the intent id, under the root the answer names, and shows the outcome from the verified
 * ReceiptV1 body. The root counts as "Verified on L1" only when this client resolved the anchor transaction on L1
 * (l1ApiUrl and anchorThreadUnit configured); otherwise "Proof valid — root reported by node". "Save proof"
 * downloads the bundle captured together with that verdict; a new answer clears both.
 */
export function ReceiptProof({ intentId, source, view, compact }: { intentId: string; source: string;
  view: ReceiptView; compact?: boolean }) {
  const { api, config, info } = usePayments();
  const [verdict, setVerdict] = useState<Verdict | null>(null);
  const [busy, setBusy] = useState(false);
  // A verdict holds only for the input it was computed from.
  useEffect(() => { setVerdict(null); }, [intentId, source, view]);
  const current = verdict && verdict.input.view === view && verdict.input.intentId === intentId
    && verdict.input.source === source ? verdict : null;
  const check = current?.check ?? null;
  const verified = check?.ok ? check : null;
  const template = config?.explorerTxUrl ?? '';
  const anchorTx = verified?.root.anchor?.transactionHash;
  const run = async () => {
    const input = { intentId, source, view };
    setBusy(true);
    try {
      let next = checkReceipt(intentId, source, view);
      if (next.ok) next = await authenticateRoot(next, config?.l1ApiUrl ?? '', anchorPins(config, info));
      const bundle = next.ok && api ? receiptBundle(api.chainId, source, view, next) : null;
      setVerdict({ input, check: next, bundle });
    } finally {
      setBusy(false);
    }
  };
  const tone = !check ? 'default' : !check.ok ? 'rose' : check.authority.source === 'l1' ? 'accent' : 'amber';
  return (
    <div className={clsx('flex flex-col gap-1.5', compact && 'gap-1')} aria-live="polite">
      <div className="flex flex-wrap items-center gap-2">
        <Button variant="ghost" className={compact ? 'px-2 py-0.5 text-[11px]' : 'px-2.5 py-1 text-xs'}
          onClick={() => void run()} busy={busy} data-testid="receipt-verify"
          title="Check the receipt's outcome proof in this browser, and its anchored root on L1 when configured">
          {!busy && <ShieldCheck size={compact ? 12 : 13} />} {check ? (compact ? 'Again' : 'Verify again')
            : compact ? 'Verify' : 'Verify receipt'}
        </Button>
        {current?.bundle && (
          <Button variant="ghost" className={compact ? 'px-2 py-0.5 text-[11px]' : 'px-2.5 py-1 text-xs'}
            data-testid="receipt-save" title="Download the receipt and its proof as JSON (public data only)"
            onClick={() => downloadJson(bundleFileName(current.bundle!), current.bundle)}>
            <Download size={compact ? 12 : 13} /> Save proof
          </Button>
        )}
        {check && (
          <Badge tone={tone} data-testid="receipt-verdict" data-authority={check.ok ? check.authority.source : 'none'}
            title={check.ok ? `${verdictBadge(check)}. ${check.text} ${rootText(check)}` : check.text}
            className={compact ? undefined : 'max-w-full whitespace-normal'}>
            {check.ok ? <ShieldCheck size={12} /> : <ShieldX size={12} />}
            {compact ? verdictBadge(check) : check.ok ? `${verdictBadge(check)}. ${check.text}` : check.text}
          </Badge>
        )}
      </div>
      {verified && !compact && (
        <div className="space-y-1 text-[11px] text-faint" data-testid="receipt-root">
          <p data-testid="receipt-root-kind" data-kind={verified.root.kind}>{rootText(verified)}</p>
          {anchorTx && (explorerLink(template, anchorTx)
            ? <a className="text-accent underline-offset-2 hover:underline" href={explorerLink(template, anchorTx)!}
              target="_blank" rel="noreferrer" data-testid="receipt-anchor-link">Open the anchor transaction</a>
            : <span>Anchor transaction <span className="font-mono">{anchorTx}</span> (set explorerTxUrl to link it).</span>)}
          <p data-testid="receipt-body">Verified record: {verified.receipt.action}, {verified.receipt.outcome}
            {verified.receipt.reason ? ` (${verified.receipt.reason})` : ''}, amount {verified.receipt.amount.toString()}
            , decided at height {verified.receipt.height.toString()}; record {verified.position.height.toString()}/
            {verified.position.ordinal}.
          </p>
        </div>
      )}
    </div>
  );
}
