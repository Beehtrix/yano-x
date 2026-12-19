/**
 * The inputs a command is composed from: an account (an account id as bech32 or hex, or an address), shown with its
 * bech32 and hex forms and its state for the vault; a set of key hashes; and a reason whose hash only goes on the
 * ledger.
 */
import { useQuery } from '@tanstack/react-query';
import clsx from 'clsx';
import { Ban, CheckCircle2, Lock, UserX } from 'lucide-react';
import { accountStatus, resolveAccount, type AccountStatus, type ResolvedAccount } from '../flows';
import { formatUnits } from '../lib/amounts';
import { addressBytes } from '../lib/wallet';
import { credentialFromAddress } from '../lib/credential';
import { accountIdBech32 } from '../lib/ids';
import { reasonHash } from '../lib/issuer';
import { errorMessage } from '../lib/errors';
import { useConsole } from '../state';
import { Badge, Copy, Field, inputClass, Mono } from '../ui';

export function useResolved(text: string, networkId: number): { account: ResolvedAccount | null; problem: string | null } {
  if (!text.trim()) return { account: null, problem: null };
  try {
    return { account: resolveAccount(text, networkId), problem: null };
  } catch (error) {
    return { account: null, problem: (error as Error).message };
  }
}

/** The account's registration, balance and controls for one vault, polled while shown. */
export function useAccountStatus(accountId: string | null, vaultId: string): { status: AccountStatus | null;
  loading: boolean; error: string | null } {
  const { api } = useConsole();
  const account = useQuery({ queryKey: ['account', api?.chainId, accountId], queryFn: () => api!.account(accountId!),
    enabled: !!api && !!accountId, refetchInterval: 10_000 });
  const controls = useQuery({ queryKey: ['account-controls', api?.chainId, accountId],
    queryFn: () => api!.accountControls(accountId!), enabled: !!api && !!accountId, refetchInterval: 10_000 });
  if (!accountId) return { status: null, loading: false, error: null };
  const failed = account.error ?? controls.error;
  // Known only once both reads succeeded: no refusal or permission is derived from a missing read.
  // W8: a failed read makes the status unavailable, even when an older answer is cached.
  if (failed) return { status: null, loading: false, error: errorMessage(failed) };
  const status = accountStatus(vaultId, account.data, controls.data);
  return { status, loading: !status, error: null };
}

/** An account's bech32 id with its hex below it, as the payments client shows ids. */
export function AccountIds({ accountId, networkId, testId }: { accountId: string; networkId: number; testId: string }) {
  const bech32 = accountIdBech32(accountId, networkId);
  return (
    <span className="flex min-w-0 flex-col gap-0.5" data-testid={testId} data-hex={accountId} data-bech32={bech32}>
      <span className="flex min-w-0 items-start gap-1"><span className="min-w-0 break-all font-mono text-[12px] text-ink">
        {bech32}</span><Copy value={bech32} label="Copy account id" /></span>
      <span className="flex min-w-0 items-start gap-1 text-[11px] text-faint"><span className="shrink-0">hex</span>
        <span className="min-w-0 break-all font-mono">{accountId}</span></span>
    </span>
  );
}

export function StatusBadges({ status, decimals, ticker, kyc }: { status: AccountStatus; decimals: number;
  ticker: string; kyc?: boolean }) {
  return (
    <span className="flex flex-wrap gap-1" data-testid="account-status">
      {status.registered ? <Badge tone="accent"><CheckCircle2 size={11} /> Registered</Badge>
        : <Badge tone="rose"><UserX size={11} /> Not registered</Badge>}
      {status.registered && (
        <Badge>{formatUnits(status.available, decimals)} {ticker} available</Badge>)}
      {status.frozen && <Badge tone="rose" data-testid="status-frozen"><Ban size={11} /> Frozen for this asset</Badge>}
      {status.held && <Badge tone="rose" data-testid="status-held"><Lock size={11} /> Held by the members</Badge>}
      {status.kycVerified === true && <Badge tone="accent" data-testid="status-kyc">KYC verified</Badge>}
      {status.kycVerified === false && <Badge tone="amber" data-testid="status-kyc">Not KYC-verified</Badge>}
      {kyc && status.kycVerified === null && <Badge data-testid="status-kyc"
        title="The node could not judge expiry at the committed block time">KYC unknown</Badge>}
    </span>
  );
}

