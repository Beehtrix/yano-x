import { useQuery, useQueryClient } from '@tanstack/react-query';
import { LogOut, Wallet } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { ActionSheet } from './components/ActionSheet';
import { DeploymentPanel, TrustPanel } from './components/DeploymentPanel';
import { ExitsPanel, HelpVaultPanel } from './components/Exits';
import { ForcedPanel, type WalletKeys } from './components/ForcedPanel';
import { SnapshotPanel, type LoadedSnapshot } from './components/SnapshotPanel';
import { WalletPicker } from './components/WalletPicker';
import { useNow } from './hooks';
import { paymentKeyHash } from './lib/address';
import { createBuilder, type Exit } from './lib/api';
import { loadConfig, normalizeBuilderUrl, saveBuilder, type AppConfig } from './lib/config';
import { deploymentOf, documentPin, manifestPin, withDocumentVaults } from './lib/deployment';
import type { FlowInput, FlowOptions } from './lib/flow';
import { fromHex, toHex } from './lib/hex';
import { KIND_LABELS } from './lib/kinds';
import { ownershipOf } from './lib/ownership';
import { connectWallet, installedWallets, readWalletView, type ConnectedWallet } from './lib/wallet';
import { Button, Card, ErrorBox, Field, inputClass, Logo, Skeleton } from './ui';

interface WalletState {
  wallet: ConnectedWallet;
  /** Addresses sent to discovery: used, change and reward (hex). */
  discoveryAddresses: string[];
  keys: WalletKeys;
}

function errorText(error: unknown): string | null {
  return error ? (error instanceof Error ? error.message : String(error)) : null;
}

export default function App({ initialConfig }: { initialConfig?: AppConfig }) {
  const [config, setConfig] = useState<AppConfig | null>(initialConfig ?? null);
  const [configError, setConfigError] = useState<string | null>(null);
  useEffect(() => {
    if (!config && !configError) {
      void loadConfig(window.location).then(setConfig, (error) => setConfigError(errorText(error) ?? 'unknown error'));
    }
  }, [config, configError]);
  // Item 32: without the site's own configuration (its manifest pin and fee cap) nothing is built or signed.
  if (configError) {
    return (
      <div className="mx-auto max-w-5xl space-y-3 px-4 py-5" data-testid="config-error">
        <ErrorBox>This site's configuration could not be loaded: {configError}. Without it the page cannot tell which
          deployment and fee cap the site uses, so it builds and signs nothing.</ErrorBox>
        <Button onClick={() => window.location.reload()} data-testid="config-reload">Reload</Button>
      </div>
    );
  }
  if (!config) return <div className="mx-auto max-w-5xl p-4"><Skeleton className="h-24" /></div>;
  return <Main config={config} onBuilderUrl={(url) => setConfig({ ...config, ignoredBuilderUrl: null,
    builderUrl: url || (config.fileBuilderUrl ?? ''), builderSource: url ? 'saved' : 'file' })} />;
}

