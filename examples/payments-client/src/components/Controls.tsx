/**
 * ADR-066 D9 surfaces: the trust label additions of a controlled asset with each authority's M-of-N, an account's
 * frozen, held and issuer-paused status, the notice that deposits still credit and that forced withdrawal and exit
 * stay available, and the forced-transfer records that moved the account's balance.
 */
import clsx from 'clsx';
import { Ban, BadgeCheck, ExternalLink, Gavel, Lock, PauseCircle, ShieldAlert, ShieldQuestion, Users } from 'lucide-react';
import type { AccountControlsView, AccountKycView, ControlsView, ForcedTransferView, Info } from '../lib/api';
import { formatUnits } from '../lib/amounts';
import {
  authorityRows, CIP113_EXIT_NOTE, controlLabels, depositsCredit, ESCAPE_NOTE, kycSummary, restricted, restrictionText,
  trustLabelText, type Restriction
} from '../lib/controls';
import { factOf, short, vaultLabel } from '../lib/display';
import { exitAppHref, manifestDigest } from '../lib/gateway';
import { usePayments } from '../state';
import { Badge, Button, Card, EmptyState, ErrorBox, Mono, Skeleton } from '../ui';
import { ProofCheck } from './common';
import { AccountId, useNetworkId } from './ids';

/** The control powers an asset declares, as cyan trust badges (ADR-066 D9). */
export function ControlLabels({ labels, className }: { labels: string[] | undefined; className?: string }) {
  const shown = controlLabels(labels);
  if (shown.length === 0) return null;
  return (
    <div className={clsx('flex flex-wrap gap-1', className)} data-testid="control-labels">
      {shown.map((label) => (
        <Badge key={label} tone="cyan" title={label} data-testid={`label-${label}`}>
          <Gavel size={11} /> {trustLabelText(label)}</Badge>
      ))}
    </div>
  );
}

/** Frozen, held and paused badges for one account and asset. */
export function RestrictionBadges({ restriction }: { restriction: Restriction }) {
  return (<>
    {restriction.held && <Badge tone="rose" data-testid="badge-held"
      title="The ledger's members hold this account for every asset"><Lock size={11} /> Held</Badge>}
    {restriction.frozen && <Badge tone="rose" data-testid="badge-frozen"
      title="The issuer froze this account for this asset"><Ban size={11} /> Frozen</Badge>}
    {restriction.issuerPaused && <Badge tone="amber" data-testid="badge-paused"
      title="The issuer paused this asset's transfers and withdrawals"><PauseCircle size={11} /> Paused by issuer</Badge>}
  </>);
}

/**
 * What the ledger's controls leave available: deposits credit, and a forced withdrawal and an exit stay open. For a
 * CIP-113 token ({@code cip113}) the exit still follows the issuer's own L1 rules (ADR-066 D1, §1.5).
 */
export function EscapeNote({ className, cip113, vault }: { className?: string; cip113?: boolean;
  vault?: { status?: string; depositsEnabled?: boolean } }) {
  const { config, info } = usePayments();
  // ADR-072 D8: the link carries this node's manifest digest as the exit app's manifestPin.
  const href = config?.exitAppUrl ? exitAppHref(config.exitAppUrl, manifestDigest(info?.gateway)) : undefined;
  const credit = depositsCredit(vault);
  // W10: the status permits deposits, which is not a promise that one credits now; exit mode credits nothing.
  const deposits = info?.exitMode?.frozen ? 'The ledger is in exit mode: it credits no deposit.'
    : credit === null ? null : credit ? 'The vault\'s status permits deposits.'
      : `The vault's status (${vault?.status}) does not permit deposits now.`;
  return (
    <p className={clsx('text-[11px] text-muted', className)} data-testid="escape-note">
      {ESCAPE_NOTE}{deposits && <> <span data-testid="deposits-credit">{deposits}</span></>}{cip113 && <> <span data-testid="cip113-exit-note">{CIP113_EXIT_NOTE}</span></>}{href && <>{' '}
        <a href={href} target="_blank" rel="noopener noreferrer" data-testid="exit-app-link"
          className="inline-flex items-center gap-0.5 font-medium text-accent-strong hover:underline">
          How to force a withdrawal or exit <ExternalLink size={11} /></a></>}
    </p>
  );
}

/** A balance card's notice for a restricted account and asset. */
export function RestrictionNotice({ restriction, cip113, vault }: { restriction: Restriction; cip113?: boolean;
  vault?: { status?: string; depositsEnabled?: boolean } }) {
  const text = restrictionText(restriction);
  if (!restricted(restriction) || !text) return null;
  return (
    <div role="status" data-testid="restriction-notice"
      className="space-y-1 rounded-xl border border-rose/30 bg-rose/5 px-3 py-2 text-xs text-rose">
      <div className="flex gap-1.5"><ShieldAlert size={13} className="mt-0.5 shrink-0" /><span>{text}</span></div>
      <EscapeNote cip113={cip113} vault={vault} />
    </div>
  );
}

