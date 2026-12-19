import { useQuery } from '@tanstack/react-query';
import { AlertTriangle, CheckCircle2, FileSignature, ShieldAlert, ShieldCheck, XCircle } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { displayAddress } from '../lib/address';
import { timeOfSlot } from '../lib/deployment';
import { prepare, signAndSubmit, submissionExpired, type FlowInput, type FlowOptions, type Prepared, type Submitted } from '../lib/flow';
import { formatAda, formatTime, formatValue, shortHex, summaryText } from '../lib/format';
import { collateralCap, LIMITS } from '../lib/txcheck';
import { Badge, Button, ErrorBox, Facts, Modal, Spinner } from '../ui';
import { TRUST_LABEL } from './DeploymentPanel';
import { dataAvailabilityOf } from '../lib/trust';

type Phase =
  | { step: 'building' }
  | { step: 'review'; prepared: Prepared }
  | { step: 'signing'; prepared: Prepared }
  | { step: 'submitted'; prepared: Prepared; submitted: Submitted }
  | { step: 'failed'; message: string; prepared?: Prepared };

function message(error: unknown): string {
  if (error instanceof Error) return error.message;
  const info = (error as { info?: unknown })?.info;
  return typeof info === 'string' ? info : String(error);
}

/** Build → check → review → sign → submit → follow, for one action. Nothing reaches the wallet before the check. */
export function ActionSheet({ input, options, onClose, onDone }: {
  input: FlowInput; options: FlowOptions; onClose: () => void; onDone: () => void;
}) {
  const [phase, setPhase] = useState<Phase>({ step: 'building' });
  const [attempt, setAttempt] = useState(0);
  const [acceptUnverified, setAcceptUnverified] = useState(false);
  const started = useRef(-1);
  useEffect(() => {
    if (started.current === attempt) return;
    started.current = attempt;
    setAcceptUnverified(false);
    prepare(input, options).then((prepared) => setPhase({ step: 'review', prepared }),
      (error: unknown) => setPhase({ step: 'failed', message: message(error) }));
  }, [input, options, attempt]);
  const rebuild = () => {
    setPhase({ step: 'building' });
    setAttempt((n) => n + 1);
  };

  const sign = (prepared: Prepared) => {
    setPhase({ step: 'signing', prepared });
    signAndSubmit(prepared, options, acceptUnverified).then((submitted) => {
      setPhase({ step: 'submitted', prepared, submitted });
      onDone();
    }, (error: unknown) => setPhase({ step: 'failed', message: message(error), prepared }));
  };

  const prepared = 'prepared' in phase ? phase.prepared : undefined;
  const refused = prepared && !prepared.report.ok;
  const unverified = prepared && !refused ? prepared.report.unverifiedInputs : [];
  return (
    <Modal title={input.title} wide onClose={onClose} data-testid="action-sheet" icon={<FileSignature size={18} />}
      subtitle="Decoded and checked by this page from the unsigned transaction the builder returned."
      footer={<>
        <Button variant="ghost" onClick={onClose} data-testid="sheet-close">
          {phase.step === 'submitted' ? 'Close' : 'Cancel'}</Button>
        {phase.step === 'review' && !refused && (
          <Button onClick={() => sign(phase.prepared)} data-testid="sheet-sign"
            disabled={unverified.length > 0 && !acceptUnverified}>
            <FileSignature size={15} /> Sign with your wallet</Button>
        )}
      </>}>
      <div className="space-y-4">
        {phase.step === 'building' && <div className="flex items-center gap-2 text-sm text-muted" data-testid="building">
          <Spinner /> Asking the builder for the transaction…</div>}
        {phase.step === 'signing' && <div className="flex items-center gap-2 text-sm text-muted">
          <Spinner /> Waiting for your wallet…</div>}
        {phase.step === 'failed' && <ErrorBox data-testid="sheet-error">{phase.message}</ErrorBox>}
        {phase.step === 'submitted' && <Following options={options} submitted={phase.submitted}
          ttl={phase.prepared.report.decoded?.body.ttl ?? null} onRebuild={rebuild} />}
        {refused && (
          <div role="alert" data-testid="refused"
            className="rounded-xl border border-rose/30 bg-rose/10 px-3 py-2 text-sm text-rose">
            <b>Refused.</b> This transaction failed {prepared.report.rules.filter((r) => !r.ok).length} check(s), so it
            was not sent to your wallet. The builder may be faulty or dishonest; try another builder.
            <ul className="mt-1 list-disc pl-5" data-testid="refused-rules">
              {prepared.report.rules.filter((r) => !r.ok).map((r) => (
                <li key={r.id}><b>{r.title}</b>: {r.detail[0]}</li>
              ))}
            </ul>
          </div>
        )}
        {phase.step === 'review' && unverified.length > 0 && (
          <div role="alert" data-testid="unverified"
            className="space-y-2 rounded-xl border border-amber/40 bg-amber/10 px-3 py-2 text-sm">
            <div className="flex gap-2">
              <AlertTriangle size={16} className="mt-0.5 shrink-0 text-amber" />
              <div>
                <b>Not fully verified.</b> This transaction spends {unverified.length} input(s) that are not your
                wallet's. The builder's Cardano data source does not serve the transactions that created them
                (<span className="font-mono">txs/&#123;hash&#125;/cbor</span>), so this page could not check that they
                are this deployment's script outputs and not funds of yours. Every other check passed. Continue only if
                you trust this exit app's builder and its data source, or check each input yourself on a Cardano
                explorer: it must sit at one of this deployment's script addresses, not at an address of yours.
              </div>
            </div>
            <ul className="list-disc pl-6 font-mono text-[12px] break-all" data-testid="unverified-inputs">
              {unverified.map((input) => <li key={input}>{input}</li>)}
            </ul>
            <label className="flex items-center gap-2 text-sm">
              <input type="checkbox" checked={acceptUnverified} data-testid="accept-unverified"
                onChange={(event) => setAcceptUnverified(event.target.checked)} />
              I trust this builder's data source, or I checked these inputs myself.
            </label>
          </div>
        )}
        {prepared && <Review prepared={prepared} options={options} />}
      </div>
    </Modal>
  );
}

function Following({ options, submitted, ttl, onRebuild }: {
  options: FlowOptions; submitted: Submitted; ttl: bigint | null; onRebuild: () => void;
}) {
  const now = options.now ?? Date.now;
  const [expired, setExpired] = useState(false);
  const query = useQuery({
    queryKey: ['tx', options.builder.baseUrl, submitted.txId],
    queryFn: () => options.builder.tx(submitted.txId),
    refetchInterval: (q) => (q.state.data?.confirmed || expired ? false : 3_000),
    retry: true
  });
  const confirmed = query.data?.confirmed === true;
  useEffect(() => {
    if (confirmed || expired) return;
    if (submissionExpired(ttl, options.deployment, options.manifest, now())) setExpired(true);
  }, [confirmed, expired, ttl, options, now, query.dataUpdatedAt, query.errorUpdatedAt]);
  if (expired && !confirmed) {
    return (
      <div data-testid="tx-expired" role="alert"
        className="space-y-2 rounded-xl border border-rose/30 bg-rose/10 px-3 py-2 text-sm text-rose">
        <div><b>Not confirmed before its validity ended.</b> This transaction can no longer be included, so nothing
          was spent. Another transaction probably used an output it relied on first (the live anchor moves often).
          Build it again.</div>
        <div className="break-all font-mono text-[12px]">{submitted.txId}</div>
        <Button onClick={onRebuild} data-testid="sheet-rebuild">Build again</Button>
      </div>
    );
  }
  return (
    <div data-testid="tx-status" data-confirmed={confirmed}
      className="space-y-1 rounded-xl border border-accent/30 bg-accent/10 px-3 py-2 text-sm text-accent-strong">
      <div className="flex items-center gap-2">
        {confirmed ? <CheckCircle2 size={16} /> : <Spinner />}
        <b>{confirmed ? `Confirmed${query.data?.slot ? ` in slot ${query.data.slot}` : ''}.` : 'Submitted; waiting for confirmation…'}</b>
      </div>
      <div className="break-all font-mono text-[12px]">{submitted.txId}</div>
      <div className="text-xs text-muted">Submitted through {submitted.via === 'wallet' ? 'your wallet'
        : `the builder${submitted.walletError ? ` (the wallet could not: ${submitted.walletError})` : ''}`}.</div>
    </div>
  );
}

function Review({ prepared, options }: { prepared: Prepared; options: FlowOptions }) {
  const { report, build } = prepared;
  const body = report.decoded?.body;
  const summary = summaryText(build.summary);
  const slotTime = (slot: bigint | null) => slot === null ? 'none'
    : options.deployment.slotConfig ? `slot ${slot} (${formatTime(timeOfSlot(options.deployment.slotConfig, slot))})`
      : `slot ${slot}`;
  const signer = (hash: string) => report.ownership.paymentKeys.has(hash) ? 'your payment key'
    : report.ownership.stakeKeys.has(hash) ? 'your stake key' : 'NOT YOUR KEY';
  return (
    <div className="space-y-4" data-testid="review">
      {body && (
        <Facts data-testid="review-facts" rows={[
          ['You get', report.payout ? formatValue(report.payout) + ' or more' : 'nothing (a maintenance action)'],
          ['Your wallet changes by', formatValue(report.walletNet)],
          ['Fee', formatAda(report.fee)],
          ...(report.supplement > 0n ? [['Added to script outputs from your wallet (not returned)',
            formatAda(report.supplement)] as [string, string]] : []),
          ...(report.requestDeposit > 0n ? [['Locked in the inbox', `${formatAda(report.requestDeposit)} (back when burnt)`] as
            [string, string]] : []),
          ['Collateral at risk', body.collateral.length
            ? `${formatAda(report.collateralAtRisk)} (only if a script fails; cap ${formatAda(collateralCap({
              ...LIMITS, maxFeeLovelace: options.maxFeeLovelace }))})`
            : 'none'],
          ['Valid from', slotTime(body.validityStart)],
          ['Valid until', slotTime(body.ttl)],
          ['You sign with', body.requiredSigners.length ? body.requiredSigners.map((s) => `${shortHex(s)} (${signer(s)})`)
            .join(', ') : 'only the keys of your inputs'],
          ['Transaction id', report.txId ?? '—'],
          ['Trust', `${TRUST_LABEL} · data availability ${dataAvailabilityOf(options.manifest).label}`]
        ]} />
      )}
      {summary && <p className="break-words text-xs text-muted" data-testid="builder-summary">Builder's summary (not
        checked): {summary}</p>}
      {report.outputs.length > 0 && (
        <div className="space-y-1" data-testid="review-outputs">
          <div className="text-xs font-medium text-faint">Outputs</div>
          {report.outputs.map((out) => (
            <div key={out.index} className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-surface-2 px-2 py-1.5 text-xs">
              <span className="min-w-0 break-all font-mono">{shortHex(displayAddress(out.address), 14)}</span>
              <span className="flex items-center gap-2">
                <span>{formatValue(out.value)}</span>
                <Badge tone={out.owner === 'you' || out.owner === 'smart-wallet' ? 'accent'
                  : out.owner === 'script' ? 'default' : 'rose'}>
                  {out.owner === 'you' ? 'yours' : out.owner === 'smart-wallet' ? 'your smart wallet (payout)'
                    : out.owner === 'script' ? 'deployment script' : 'unknown'}</Badge>
              </span>
            </div>
          ))}
        </div>
      )}
      <div className="space-y-1.5" data-testid="checks">
        <div className="text-xs font-medium text-faint">Checks this page ran</div>
        {report.rules.map((rule) => (
          <div key={rule.id} data-testid={`rule-${rule.id}`} data-ok={rule.ok} data-warning={rule.warning === true}
            className={!rule.ok ? 'flex gap-2 rounded-lg bg-rose/10 px-2 py-1 text-sm text-rose'
              : rule.warning ? 'flex gap-2 rounded-lg bg-amber/10 px-2 py-1 text-sm' : 'flex gap-2 text-sm'}>
            {!rule.ok ? <XCircle size={15} className="mt-0.5 shrink-0" />
              : rule.warning ? <AlertTriangle size={15} className="mt-0.5 shrink-0 text-amber" />
                : <ShieldCheck size={15} className="mt-0.5 shrink-0 text-accent" />}
            <div className="min-w-0">
              <div className="font-medium">{rule.title}</div>
              {rule.detail.map((line, i) => <div key={i} className="break-words text-xs opacity-80">{line}</div>)}
            </div>
          </div>
        ))}
      </div>
      {report.ok && (
        <div className="flex gap-2 rounded-xl border border-amber/30 bg-amber/5 px-3 py-2 text-xs text-muted">
          <ShieldAlert size={15} className="mt-0.5 shrink-0 text-amber" />
          <span>Your wallet shows the transaction next. Its outputs and fee should match these values (fee:
            {' '}{report.fee.toString()} lovelace).</span>
        </div>
      )}
    </div>
  );
}
