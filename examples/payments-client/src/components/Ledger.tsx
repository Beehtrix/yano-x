import type { Info } from '../lib/api';
import { formatUnits } from '../lib/amounts';
import { assetIdText, factOf, laneState, listingBadge, listingText, short, vaultLabel, vaultStatus } from '../lib/display';
import { laneIdMismatch } from '../lib/lanes';
import { exitAppHref, hostedExitApp, manifestDigest } from '../lib/gateway';
import { trustSummary } from '../lib/trust';
import { usePayments } from '../state';
import { Badge, Facts, Mono } from '../ui';
import { ProofCheck } from './common';
import { ControlLabels, IssuerControls } from './Controls';

/** The chain this client is bound to: its intent domain and the vault registry, each vault with its proof. */
export function LedgerPanel({ info }: { info: Info }) {
  const domain = info.intentDomain;
  return (
    <div className="space-y-4" data-testid="chain-info">
      <Facts rows={[
        ['Chain id', info.chainId],
        ['Application', domain.applicationId],
        ['Genesis id', domain.genesisId],
        ['Network', `magic ${domain.networkMagic}, address network id ${domain.addressNetworkId}`],
        ['Committed height', String(info.committed.height)],
        ['State root', info.committed.stateRoot],
        ['Intent topic', info.intentTopic],
        ['Withdrawals', info.withdrawalsEnabled ? 'enabled' : 'disabled (no payout observer)'],
        ...(info.exitMode ? [['Exit mode', info.exitMode.frozen ? `frozen since height ${info.exitMode.height}`
          : 'not recorded'] as [string, string]] : []),
      ]} />
      <TrustPanel info={info} />
      <DeploymentPanel info={info} />
      {info.openVault && (
        <div className="space-y-2" data-testid="open-vault">
          <div className="text-sm font-semibold">Open vault</div>
          <Facts rows={[
            ['OpenVaultId', info.openVault.openVaultId],
            ['Address', info.openVault.address],
            ['Lanes', `${info.openVault.laneCount} of at most ${info.openVault.maxLanes} `
              + `(${info.openVault.genesisLanes.length} listed at genesis)`],
            ['Continuation floor', `${formatUnits(info.openVault.continuationFloor, 6)} ADA (a lane is funded once its `
              + 'top-ups reach it)'],
            ['Backend', info.openVault.backend],
            ['Shard bootstrap', info.openVault.gate.bootstrapped ? 'committed' : 'not yet'],
            ['Anchor gate', info.openVault.gate.anchored ? 'open' : 'not yet'],
          ]} />
          <ProofCheck fact={factOf(info.openVault.gate.proof, info.committed)} label="Verify gate" />
        </div>
      )}
      <div className="overflow-x-auto rounded-xl border border-line">
        <table className="w-full min-w-[520px] text-sm">
          <caption className="sr-only">Vault registry</caption>
          <thead className="bg-surface-2 text-left text-[11px] uppercase tracking-wider text-faint">
            <tr><th className="px-3 py-2">Asset</th><th className="px-3 py-2">Status</th><th className="px-3 py-2">Kind</th>
              <th className="px-3 py-2">Vault</th>
              <th className="px-3 py-2">Registry proof</th></tr>
          </thead>
          <tbody className="divide-y divide-line/70">
            {info.vaults.map((vault) => {
              const status = vaultStatus(vault.status);
              const lane = laneState(vault);
              const mismatch = laneIdMismatch(info.domainId, vault);
              return (
                <tr key={vault.vaultId} className="align-top" data-testid={`registry-${vault.vaultId}`}>
                  <td className="px-3 py-2">
                    <div className="font-medium">{vaultLabel(vault)} <span className="text-xs font-normal text-faint">{vault.decimals} dp</span></div>
                    <Mono className="block max-w-[220px] break-all text-[10px]">{assetIdText(vault)}</Mono>
                    {vault.trustLabels?.includes('ISSUER_CONTROLLED') && <Badge tone="cyan" className="mt-1">
                      Issuer-controlled</Badge>}
                    <ControlLabels labels={vault.controls?.trustLabels ?? vault.trustLabels} className="mt-1" />
                    {vault.controls && <div className="mt-1 max-w-[320px]"><IssuerControls controls={vault.controls}
                      compact /></div>}
                  </td>
                  <td className="px-3 py-2"><Badge tone={status.tone}>{status.label}</Badge></td>
                  <td className="px-3 py-2" data-testid="registry-kind">
                    <div className="flex flex-wrap gap-1">
                      <Badge tone={vault.kind === 'LANE' ? 'cyan' : 'default'} title={listingText(vault)}>
                        {vault.kind === 'LANE' ? 'Lane' : 'Dedicated'}</Badge>
                      {listingBadge(vault.listing) && <Badge>{listingBadge(vault.listing)}</Badge>}
                      {lane && <Badge tone={lane.tone} title={lane.title}>{lane.label}</Badge>}
                      {mismatch && <Badge tone="rose" title="The lane id is not laneId(domain, asset)">id mismatch</Badge>}
                    </div>
                  </td>
                  <td className="px-3 py-2">
                    <Mono className="block text-[11px]" title={vault.vaultId}>{short(vault.vaultId, 8)}</Mono>
                    <Mono className="block max-w-[220px] break-all text-[10px]">{vault.address}</Mono>
                  </td>
                  <td className="px-3 py-2">{vault.proof
                    ? <ProofCheck fact={factOf(vault.proof, info.committed)} label="Verify" />
                    : <span className="text-xs text-faint" data-testid="registry-not-ready">not ready yet
                      {vault.unmet?.length ? ` (${vault.unmet.join(', ')})` : ''}</span>}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
}

/**
 * D18 (ADR-059 D8g §9): the custody trust label and its data-availability field, what each guarantees without
 * operators, and the notices this chain's node adds (for example "local files only (demo)").
 */
export function TrustPanel({ info }: { info: Info }) {
  const trust = trustSummary(info.trust);
  if (!trust) return null;
  return (
    <div className="space-y-2 rounded-xl border border-line bg-surface-2 p-3" data-testid="trust">
      <div className="flex flex-wrap items-center gap-2 text-sm font-semibold">Trust
        <Badge tone="cyan" data-testid="trust-label">{trust.label}</Badge>
        {trust.dataAvailability && <Badge tone={trust.dataAvailability === 'PUBLISHED' ? 'accent' : 'amber'}
          data-testid="trust-da">data availability: {trust.dataAvailability}</Badge>}
      </div>
      {trust.labelText && <p className="text-xs text-muted">{trust.labelText}</p>}
      {trust.meaning && <p className="text-xs text-muted" data-testid="trust-da-meaning">{trust.meaning}</p>}
      {trust.notices.length > 0 && (
        <ul className="list-disc space-y-0.5 pl-5 text-xs text-amber" data-testid="trust-notices">
          {trust.notices.map((notice) => <li key={notice}>{notice}</li>)}
        </ul>
      )}
    </div>
  );
}

/**
 * ADR-072 D8: the gateway's readiness and this node's deployment manifest. The digest is what operators compare in
 * `status`; the exit app opened from here refuses a builder that serves any other manifest.
 */
export function DeploymentPanel({ info }: { info: Info }) {
  const { config } = usePayments();
  const gateway = info.gateway;
  if (!gateway || (!gateway.manifest && gateway.ready && Object.keys(gateway.unmet).length === 0
    && !info.vaults.some((vault) => vault.ready !== undefined))) return null;
  const digest = manifestDigest(gateway);
  const href = config?.exitAppUrl && hostedExitApp(config.exitAppUrl) ? exitAppHref(config.exitAppUrl, digest) : '';
  return (
    <div className="space-y-2 rounded-xl border border-line bg-surface-2 p-3" data-testid="deployment">
      <div className="flex flex-wrap items-center gap-2 text-sm font-semibold">Gateway
        <Badge tone={gateway.ready ? 'accent' : 'amber'} data-testid="gateway-ready">
          {gateway.ready ? 'ready' : 'not ready'}</Badge>
        <Badge tone={gateway.depositsOffered ? 'accent' : 'amber'} data-testid="gateway-deposits">
          {gateway.depositsOffered ? 'this node offers deposits' : 'this node offers no deposits yet'}</Badge>
      </div>
      {!gateway.depositsOffered && gateway.depositsNotOffered && (
        <p className="text-xs text-muted" data-testid="gateway-deposits-reason">{gateway.depositsNotOffered}</p>)}
      {digest ? (
        <p className="text-xs text-muted" data-testid="manifest-digest">Deployment manifest{' '}
          <Mono title={digest}>{digest}</Mono>
          {href && <>{' '}<a href={href} target="_blank" rel="noopener noreferrer" data-testid="manifest-exit-link"
            className="font-medium text-accent-strong hover:underline">Exit app pinned to this manifest</a></>}
        </p>
      ) : (
        <p className="text-xs text-muted" data-testid="manifest-digest-none">This node serves no deployment manifest
          yet.</p>
      )}
    </div>
  );
}