function Main({ config, onBuilderUrl }: { config: AppConfig; onBuilderUrl: (url: string) => void }) {
  const builder = useMemo(() => createBuilder(config.builderUrl), [config.builderUrl]);
  const queryClient = useQueryClient();
  const now = useNow();
  const [state, setState] = useState<WalletState | null>(null);
  const [picking, setPicking] = useState(false);
  const [snapshot, setSnapshot] = useState<LoadedSnapshot | null>(null);
  const [accountIds, setAccountIds] = useState<string[]>([]);
  const [claimIds, setClaimIds] = useState<string[]>([]);
  const [flow, setFlow] = useState<FlowInput | null>(null);

  const manifest = useQuery({ queryKey: ['manifest', config.builderUrl], queryFn: builder.manifest, staleTime: 60_000 });
  const status = useQuery({ queryKey: ['status', config.builderUrl], queryFn: builder.status, refetchInterval: 15_000 });
  // The served manifest's pin; a builder serving another manifest than the site pins is refused outright.
  const pin = useMemo(() => (manifest.data ? manifestPin(manifest.data) : null), [manifest.data]);
  const pinMismatch = !!config.manifestPin && !!pin && pin !== config.manifestPin;
  // ADR-072 D8: a link's pin is the digest the user's own node publishes for its manifest document. It can only add a
  // refusal, and with it the deployment is read from that document alone.
  const documentDigest = useMemo(() => (manifest.data ? documentPin(manifest.data) : null), [manifest.data]);
  const linkPinMismatch = !!config.linkPin && !!documentDigest && documentDigest !== config.linkPin;
  const refused = pinMismatch || linkPinMismatch;
  const deployment = useMemo(() => {
    if (refused) return null;
    try {
      return manifest.data ? deploymentOf(manifest.data, !!config.linkPin) : null;
    } catch {
      return null;
    }
  }, [manifest.data, refused, config.linkPin]);
  const discover = useQuery({
    queryKey: ['discover', config.builderUrl, state?.discoveryAddresses, accountIds, claimIds, snapshot?.name,
      snapshot?.size],
    enabled: !!state && !!deployment,
    queryFn: () => builder.discover({ addresses: state!.discoveryAddresses,
      ...(accountIds.length ? { accountIds } : {}), ...(claimIds.length ? { claimIds } : {}),
      ...(snapshot ? { snapshot: snapshot.data } : {}) }),
    refetchInterval: 60_000
  });

  const connect = async (descriptor: { key: string; name: string; icon: string }) => {
    if (!deployment) throw new Error('The deployment is not loaded yet.');
    const wallet = await connectWallet(descriptor, deployment.networkId);
    const view = await readWalletView(wallet.api);
    const ownership = ownershipOf(view, deployment.networkId, deployment.plbScriptHashes);
    const change = view.changeAddress;
    const payable = [change, ...view.addresses.map(toHex)]
      .filter((hex, i, all) => all.indexOf(hex) === i && paymentKeyHash(fromHex(hex)) !== null);
    const changeKey = paymentKeyHash(fromHex(change));
    const paymentKeys = [...ownership.paymentKeys].sort((a, b) => (a === changeKey ? -1 : b === changeKey ? 1 : 0));
    setState({ wallet, discoveryAddresses: view.addressHex,
      keys: { addresses: payable, paymentKeys, stakeKeys: [...ownership.stakeKeys] } });
  };

  const options: FlowOptions | null = state && deployment && manifest.data ? {
    builder, wallet: state.wallet, deployment, manifest: manifest.data, snapshot: snapshot?.data ?? null,
    maxFeeLovelace: config.maxFeeLovelace
  } : null;
  const exits = discover.data?.exits;
  const mode = discover.data?.mode ?? status.data?.mode;

  return (
    <div className="mx-auto max-w-5xl space-y-4 px-4 py-5">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Logo size={34} />
          <div>
            <h1 className="text-xl font-semibold">Exit</h1>
            <p className="text-xs text-muted">Take your funds out with your own wallet, from Cardano and saved data.</p>
          </div>
        </div>
        {state ? (
          <div className="flex items-center gap-2 text-sm" data-testid="wallet-connected">
            <Wallet size={16} className="text-accent" /> {state.wallet.name}
            <Button variant="subtle" onClick={() => setState(null)} aria-label="Disconnect"><LogOut size={15} /></Button>
          </div>
        ) : (
          <Button onClick={() => setPicking(true)} disabled={!deployment} data-testid="connect-wallet">
            <Wallet size={15} /> Connect wallet</Button>
        )}
      </header>

      <BuilderSetting config={config} onChange={onBuilderUrl} />
      <BuilderWarnings config={config} />
      <TrustPanel manifest={refused ? null : manifest.data} />

      {manifest.error ? <ErrorBox data-testid="manifest-error">Cannot load the deployment from the builder:{' '}
        {errorText(manifest.error)}</ErrorBox>
        : pinMismatch ? <ErrorBox data-testid="pin-mismatch">This builder serves another deployment manifest than
          this site pins, so it is refused. Pinned: <span className="break-all font-mono">{config.manifestPin}</span>;
          served: <span className="break-all font-mono">{pin}</span>. Use this site's builder, or a builder for the
          same deployment.</ErrorBox>
        : linkPinMismatch ? <ErrorBox data-testid="link-pin-mismatch">This builder serves a different manifest than
          the link expects, so it is refused. The link expects:{' '}
          <span className="break-all font-mono">{config.linkPin}</span>; the builder serves:{' '}
          <span className="break-all font-mono">{documentDigest}</span>. Open the exit app again from your payments node's link,
          or use a builder for the deployment the link names.</ErrorBox>
        : manifest.data && !deployment ? <ErrorBox>The builder's manifest has no usable network id.</ErrorBox>
          : !manifest.data || !deployment ? <Skeleton className="h-40" />
            : (
              <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)]">
                <div className="space-y-4">
                  <DeploymentPanel manifest={manifest.data} status={status.data} statusError={errorText(status.error)}
                    deployment={deployment} builderUrl={config.builderUrl} now={now} pin={pin}
                    pinned={!!config.manifestPin} nodeDigest={documentDigest} linkPinned={!!config.linkPin} />
                  <SnapshotPanel snapshot={snapshot} onSnapshot={setSnapshot} accountIds={accountIds}
                    onAccountIds={setAccountIds} claimIds={claimIds} onClaimIds={setClaimIds} />
                </div>
                <div className="space-y-4">
                  <ExitsPanel exits={exits} loading={discover.isLoading} error={errorText(discover.error)}
                    connected={!!state} now={now} onAct={(exit: Exit) => setFlow({ action: exit.action, exit,
                      title: `Exit: ${KIND_LABELS[exit.kind] ?? exit.kind}` })} />
                  <HelpVaultPanel exits={exits} status={status.data} connected={!!state} now={now}
                    onAct={(exit) => setFlow({ action: exit.action, exit, title: `Help the vault: ${KIND_LABELS[exit.kind] ?? exit.kind}` })} />
                  {mode !== 'EXIT' || (exits ?? []).some((e) => e.kind === 'FORCED_BURN') ? (
                    <ForcedPanel manifest={config.linkPin ? withDocumentVaults(manifest.data) : manifest.data}
                      deployment={deployment} keys={state?.keys ?? null}
                      extraAccountIds={accountIds} now={now} onAct={setFlow} accounts={discover.data?.accounts}
                      releases={mode === 'EXIT' ? [] : (exits ?? []).filter((e) => e.kind === 'FORCED_RELEASE')}
                      burns={(exits ?? []).filter((e) => e.kind === 'FORCED_BURN')} />
                  ) : null}
                </div>
              </div>
            )}

      {picking && <WalletPicker wallets={installedWallets()} onConnect={connect} onClose={() => setPicking(false)} />}
      {flow && options && <ActionSheet input={flow} options={options} onClose={() => setFlow(null)}
        onDone={() => void queryClient.invalidateQueries({ queryKey: ['discover'] })} />}
      <footer className="pb-6 text-center text-[11px] text-faint">No analytics. Nothing leaves this page except calls to
        the builder and your wallet.</footer>
    </div>
  );
}

