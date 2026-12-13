import clsx from 'clsx';
import { BadgeCheck, FileSignature, Landmark, PenLine, ShieldAlert } from 'lucide-react';
import { useEffect, useState } from 'react';
import { Compose } from './components/Compose';
import { ImportRequest, SigningSession } from './components/Session';
import { VerifierPage } from './components/Verifier';
import { controlledVaults, VaultOverview, VaultPicker } from './components/Vaults';
import { ConsoleProvider, useConsole } from './state';
import { Badge, Card, EmptyState, ErrorBox, LiveDot, Logo, Skeleton } from './ui';

type Page = 'vaults' | 'command' | 'verifier';

function Shell() {
  const { info, bootError, config, session } = useConsole();
  const [page, setPage] = useState<Page>('vaults');
  const vaults = info ? controlledVaults(info.vaults) : [];
  const [selected, setSelected] = useState('');
  useEffect(() => {
    if (!selected && vaults[0]) setSelected(vaults[0].vaultId);
  }, [selected, vaults]);
  useEffect(() => {
    if (session) setPage('command');
  }, [session?.commandId]); // eslint-disable-line react-hooks/exhaustive-deps
  const vault = vaults.find((entry) => entry.vaultId === selected);
  return (
    <div className="min-h-screen">
      <header className="sticky top-0 z-10 border-b border-line bg-surface/90 backdrop-blur">
        <div className="mx-auto flex max-w-6xl flex-wrap items-center gap-3 px-4 py-3">
          <Logo size={30} />
          <div className="min-w-0">
            <div className="font-display text-lg font-semibold leading-tight">Issuer console</div>
            <div className="text-[11px] text-faint">Yano X asset controls (ADR-066)</div>
          </div>
          <nav className="ml-4 flex gap-1" aria-label="Pages">
            {([['vaults', 'Controlled vaults', Landmark], ['command', 'Command', PenLine],
              ['verifier', 'Verifier', BadgeCheck]] as const).map(([id, label, Icon]) => (
              <button key={id} type="button" onClick={() => setPage(id)} data-testid={`page-${id}`}
                aria-current={page === id ? 'page' : undefined}
                className={clsx('flex items-center gap-1.5 rounded-xl px-3 py-1.5 text-sm font-medium transition',
                  page === id ? 'bg-raised text-ink' : 'text-muted hover:text-ink')}>
                <Icon size={15} /> {label}
                {id === 'command' && session && <Badge tone="accent">{session.signatures.length} sig</Badge>}
              </button>
            ))}
          </nav>
          <div className="ml-auto flex items-center gap-2 text-xs text-muted">
            {info && <><LiveDot /> <span data-testid="chain-id">{info.chainId}</span> · height{' '}
              <span className="font-mono">{info.committed.height}</span></>}
            {config?.networkLabel && <Badge>{config.networkLabel}</Badge>}
          </div>
        </div>
      </header>
      <main className="mx-auto max-w-6xl space-y-6 px-4 py-6">
        {bootError && <ErrorBox data-testid="boot-error">{bootError}</ErrorBox>}
        {!info && !bootError && <Skeleton className="h-40 w-full" />}
        {info?.exitMode?.frozen && <ErrorBox>The ledger is in exit mode: issuer commands no longer apply.</ErrorBox>}
        {info && vaults.length === 0 && (
          <EmptyState icon={<ShieldAlert size={18} />} title="No controlled vaults">
            No vault on this chain declares issuer controls (ADR-066 D2). A co-signer can still open a signing request
            under Command.</EmptyState>
        )}
        {info && page === 'vaults' && vaults.length > 0 && (<>
          <VaultPicker vaults={vaults} selected={selected} onSelect={setSelected} />
          {vault && <VaultOverview vault={vault} />}
        </>)}
        {info && page === 'verifier' && <VerifierPage />}
        {info && page === 'command' && (session ? <SigningSession request={session} /> : (
          <div className="grid gap-6 lg:grid-cols-[minmax(0,1.4fr)_minmax(0,1fr)]">
            <div className="space-y-4">
              {vaults.length > 0 && <VaultPicker vaults={vaults} selected={selected} onSelect={setSelected} />}
              {vault && <Compose key={vault.vaultId} vault={vault} />}
            </div>
            <Card className="space-y-3 p-5">
              <h2 className="flex items-center gap-2 text-lg font-semibold"><FileSignature size={18} className="text-accent" />
                Co-sign a request</h2>
              <p className="text-xs text-muted">Another signer composed a command and sent you its signing request (a .json
                file or text). Open it to see exactly what it signs, then sign with your wallet and send it back.</p>
              <ImportRequest mode="open" />
            </Card>
          </div>
        ))}
        <p className="text-center text-[11px] text-faint">This console is a convenience: the ledger checks every
          signature, threshold and expiry itself. It talks only to the configured node; wallets keep the keys.</p>
      </main>
    </div>
  );
}

export default function App() {
  return <ConsoleProvider><Shell /></ConsoleProvider>;
}
