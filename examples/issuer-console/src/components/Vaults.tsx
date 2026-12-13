/**
 * The controlled vaults and what the issuer can see of them: the admin, roles and powers with their M-of-N, the
 * current pause, an account's freeze and hold, the forced-transfer history and the issuer receipts of commands this
 * browser submitted (or looked up by command id). Every value is the node's committed view.
 */
import { useQuery } from '@tanstack/react-query';
import clsx from 'clsx';
import { BadgeCheck, Ban, Gavel, History, KeyRound, PauseCircle, Search, ShieldCheck, Users } from 'lucide-react';
import { useState } from 'react';
import type { AuthorityView, ControlsView, ForcedTransferView, VaultView } from '../lib/api';
import { formatUnits } from '../lib/amounts';
import { assetIdText, POWER_TEXT, ROLE_TEXT, short, vaultLabel } from '../lib/display';
import { describeCode, errorMessage } from '../lib/errors';
import { ACTION_TITLES, ACTION_TYPES } from '../lib/issuer';
import { receiptState } from '../lib/receipt';
import { useConsole } from '../state';
import { Badge, Button, Card, EmptyState, ErrorBox, Field, inputClass, Mono, Skeleton } from '../ui';
import { AccountField, AccountIds } from './Fields';

export function controlledVaults(vaults: VaultView[]): VaultView[] {
  return vaults.filter((vault) => !!vault.controls);
}

export function VaultPicker({ vaults, selected, onSelect }: { vaults: VaultView[]; selected: string;
  onSelect: (vaultId: string) => void }) {
  return (
    <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3" data-testid="vault-picker">
      {vaults.map((vault) => (
        <button key={vault.vaultId} type="button" onClick={() => onSelect(vault.vaultId)}
          data-testid={`vault-${vault.vaultId}`} aria-pressed={vault.vaultId === selected}
          className={clsx('rounded-2xl border bg-surface p-4 text-left transition hover:border-accent/50',
            vault.vaultId === selected ? 'border-accent shadow-[0_0_0_3px_rgba(19,134,106,0.12)]' : 'border-line')}>
          <div className="flex items-center justify-between gap-2">
            <span className="font-display text-lg font-semibold">{vaultLabel(vault)}</span>
            {vault.controls?.issuerPaused && <Badge tone="amber"><PauseCircle size={11} /> Paused</Badge>}
          </div>
          <Mono className="block truncate text-[10px]" title={vault.vaultId}>vault {short(vault.vaultId, 10)}</Mono>
          <div className="mt-2 flex flex-wrap gap-1">
            {vault.controls?.powers.map((power) => <Badge key={power} tone="cyan">{POWER_TEXT[power] ?? power}</Badge>)}
            {vault.controls && <Badge tone="violet">admin {vault.controls.admin.mOfN}</Badge>}
          </div>
        </button>
      ))}
    </div>
  );
}

function Keys({ authority }: { authority: AuthorityView }) {
  return (
    <span className="flex flex-col gap-0.5">
      {authority.keys.map((key) => <Mono key={key} className="break-all text-[11px]">{key}</Mono>)}
    </span>
  );
}