/**
 * Without a manifest pin, a link cannot change the builder, and a builder chosen in this page is used under a
 * warning: its manifest decides which script addresses count as the deployment's.
 */
function BuilderWarnings({ config }: { config: AppConfig }) {
  const override = !config.manifestPin && config.builderSource !== 'file';
  if (!override && !config.ignoredBuilderUrl) return null;
  return (
    <div role="alert" className="space-y-1 rounded-xl border border-amber/30 bg-amber/10 px-3 py-2 text-sm text-amber">
      {override && <p data-testid="builder-override-warning"><b>Another builder than this site's.</b> This site pins
        no deployment manifest, so the builder you chose decides which scripts this page treats as the deployment's.
        Your wallet's own funds are still checked, but a payout could go to a look-alike script. Use it only if you
        trust it, or clear the field to return to this site's builder.</p>}
      {config.ignoredBuilderUrl && <p data-testid="builder-url-ignored" className="break-all">The link asked for the
        builder {config.ignoredBuilderUrl}. This site pins no deployment manifest, so a link cannot change the builder;
        type it above if you trust it.</p>}
    </div>
  );
}

function BuilderSetting({ config, onChange }: { config: AppConfig; onChange: (url: string) => void }) {
  const [value, setValue] = useState(config.builderUrl);
  const [error, setError] = useState<string | null>(null);
  return (
    <Card className="p-3">
      <form className="flex flex-wrap items-end gap-2" onSubmit={(event) => {
        event.preventDefault();
        try {
          const url = normalizeBuilderUrl(value);
          saveBuilder(url || null);
          setError(null);
          onChange(url);
        } catch (failure) {
          setError(errorText(failure));
        }
      }}>
        <Field label="Builder" className="min-w-0 flex-1" hint={`Any exit builder for this deployment; empty means this
          site. From: ${config.builderSource === 'url' ? '?builder=' : config.builderSource === 'saved'
            ? 'your saved choice' : 'exit-app.json'}.`}>
          <input className={inputClass} value={value} placeholder="https://builder.example" data-testid="builder-url"
            onChange={(event) => setValue(event.target.value)} />
        </Field>
        <Button type="submit" variant="ghost" data-testid="builder-apply">Use</Button>
      </form>
      {error && <div className="mt-2"><ErrorBox>{error}</ErrorBox></div>}
    </Card>
  );
}