export function AccountField({ label, value, onChange, vaultId, decimals, ticker, testId, hint, kyc }: {
  label: string; value: string; onChange: (value: string) => void; vaultId: string; decimals: number; ticker: string;
  testId: string; hint?: string; kyc?: boolean;
}) {
  const { info } = useConsole();
  const networkId = info?.intentDomain.addressNetworkId ?? 0;
  const { account, problem } = useResolved(value, networkId);
  const { status, error } = useAccountStatus(account?.accountId ?? null, vaultId);
  const prefix = networkId === 1 ? '' : '_test';
  return (
    <div className="space-y-1.5">
      <Field label={label} hint={hint ?? `An account id (acct${prefix}1… or 56 hex), or an address whose key opened the `
        + 'account.'}>
        <input className={clsx(inputClass, 'font-mono')} value={value} onChange={(event) => onChange(event.target.value)}
          placeholder={`acct${prefix}1…`} spellCheck={false} autoComplete="off" data-testid={testId} />
      </Field>
      {problem && <p className="text-xs text-rose" data-testid={`${testId}-problem`}>{problem}</p>}
      {account && (
        <div className="space-y-1 rounded-xl border border-line/70 bg-surface-2 px-3 py-2">
          {account.address && <div className="text-[11px] text-faint">address resolves to account</div>}
          <AccountIds accountId={account.accountId} networkId={networkId} testId={`${testId}-account`} />
          {status && <StatusBadges status={status} decimals={decimals} ticker={ticker} kyc={kyc} />}
          {error && <p className="text-xs text-rose" data-testid={`${testId}-error`}>Cannot read the account: {error}</p>}
        </div>
      )}
    </div>
  );
}

/** Key hashes, one per line: 56 hex characters, or an address whose key credential is the key. */
export function parseKeys(text: string): { keys: string[]; problems: string[] } {
  const keys: string[] = [];
  const problems: string[] = [];
  for (const line of text.split(/[\s,]+/).map((entry) => entry.trim()).filter(Boolean)) {
    if (/^[0-9a-fA-F]{56}$/.test(line)) {
      keys.push(line.toLowerCase());
      continue;
    }
    try {
      keys.push(credentialFromAddress(addressBytes(line)).keyHash);
    } catch {
      problems.push(`${line.slice(0, 24)}… is neither a key hash nor an address with a key`);
    }
  }
  return { keys: [...new Set(keys)], problems };
}

export function KeysField({ label, value, onChange, testId }: { label: string; value: string;
  onChange: (value: string) => void; testId: string }) {
  const { keys, problems } = parseKeys(value);
  return (
    <div className="space-y-1">
      <Field label={label} hint="One key hash (56 hex) or address per line; 1 to 8 keys. Key order does not matter.">
        <textarea className={clsx(inputClass, 'min-h-[84px] font-mono text-[12px]')} value={value} spellCheck={false}
          onChange={(event) => onChange(event.target.value)} data-testid={testId} />
      </Field>
      {problems.map((problem) => <p key={problem} className="text-xs text-rose">{problem}</p>)}
      {keys.length > 0 && <p className="text-[11px] text-faint" data-testid={`${testId}-count`}>{keys.length} key
        {keys.length === 1 ? '' : 's'}</p>}
    </div>
  );
}

export function ReasonField({ value, onChange, share, onShare }: { value: string; onChange: (value: string) => void;
  share: boolean; onShare: (share: boolean) => void }) {
  const hash = reasonHash(value);
  return (
    <div className="space-y-1.5">
      <Field label="Reason" hint="An order, a case number: kept off the ledger. Only its blake2b-256 hash goes on the ledger, for audit.">
        <textarea className={clsx(inputClass, 'min-h-[64px]')} value={value} onChange={(event) => onChange(event.target.value)}
          placeholder="e.g. Court order 2026/117" data-testid="reason-text" />
      </Field>
      <div className="rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-[11px] text-faint">
        On the ledger: reason hash <Mono className="break-all text-[11px]" data-testid="reason-hash">{hash}</Mono>
        {!value.trim() && <span className="text-amber"> (the hash of an empty reason)</span>}
      </div>
      <label className="flex items-center gap-2 text-xs text-muted">
        <input type="checkbox" checked={share} onChange={(event) => onShare(event.target.checked)}
          data-testid="share-reason" className="h-4 w-4 accent-[var(--color-accent)]" />
        Include the reason text in the signing request, so co-signers can read it (it never goes on the ledger)
      </label>
    </div>
  );
}