/** The admin, each role and the powers, current and as declared at genesis. */
export function ControlsCard({ vault, controls, declaredPowers }: { vault: VaultView; controls: ControlsView;
  declaredPowers?: string[] }) {
  const removed = (declaredPowers ?? []).filter((power) => !controls.powers.includes(power));
  return (
    <Card className="space-y-4 p-5" data-testid="controls-card">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h2 className="flex items-center gap-2 text-lg font-semibold"><ShieldCheck size={18} className="text-accent" />
            {vaultLabel(vault)} controls</h2>
          <Mono className="block break-all text-[11px]">{assetIdText(vault)}</Mono>
          <Mono className="block break-all text-[11px]">vault {vault.vaultId}</Mono>
        </div>
        <div className="flex flex-wrap gap-1" data-testid="powers">
          {controls.powers.map((power) => <Badge key={power} tone="cyan">{POWER_TEXT[power] ?? power}</Badge>)}
          {removed.map((power) => <Badge key={power} tone="default" title="Removed by the ledger's members (D6)">
            <s>{POWER_TEXT[power] ?? power}</s> removed</Badge>)}
        </div>
      </div>
      <div className={clsx('flex items-center gap-2 rounded-xl border px-3 py-2 text-sm',
        controls.issuerPaused ? 'border-amber/30 bg-amber/10 text-amber' : 'border-line/70 bg-surface-2 text-muted')}
        data-testid="pause-status">
        <PauseCircle size={15} />
        {controls.issuerPaused && controls.issuerPause
          ? <span>Paused by the issuer since height {controls.issuerPause.height} (command{' '}
            <Mono>{short(controls.issuerPause.commandId, 6)}</Mono>, reason hash <Mono>{short(controls.issuerPause.reasonHash, 6)}
            </Mono>): transfers and withdrawals refused; deposits, forced withdrawals and exits unaffected.</span>
          : <span>Not paused by the issuer.</span>}
      </div>
      <div className="overflow-x-auto rounded-xl border border-line">
        <table className="w-full min-w-[560px] text-sm" data-testid="authorities">
          <thead className="bg-surface-2 text-left text-[11px] uppercase tracking-wider text-faint">
            <tr><th className="px-3 py-2">Authority</th><th className="px-3 py-2">Power</th>
              <th className="px-3 py-2">M-of-N</th><th className="px-3 py-2">Key hashes</th></tr>
          </thead>
          <tbody className="divide-y divide-line/70">
            <tr className="align-top" data-testid="authority-admin">
              <td className="px-3 py-2 font-medium"><span className="flex items-center gap-1.5"><KeyRound size={13} /> Issuer
                admin</span><span className="text-[11px] text-faint">holds every role; assigns holders; rotates with the
                new admin</span></td>
              <td className="px-3 py-2 text-xs text-muted">all</td>
              <td className="px-3 py-2"><Badge tone="violet" data-testid="m-of-n">{controls.admin.mOfN}</Badge></td>
              <td className="px-3 py-2"><Keys authority={controls.admin} /></td>
            </tr>
            {(Object.keys(controls.roles) as (keyof ControlsView['roles'])[]).map((name) => {
              const role = controls.roles[name];
              return (
                <tr key={name} className={clsx('align-top', !role.enabled && 'opacity-60')} data-testid={`authority-${name}`}>
                  <td className="px-3 py-2 font-medium"><span className="flex items-center gap-1.5"><Users size={13} />
                    {ROLE_TEXT[name]}</span>{role.heldByAdmin && <span className="text-[11px] text-faint">held by the admin</span>}</td>
                  <td className="px-3 py-2 text-xs">{role.enabled ? <Badge tone="cyan">set</Badge>
                    : <Badge>not set</Badge>}</td>
                  <td className="px-3 py-2"><Badge tone="violet" data-testid="m-of-n">
                    {role.holder ? role.holder.mOfN : controls.admin.mOfN}</Badge></td>
                  <td className="px-3 py-2">{role.holder ? <Keys authority={role.holder} />
                    : <span className="text-xs text-faint">the admin's keys</span>}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {controls.powers.includes('KYC') && (
        <div className="space-y-1.5 rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-sm" data-testid="kyc-policy">
          <div className="font-medium">KYC policy</div>
          {controls.kycPolicy ? (<>
            <div className="flex flex-wrap gap-1">
              <Badge tone={controls.kycPolicy.requireSender ? 'amber' : 'default'}>to send: {controls.kycPolicy.requireSender
                ? 'required' : 'not required'}</Badge>
              <Badge tone={controls.kycPolicy.requireReceiver ? 'amber' : 'default'}>to receive: {controls.kycPolicy
                .requireReceiver ? 'required' : 'not required'}</Badge>
              <Badge>{controls.kycPolicy.verifiers.length} trusted verifier(s)</Badge>
            </div>
            <span className="flex flex-col gap-0.5">{controls.kycPolicy.verifiers.map((key) =>
              <Mono key={key} className="break-all text-[11px]" data-testid="kyc-policy-verifier">{key}</Mono>)}</span>
          </>) : <span className="text-xs text-muted">No policy set.</span>}
          {controls.kyc && <dl className="grid grid-cols-[auto_1fr] gap-x-3 text-xs" data-testid="kyc-split">
            <dt className="text-faint">In the ledger</dt><dd data-testid="kyc-ledger">{[
              controls.kyc.ledgerRequireSender && 'to send', controls.kyc.ledgerRequireReceiver && 'to receive']
              .filter(Boolean).join(' and ') || 'not required'}</dd>
            <dt className="text-faint">On Cardano (L1)</dt><dd data-testid="kyc-l1">{controls.kyc.l1Kyc === 'NONE'
              ? 'none: the token\'s own L1 rules check no KYC' : 'unknown: its L1 rules may check KYC on exit'}</dd>
          </dl>}
          <p className="text-[11px] text-faint">A forced transfer's destination must always be verified. Deposits,
            withdrawals, forced withdrawals and exits are never gated by KYC.</p>
        </div>
      )}
      <p className="text-[11px] text-faint">Powers are fixed at genesis and never widened; the ledger's members can remove
        them (ASSET_CONTROLS_RELAX). The admin may sign any action in place of its role holder. The ledger checks every
        signature: this console is a convenience.</p>
    </Card>
  );
}

/** An account's freeze and hold for this vault. The API lists no frozen accounts, so the issuer checks one by one. */
/** The accounts frozen for this vault now, most recently first frozen first (vaults/{id}/frozen). */
export function FrozenAccounts({ vault }: { vault: VaultView }) {
  const { api, info } = useConsole();
  const [before, setBefore] = useState(0);
  const page = useQuery({ queryKey: ['vault-frozen', api?.chainId, vault.vaultId, before],
    queryFn: () => api!.frozen(vault.vaultId, before), enabled: !!api, refetchInterval: before === 0 ? 10_000 : false });
  const networkId = info?.intentDomain.addressNetworkId ?? 0;
  return (
    <Card className="space-y-3 p-5" data-testid="frozen-accounts">
      <h3 className="flex items-center gap-2 font-semibold"><Ban size={16} className="text-rose" /> Frozen accounts</h3>
      {page.isLoading && <Skeleton className="h-12 w-full" />}
      {page.isError && <ErrorBox>{errorMessage(page.error)}</ErrorBox>}
      {page.data && !page.data.freezeEffective && <p className="text-xs text-amber" data-testid="freeze-inert">The
        vault's FREEZE power is not set (removed by the members): these freezes refuse nothing now.</p>}
      {/* W9: "none" only once the cursor is exhausted; a page can be empty while older entries remain. */}
      {page.data && page.data.frozen.length === 0 && (page.data.nextBefore
        ? <p className="text-sm text-muted" data-testid="frozen-partial">None on this page; older entries remain.</p>
        : <p className="text-sm text-muted" data-testid="frozen-none">No account is frozen
          {before ? ' among the older entries' : ''}.</p>)}
      <ul className="space-y-2">
        {page.data?.frozen.map((entry) => (
          <li key={entry.accountId} className="space-y-1 rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-xs"
            data-testid={`frozen-${entry.accountId}`}>
            <AccountIds accountId={entry.accountId} networkId={networkId} testId="frozen-account" />
            <div className="text-faint">since height {entry.height}, command <Mono>{short(entry.commandId, 6)}</Mono>,
              reason hash <Mono>{short(entry.reasonHash, 6)}</Mono></div>
          </li>
        ))}
      </ul>
      {page.data && (page.data.nextBefore || before > 0) && (
        <div className="flex gap-2">
          {before > 0 && <Button variant="subtle" onClick={() => setBefore(0)}>Newest</Button>}
          {page.data.nextBefore && <Button variant="subtle" onClick={() => setBefore(page.data!.nextBefore!)}>Older</Button>}
        </div>
      )}
    </Card>
  );
}

export function AccountCheck({ vault }: { vault: VaultView }) {
  const [text, setText] = useState('');
  return (
    <Card className="space-y-3 p-5" data-testid="account-check">
      <h3 className="flex items-center gap-2 font-semibold"><Search size={16} className="text-accent" /> Check an account</h3>
      <AccountField label="Account" value={text} onChange={setText} vaultId={vault.vaultId} decimals={vault.decimals}
        ticker={vaultLabel(vault)} testId="check-account" kyc={vault.controls?.powers.includes('KYC')} />
      <p className="text-[11px] text-faint">An account's registration, balance, freeze, hold and KYC for this asset.</p>
    </Card>
  );
}

/**
 * The vault's forced transfers, newest first. The node scans a bounded number of records per call and the filter by
 * vault is applied here too, so pages are followed by {@code nextBefore} until records are found or the first record
 * is reached; "none" is said only when the whole history was scanned (V8).
 */
export function ForcedTransferHistory({ vault }: { vault: VaultView }) {
  const { api, info } = useConsole();
  const [start, setStart] = useState(0);
  const MAX_PAGES = 16;
  const page = useQuery({
    queryKey: ['forced-transfers', api?.chainId, vault.vaultId, start],
    queryFn: async () => {
      const records: ForcedTransferView[] = [];
      let before = start;
      let next = 0;
      for (let i = 0; i < MAX_PAGES; i++) {
        const read = await api!.forcedTransfers(before, 64, vault.vaultId);
        records.push(...read.forcedTransfers.filter((record) => record.vaultId === vault.vaultId));
        next = read.nextBefore;
        if (!next || records.length > 0) break;
        before = next;
      }
      return { records, nextBefore: next };
    },
    enabled: !!api,
    refetchInterval: start === 0 ? 10_000 : false,
  });
  const records = page.data?.records ?? [];
  const networkId = info?.intentDomain.addressNetworkId ?? 0;
  return (
    <Card className="space-y-3 p-5" data-testid="forced-history">
      <h3 className="flex items-center gap-2 font-semibold"><Gavel size={16} className="text-rose" /> Forced transfers</h3>
      {page.isLoading && <Skeleton className="h-16 w-full" />}
      {page.isError && <ErrorBox>{errorMessage(page.error)}</ErrorBox>}
      {page.data && records.length === 0 && (page.data.nextBefore
        ? <p className="text-sm text-muted" data-testid="forced-partial">None among the records scanned so far.</p>
        : <p className="text-sm text-muted" data-testid="forced-none">None{start ? ' older' : ''}: the whole history was
          scanned.</p>)}
      <ul className="space-y-2">
        {records.map((record) => (
          <li key={record.sequence} className="space-y-1 rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-xs"
            data-testid={`forced-${record.sequence}`}>
            <div className="flex flex-wrap items-center gap-2"><Badge tone="rose">#{record.sequence}</Badge>
              <b>{formatUnits(record.amount, vault.decimals)} {vaultLabel(vault)}</b>
              <span className="text-faint">at height {record.height}, command <Mono>{short(record.commandId, 6)}</Mono></span></div>
            <div className="grid gap-2 sm:grid-cols-2">
              <div><span className="text-faint">From</span><AccountIds accountId={record.from} networkId={networkId}
                testId="forced-from" /></div>
              <div><span className="text-faint">To</span><AccountIds accountId={record.to} networkId={networkId}
                testId="forced-to" /></div>
            </div>
            <div className="text-faint">Reason hash <Mono className="break-all">{record.reasonHash}</Mono></div>
          </li>
        ))}
      </ul>
      {page.data && (page.data.nextBefore > 0 || start > 0) && (
        <div className="flex gap-2">
          {start > 0 && <Button variant="subtle" onClick={() => setStart(0)}>Newest</Button>}
          {page.data.nextBefore > 0 && <Button variant="subtle" onClick={() => setStart(page.data!.nextBefore)}
            data-testid="forced-older">{records.length ? 'Older' : 'Keep scanning'}</Button>}
        </div>
      )}
    </Card>
  );
}

/**
 * One command's receipt, polled until it is final. The receipt is the command's result (one per command id): a
 * second copy of the same command changes nothing. {@code notAfterMs} null: a looked-up id whose expiry this browser
 * does not know, so no receipt reads "No receipt yet", never as final (U6).
 */
export function ReceiptLine({ vaultId, commandId, notAfterMs, title }: { vaultId: string; commandId: string;
  notAfterMs: number | null; title: string }) {
  const { api } = useConsole();
  const receipt = useQuery({
    queryKey: ['issuer-receipt', api?.chainId, vaultId, commandId],
    queryFn: async () => {
      const view = await api!.issuerReceipt(vaultId, commandId);
      // Without a receipt, the committed block's time tells whether the absence is final (W12).
      const blockTimeMs = !view.found && notAfterMs !== null
        ? await api!.blockTime(view.committed.height).catch(() => null) : null;
      return { view, blockTimeMs };
    },
    enabled: !!api,
    refetchInterval: (query) => {
      const data = query.state.data;
      if (!data) return 2_000;
      const state = receiptState(data.view, vaultId, commandId, notAfterMs, data.blockTimeMs).state;
      return state === 'pending' || (state === 'none' && notAfterMs === null) ? 3_000 : false;
    },
  });
  const state = receipt.data ? receiptState(receipt.data.view, vaultId, commandId, notAfterMs, receipt.data.blockTimeMs)
    : null;
  const reason = receipt.data?.view.receipt?.reasonText;
  return (
    <li className="space-y-1 rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-xs"
      data-testid={`receipt-${commandId}`}>
      <div className="flex flex-wrap items-center gap-2">
        <b>{title}</b><Mono>{short(commandId, 8)}</Mono>
        {!state && (receipt.isError ? <Badge tone="amber">unavailable</Badge> : <Badge>reading…</Badge>)}
        {state?.state === 'pending' && <Badge data-testid="receipt-outcome" title={state.text}>
          {state.text ?? 'waiting for its block'}</Badge>}
        {state?.state === 'accepted' && <Badge tone="accent" data-testid="receipt-outcome">Command applied at height
          {' '}{state.height}</Badge>}
        {state?.state === 'rejected' && <Badge tone="rose" data-testid="receipt-outcome">Command refused: {state.code}</Badge>}
        {state?.state === 'none' && <Badge tone="amber" data-testid="receipt-outcome">
          {notAfterMs === null ? 'No receipt yet' : 'No receipt'}</Badge>}
        {state?.state === 'inconsistent' && <Badge tone="rose" data-testid="receipt-outcome">Inconsistent</Badge>}
      </div>
      {state?.state === 'rejected' && <p className="text-rose" data-testid="receipt-reason">
        {describeCode(state.code) ?? reason ?? 'The ledger refused it.'}</p>}
      {(state?.state === 'accepted' || state?.state === 'rejected') && <p className="text-[11px] text-faint">One receipt
        per command id: it is this command's result; a second copy of the same command changed nothing.</p>}
      {state?.state === 'none' && notAfterMs !== null && <p className="text-muted">{state.text}</p>}
      {state?.state === 'inconsistent' && <p className="text-muted">{state.text}</p>}
    </li>
  );
}

export function IssuerReceipts({ vault }: { vault: VaultView }) {
  const { api, history } = useConsole();
  const [lookup, setLookup] = useState('');
  const [shown, setShown] = useState<string | null>(null);
  const [before, setBefore] = useState(0);
  const page = useQuery({ queryKey: ['vault-receipts', api?.chainId, vault.vaultId, before],
    queryFn: () => api!.receipts(vault.vaultId, before), enabled: !!api, refetchInterval: before === 0 ? 5_000 : false });
  const listed = new Set(page.data?.receipts.map((receipt) => receipt.commandId) ?? []);
  // Commands this browser submitted that the node's page does not show yet (pending, or without a receipt).
  const mine = history.filter((entry) => entry.vaultId === vault.vaultId && !listed.has(entry.commandId));
  const titles = new Map(history.map((entry) => [entry.commandId, entry.title]));
  const valid = /^[0-9a-f]{64}$/.test(lookup.trim().toLowerCase());
  return (
    <Card className="space-y-3 p-5" data-testid="issuer-receipts">
      <h3 className="flex items-center gap-2 font-semibold"><History size={16} className="text-accent" /> Issuer receipts</h3>
      {page.isError && <ErrorBox>{errorMessage(page.error)}</ErrorBox>}
      {page.data && page.data.receipts.length === 0 && mine.length === 0 && !shown && (
        <EmptyState icon={<Ban size={18} />} title="No issuer receipts">
          The ledger writes a receipt for every authenticated command, applied or refused.</EmptyState>)}
      <ul className="space-y-2" data-testid="vault-receipts">
        {page.data?.receipts.map((receipt) => (
          <li key={receipt.sequence} className="space-y-1 rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-xs"
            data-testid={`listed-receipt-${receipt.commandId}`}>
            <div className="flex flex-wrap items-center gap-2">
              <b>{titles.get(receipt.commandId) ?? ACTION_TITLES[ACTION_TYPES[receipt.action]] ?? `action ${receipt.action}`}</b>
              <Mono>{short(receipt.commandId, 8)}</Mono>
              {receipt.outcome === 'ACCEPTED'
                ? <Badge tone="accent" data-testid="receipt-outcome">Command applied at height {receipt.height}</Badge>
                : <Badge tone="rose" data-testid="receipt-outcome">Command refused: {receipt.reason}</Badge>}
            </div>
            {receipt.outcome === 'REJECTED' && <p className="text-rose">{describeCode(receipt.reason)
              ?? receipt.reasonText ?? 'The ledger refused it.'}</p>}
            {receipt.reasonHash && <p className="text-faint">Reason hash <Mono className="break-all">{receipt.reasonHash}
            </Mono></p>}
          </li>
        ))}
      </ul>
      {page.data && (page.data.nextBefore || before > 0) && (
        <div className="flex gap-2">
          {before > 0 && <Button variant="subtle" onClick={() => setBefore(0)}>Newest</Button>}
          {page.data.nextBefore && <Button variant="subtle" onClick={() => setBefore(page.data!.nextBefore!)}>Older</Button>}
        </div>
      )}
      <ul className="space-y-2">
        {shown && <ReceiptLine vaultId={vault.vaultId} commandId={shown} notAfterMs={null} title="Looked up" />}
        {mine.map((entry) => <ReceiptLine key={entry.commandId} vaultId={entry.vaultId} commandId={entry.commandId}
          notAfterMs={entry.notAfterMs} title={entry.title} />)}
      </ul>
      <form className="flex flex-wrap items-end gap-2" onSubmit={(event) => { event.preventDefault();
        if (valid) setShown(lookup.trim().toLowerCase()); }}>
        <Field label="Look up a command id" className="min-w-[260px] flex-1">
          <input className={clsx(inputClass, 'font-mono text-[12px]')} value={lookup} spellCheck={false}
            onChange={(event) => setLookup(event.target.value)} placeholder="64 hex characters" data-testid="receipt-lookup" />
        </Field>
        <Button type="submit" variant="ghost" disabled={!valid}>Look up</Button>
      </form>
    </Card>
  );
}

/** Every verifier any policy ever listed (known verifiers), and whether this asset trusts it now. */
export function KnownVerifiers({ vault }: { vault: VaultView }) {
  const { api } = useConsole();
  const [before, setBefore] = useState(0);
  const page = useQuery({ queryKey: ['kyc-verifiers', api?.chainId, before], queryFn: () => api!.kycVerifiers(before),
    enabled: !!api, refetchInterval: before === 0 ? 15_000 : false });
  return (
    <Card className="space-y-3 p-5" data-testid="known-verifiers">
      <h3 className="flex items-center gap-2 font-semibold"><BadgeCheck size={16} className="text-accent" /> Known KYC
        verifiers</h3>
      {page.isLoading && <Skeleton className="h-12 w-full" />}
      {page.isError && <ErrorBox>{errorMessage(page.error)}</ErrorBox>}
      {page.data && page.data.verifiers.length === 0 && <p className="text-sm text-muted">No verifier has been listed by
        any policy.</p>}
      <ul className="space-y-1.5">
        {page.data?.verifiers.map((entry) => {
          const trusted = entry.trustedBy.includes(vault.vaultId);
          return (
            <li key={entry.verifier} className="flex flex-wrap items-center gap-2 text-xs" data-testid={`verifier-${entry.verifier}`}>
              <Mono className="break-all text-[11px]">{entry.verifier}</Mono>
              <Badge tone={trusted ? 'accent' : 'default'} data-testid="verifier-trust">
                {trusted ? `trusted by ${vaultLabel(vault)}` : `not trusted by ${vaultLabel(vault)}`}</Badge>
              {entry.trustedBy.length > (trusted ? 1 : 0) && <span className="text-faint">and {entry.trustedBy.length
                - (trusted ? 1 : 0)} other asset(s)</span>}
            </li>
          );
        })}
      </ul>
      <p className="text-[11px] text-faint">A verifier stays known once listed, so its revocations are kept even while no
        asset trusts it.</p>
      {page.data?.nextBefore ? <Button variant="subtle" onClick={() => setBefore(page.data!.nextBefore!)}>Older</Button>
        : before > 0 && <Button variant="subtle" onClick={() => setBefore(0)}>Newest</Button>}
    </Card>
  );
}

export function VaultOverview({ vault }: { vault: VaultView }) {
  const { api } = useConsole();
  const detail = useQuery({ queryKey: ['vault-controls', api?.chainId, vault.vaultId],
    queryFn: () => api!.vaultControls(vault.vaultId), enabled: !!api, refetchInterval: 5_000 });
  const controls = detail.data?.controls ?? vault.controls;
  if (!controls) return null;
  return (
    <div className="grid gap-6 lg:grid-cols-[minmax(0,1.4fr)_minmax(0,1fr)]">
      <div className="space-y-6">
        <ControlsCard vault={vault} controls={controls} declaredPowers={detail.data?.declared?.powers} />
        <ForcedTransferHistory vault={vault} />
      </div>
      <div className="space-y-6">
        <IssuerReceipts vault={vault} />
        {controls.powers.includes('FREEZE') && <FrozenAccounts vault={vault} />}
        <AccountCheck vault={vault} />
        {controls.powers.includes('KYC') && <KnownVerifiers vault={vault} />}
      </div>
    </div>
  );
}