/** The account-wide hold, above the balances. */
export function HoldBanner({ view }: { view: AccountControlsView | undefined }) {
  if (!view?.held) return null;
  return (
    <div role="alert" data-testid="account-held"
      className="space-y-1 rounded-2xl border border-rose/30 bg-rose/10 px-4 py-3 text-sm text-rose">
      <div className="flex gap-2"><Lock size={16} className="mt-0.5 shrink-0" />
        <span>The ledger's members have put this account on hold{view.hold ? ` (decision ${view.hold.decisionSequence},
          height ${view.hold.height})` : ''}: it cannot send or withdraw any asset, nor receive transfers.</span></div>
      <EscapeNote className="pl-6" />
    </div>
  );
}

/** Who can exercise each issuer power of an asset, with each authority's M-of-N and key hashes. */
export function IssuerControls({ controls, compact }: { controls: ControlsView; compact?: boolean }) {
  const rows = authorityRows(controls);
  return (
    <details className="group text-xs" data-testid="issuer-controls" open={!compact}>
      <summary className="flex cursor-pointer select-none items-center gap-1.5 text-muted hover:text-ink">
        <Users size={13} /> Issuer controls: admin {controls.admin.mOfN}
        {controls.issuerPaused && <Badge tone="amber" className="ml-1"><PauseCircle size={11} /> paused now</Badge>}
      </summary>
      <div className="mt-2 space-y-2">
        <ul className="divide-y divide-line/70 rounded-xl border border-line/70 bg-surface-2">
          {rows.map((row) => (
            <li key={row.role} className="px-3 py-2" data-testid={`authority-${row.role}`}>
              <div className="flex flex-wrap items-center gap-2">
                <span className="font-medium text-ink">{row.role}</span>
                <Badge tone="violet" data-testid="m-of-n">{row.mOfN}</Badge>
                <span className="text-faint">{row.note}</span>
              </div>
              <div className="mt-1 flex flex-wrap gap-x-2 gap-y-0.5">
                {row.keys.map((key) => <Mono key={key} className="text-[10px]" title={key}>{short(key, 6)}</Mono>)}
              </div>
            </li>
          ))}
        </ul>
        {/* W13: shown whenever a KYC policy exists, even with both ledger flags off. */}
        {(controls.kycPolicy || (controls.kyc && (controls.kyc.ledgerRequireSender || controls.kyc.ledgerRequireReceiver
          || controls.kyc.l1Kyc !== 'NONE'))) && (
          <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-0.5 rounded-xl border border-line/70 bg-surface-2 px-3 py-2"
            data-testid="kyc-policy">
            <dt className="text-faint">KYC in the ledger</dt>
            <dd data-testid="kyc-ledger">{[(controls.kyc?.ledgerRequireSender ?? controls.kycPolicy?.requireSender)
              && 'to send', (controls.kyc?.ledgerRequireReceiver ?? controls.kycPolicy?.requireReceiver)
              && 'to receive'].filter(Boolean).join(' and ') || 'not required'}</dd>
            <dt className="text-faint">Trusted verifiers</dt>
            <dd data-testid="kyc-verifiers">{controls.kycPolicy?.verifiers.length
              ? <span className="flex flex-col gap-0.5">{controls.kycPolicy.verifiers.map((key) =>
                <Mono key={key} className="break-all text-[10px]" title={key}>{key}</Mono>)}</span>
              : 'none: no attestation counts'}</dd>
            <dt className="text-faint">KYC on Cardano (L1)</dt>
            <dd data-testid="kyc-l1">{!controls.kyc ? 'not reported by this node'
              : controls.kyc.l1Kyc === 'NONE' ? 'none: the token\'s own L1 rules check no KYC'
                : 'unknown: the token\'s own L1 rules may check KYC on exit'}</dd>
          </dl>
        )}
        {controls.issuerPause && (
          <p className="text-amber" data-testid="issuer-pause">Paused by the issuer at height {controls.issuerPause.height}
            {' '}(reason hash <Mono title={controls.issuerPause.reasonHash}>{short(controls.issuerPause.reasonHash, 6)}</Mono>).</p>
        )}
        <p className="text-faint">Powers are fixed at genesis and never widened; the ledger's members can only remove
          them. Each authority's keys are the issuer's declared keys, which the ledger checks on every command.</p>
      </div>
    </details>
  );
}

/** The forced transfers that moved this account's balance (ADR-066 D5), newest first, each with its proof. */
export function ForcedTransfers({ accountId, info, page, loading, error, title = 'Forced transfers', hideEmpty,
  start = 0, onStart }: {
  accountId: string; info: Info; page: { forcedTransfers: ForcedTransferView[]; committed: { height: number;
    stateRoot: string }; complete?: boolean; nextBefore?: number } | undefined; loading: boolean; error?: unknown;
  title?: string;
  /** Renders nothing until there is a record (the activity feed). */
  hideEmpty?: boolean;
  /** W9: where this page starts (0 = newest), and how to continue to older records or back. */
  start?: number;
  onStart?: (before: number) => void;
}) {
  const networkId = useNetworkId();
  const records = page?.forcedTransfers ?? [];
  // W9: an empty section hides only once the cursor is exhausted; while older records remain, it stays with its
  // continuation.
  const exhausted = !page?.nextBefore && page?.complete !== false;
  if (hideEmpty && records.length === 0 && exhausted && start === 0) return null;
  if (!loading && !error && records.length === 0 && exhausted && start === 0
    && !info.vaults.some((vault) => vault.controls)) return null;
  return (
    <section className="space-y-2" aria-labelledby="forced-title" data-testid="forced-transfers">
      <h3 id="forced-title" className="flex items-center gap-2 text-sm font-semibold"><Gavel size={15}
        className="text-rose" /> {title}</h3>
      {loading && <Skeleton className="h-16 w-full" />}
      {!!error && <ErrorBox>Cannot read the forced transfers: {(error as Error).message}</ErrorBox>}
      {!loading && records.length === 0 && !error && page?.complete === false && (
        <p className="text-xs text-muted" data-testid="forced-partial">None among the newest records the node scanned;
          older ones may exist.</p>
      )}
      {!loading && records.length === 0 && !error && page?.complete !== false && (
        <EmptyState icon={<Gavel size={18} />} title="No forced transfers">
          The issuer of a controlled asset can move a balance only with its forced-transfer authority's signatures;
          every such move is listed here.</EmptyState>
      )}
      {records.map((record) => {
        const vault = info.vaults.find((entry) => entry.vaultId === record.vaultId);
        const out = record.from === accountId;
        const amount = vault ? `${formatUnits(record.amount, vault.decimals)} ${vaultLabel(vault)}`
          : `${record.amount} (vault ${short(record.vaultId, 6)})`;
        return (
          <Card key={record.sequence} className="space-y-2 border-rose/30 p-3 text-xs"
            data-testid={`forced-${record.sequence}`}>
            <div className="flex flex-wrap items-center gap-2">
              <Badge tone="rose"><Gavel size={11} /> Forced transfer</Badge>
              <span className="font-semibold text-ink" data-testid="forced-amount">{out ? '−' : '+'}{amount}</span>
              <span className="text-faint">at height {record.height}</span>
            </div>
            <div className="grid gap-1 sm:grid-cols-2">
              <div><span className="text-faint">{out ? 'To' : 'From'}</span>
                <AccountId id={out ? record.to : record.from} networkId={networkId} link compact /></div>
              <div><span className="text-faint">Issuer command</span>
                <Mono className="block" title={record.commandId}>{short(record.commandId, 8)}</Mono></div>
            </div>
            <p className="text-faint">Reason hash <Mono title={record.reasonHash}>{short(record.reasonHash, 8)}</Mono>:
              the issuer keeps the reason (an order, a case number) off the ledger; only its hash is recorded.</p>
            {page && <ProofCheck fact={factOf(record.proof, page.committed)} label="Verify record" compact />}
          </Card>
        );
      })}
      {onStart && page && (page.nextBefore || start > 0) ? (
        <div className="flex gap-2" data-testid="forced-continue">
          {start > 0 && <Button variant="subtle" onClick={() => onStart(0)}>Newest</Button>}
          {!!page.nextBefore && <Button variant="subtle" onClick={() => onStart(page.nextBefore!)}
            data-testid="forced-older">Older forced transfers</Button>}
        </div>
      ) : null}
    </section>
  );
}

/** The account's KYC for one asset (ADR-066 D6a): verified by which verifier and until when, or what is missing. */
export function KycLine({ view, vaultId }: { view: AccountKycView | undefined; vaultId: string }) {
  const summary = kycSummary(view, vaultId);
  if (!summary) return null;
  return (
    <div className={clsx('flex flex-wrap items-center gap-1.5 rounded-xl border px-3 py-1.5 text-xs',
      summary.verified ? 'border-accent/30 bg-accent/5 text-accent-strong'
        : summary.verified === null ? 'border-line bg-surface-2 text-muted'
          : summary.required ? 'border-amber/30 bg-amber/10 text-amber' : 'border-line bg-surface-2 text-muted')}
      data-testid="kyc-line" data-verified={String(summary.verified)}>
      {summary.verified ? <BadgeCheck size={13} /> : <ShieldQuestion size={13} />}
      <span data-testid="kyc-text">{summary.text}</span>
      {summary.verifier && <span className="text-faint">by verifier <Mono title={summary.verifier}>
        {short(summary.verifier, 6)}</Mono></span>}
      <span className="w-full text-[10px] text-faint">The ledger keeps only the verifier, the dates and a hash of the
        verifier's own record: no personal data.{typeof view?.checkedAtBlockTimeMs === 'number'
          ? ` Judged at the block time of height ${view.checkedAtHeight ?? '?'}, as the ledger judges.` : ''}</span>
    </div>
  );
}
