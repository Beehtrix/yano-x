import { Landmark, ShieldCheck, Snowflake } from 'lucide-react';
import { triggersOf, type ManifestResponse, type StatusResponse } from '../lib/api';
import type { Deployment } from '../lib/deployment';
import { formatDuration, formatTime } from '../lib/format';
import { dataAvailabilityOf, proofSourcesText } from '../lib/trust';
import { Badge, Card, ErrorBox, Facts, Skeleton } from '../ui';

export const TRUST_LABEL = 'FEDERATED_COSIGNED_WITH_ESCAPE_HATCH';

/**
 * The trust label (ADR-059 D8g §9) and what it means, in plain words, with its data-availability field (r28): read
 * from the pinned manifest, once the builder has served it.
 */
export function TrustPanel({ manifest }: { manifest?: ManifestResponse | null }) {
  const da = manifest ? dataAvailabilityOf(manifest) : null;
  return (
    <Card className="p-4" data-testid="trust">
      <div className="flex items-start gap-3">
        <ShieldCheck size={18} className="mt-0.5 shrink-0 text-accent" />
        <div className="min-w-0 space-y-1 text-sm">
          <div className="break-all font-mono text-[12px] font-semibold text-accent-strong">{TRUST_LABEL}</div>
          <p className="text-muted">
            A group of operators co-signs the ledger's state and anchors it on Cardano. You trust them to keep running
            and to anchor honestly. If they stop, censor you or disappear, the escape hatch lets you take your funds
            out on Cardano with the last anchored state, using only L1 and saved or published data. This page and its
            builder hold no keys: the page checks every transaction itself before your wallet signs it.
          </p>
          {da && (
            <div className="space-y-0.5 pt-1" data-testid="data-availability" data-label={da.label}>
              <div className="flex flex-wrap items-center gap-2 text-xs">
                <span className="text-faint">Data availability</span>
                <Badge tone={da.label === 'PUBLISHED' ? 'accent' : da.label === 'INVALID' ? 'rose' : 'amber'}>
                  {da.label}</Badge>
              </div>
              <p className="text-xs text-muted">{da.meaning}</p>
              {da.notices.length > 0 && (
                <ul className="list-disc space-y-0.5 pl-5 text-xs text-amber" data-testid="data-availability-notices">
                  {da.notices.map((notice) => <li key={notice}>{notice}</li>)}
                </ul>
              )}
              <p className="text-xs text-faint" data-testid="proof-sources">{proofSourcesText(manifest!)}</p>
            </div>
          )}
        </div>
      </div>
    </Card>
  );
}

export function DeploymentPanel({ manifest, status, statusError, deployment, builderUrl, now, pin = null,
  pinned = false, nodeDigest = null, linkPinned = false }: {
  manifest: ManifestResponse; status: StatusResponse | undefined; statusError: string | null;
  deployment: Deployment; builderUrl: string; now: number; pin?: string | null; pinned?: boolean;
  /** ADR-072 D8: the pin of the node's document within the served manifest, which a node's payments/info names. */
  nodeDigest?: string | null;
  /** A link's pin matched {@link nodeDigest}. */
  linkPinned?: boolean;
}) {
  const exit = status?.mode === 'EXIT';
  const anchorAge = typeof status?.anchor?.postedAtMs === 'number' ? now - status.anchor.postedAtMs : null;
  return (
    <Card className="space-y-3 p-4" data-testid="deployment">
      <div className="flex items-center gap-2">
        <Landmark size={18} className="text-accent" />
        <h2 className="text-base font-semibold">Deployment</h2>
      </div>
      {status ? (
        <div data-testid="mode-banner" data-mode={status.mode}
          className={exit ? 'rounded-xl border border-amber/30 bg-amber/10 px-3 py-2 text-sm text-amber'
            : 'rounded-xl border border-accent/30 bg-accent/10 px-3 py-2 text-sm text-accent-strong'}>
          {exit ? (
            <span className="flex flex-wrap items-center gap-2">
              <Snowflake size={15} /> <b>EXIT mode</b> · frozen at height {String(status.frozenHeight ?? '?')}
              {typeof status.frozenAtMs === 'number' && <> · since {formatTime(status.frozenAtMs)}</>}
            </span>
          ) : (
            <span><b>NORMAL</b> · the operators are running; exits are still open to you.</span>
          )}
        </div>
      ) : statusError ? <ErrorBox>Status unavailable: {statusError}</ErrorBox> : <Skeleton className="h-9" />}
      <Facts rows={[
        ['Chain id', deployment.chainId || '(unnamed)'],
        ['Network id', String(deployment.networkId)],
        ['Live anchor', status?.anchor ? `height ${String(status.anchor.height ?? '?')}${anchorAge !== null
          ? `, ${formatDuration(anchorAge)} ago` : ''}` : '—'],
        ['Builder', `${builderUrl || 'this origin'}${manifest.builderVersion ? ` (v${manifest.builderVersion})` : ''}`]
      ]} />
      {pin && (
        <div className="space-y-1 text-xs" data-testid="manifest-pin" data-pinned={pinned}>
          <div className="font-medium text-faint">Manifest pin {pinned ? '(matches this site\'s pin)'
            : '(this site pins none)'}</div>
          <div className="break-all font-mono text-[11px]">{pin}</div>
          {!pinned && <p className="text-muted">Hosting this page? Check this manifest, then put this value in
            exit-app.json as <code>manifestPin</code>: the page then refuses any builder serving another manifest.</p>}
        </div>
      )}
      {nodeDigest && (
        <div className="space-y-1 text-xs" data-testid="manifest-node-digest" data-link-pinned={linkPinned}>
          <div className="font-medium text-faint">Node manifest digest {linkPinned ? '(matches the link\'s pin)'
            : ''}</div>
          <div className="break-all font-mono text-[11px]">{nodeDigest}</div>
          <p className="text-muted">The digest a payments node shows for this deployment (payments/info,{' '}
            <code>gateway manifest</code>): the served manifest without the builder's own fields.</p>
        </div>
      )}
      {status && !exit && <Triggers status={status} now={now} />}
    </Card>
  );
}

function Triggers({ status, now }: { status: StatusResponse; now: number }) {
  const triggers = triggersOf(status);
  if (triggers.length === 0) return null;
  return (
    <div className="space-y-1.5" data-testid="triggers">
      <div className="text-xs font-medium text-faint">Exit-mode triggers</div>
      {triggers.map((trigger) => (
        <div key={`${trigger.name}-${trigger.request ?? ''}`}
          className="flex flex-wrap items-center justify-between gap-2 text-sm" data-testid={`trigger-${trigger.name}`}>
          <span className="min-w-0">{trigger.name.replaceAll('_', ' ').toLowerCase()}
            {trigger.detail && <span className="block text-xs text-muted">{trigger.detail}</span>}</span>
          {trigger.satisfied ? <Badge tone="amber">satisfied now</Badge>
            : trigger.atMs !== null ? <Badge>in {formatDuration(trigger.atMs - now)}</Badge>
              : <Badge>not satisfied</Badge>}
        </div>
      ))}
    </div>
  );
}
