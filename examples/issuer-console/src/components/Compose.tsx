/**
 * Compose an issuer command (ADR-066 D3): one tab per action. The KYC tab is shaped in but arrives with M1b. A
 * command is encoded here and by the node; signing starts only when both agree and nothing the ledger would refuse
 * for certain is left (a missing power, a threshold below two with forced transfers, a frozen or held destination).
 */
import clsx from 'clsx';
import { AlertTriangle, Ban, Gavel, KeyRound, PauseCircle, PlayCircle, ShieldCheck, Unlock, Users } from 'lucide-react';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { compose, composeProblem, formatDuration, forcedTransferProblem, validityBounds } from '../flows';
import type { VaultView } from '../lib/api';
import { toBaseUnits } from '../lib/amounts';
import { vaultLabel } from '../lib/display';
import { describeCode, errorMessage } from '../lib/errors';
import { authority, mOfN, reasonHash, ROLE_KEYS, ROLES, type IssuerAction, type Role } from '../lib/issuer';
import { useConsole } from '../state';
import { Badge, Button, Card, ErrorBox, Field, inputClass } from '../ui';
import { AccountField, KeysField, parseKeys, ReasonField, useAccountStatus, useResolved } from './Fields';

export type ComposeTab = 'freeze' | 'unfreeze' | 'forced' | 'pause' | 'role' | 'rotate' | 'kyc';

const TABS: { id: ComposeTab; label: string; icon: typeof Ban; power?: string; later?: boolean }[] = [
  { id: 'freeze', label: 'Freeze', icon: Ban, power: 'FREEZE' },
  { id: 'unfreeze', label: 'Unfreeze', icon: Unlock, power: 'FREEZE' },
  { id: 'forced', label: 'Forced transfer', icon: Gavel, power: 'FORCED_TRANSFER' },
  { id: 'pause', label: 'Pause', icon: PauseCircle, power: 'PAUSE' },
  { id: 'role', label: 'Set role', icon: Users },
  { id: 'rotate', label: 'Rotate admin', icon: KeyRound },
  { id: 'kyc', label: 'KYC policy', icon: ShieldCheck, power: 'KYC' },
];

interface Draft {
  action: IssuerAction | null;
  /** Why the draft is not a command yet (an empty or invalid field). */
  incomplete: string | null;
  /** What the ledger would refuse, from the node's current state; signing is blocked. */
  refusal: string | null;
  reasonText?: string;
}

export function Compose({ vault }: { vault: VaultView }) {
  const { api, info, setSession } = useConsole();
  const powers = vault.controls?.powers ?? [];
  const [tab, setTab] = useState<ComposeTab>(() => TABS.find((entry) => !entry.later
    && (!entry.power || powers.includes(entry.power)))?.id ?? 'role');
  const [draft, setDraft] = useState<Draft>({ action: null, incomplete: 'Fill in the command.', refusal: null });
  const [share, setShare] = useState(false);
  const bounds = info ? validityBounds(info) : { minMs: 60_000, maxMs: 60_000, defaultMs: 60_000 };
  // W11: validity is integer milliseconds; null keeps the exact default, and minutes are only how it is displayed.
  const [minutes, setMinutes] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  if (!info || !api) return null;
  const validityMs = minutes === null ? bounds.defaultMs : Math.round(Number(minutes) * 60_000);
  const problem = draft.action ? composeProblem(info, vault, draft.action) : null;
  const blocked = !draft.action || !!draft.incomplete || !!draft.refusal || !!problem;

  const go = async () => {
    if (!draft.action) return;
    setBusy(true);
    setError(null);
    try {
      setSession(await compose(api, info, { vault, action: draft.action, validityMs, reasonText: draft.reasonText,
        shareReason: share }));
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(false);
    }
  };

  const formProps = { vault, onDraft: setDraft, share, onShare: setShare };
  return (
    <Card className="overflow-hidden" data-testid="compose">
      <div role="tablist" aria-label="Issuer action" className="flex flex-wrap gap-1 border-b border-line/70 bg-surface-2 p-2">
        {TABS.map((entry) => {
          const unavailable = entry.later || (!!entry.power && !powers.includes(entry.power));
          return (
            <button key={entry.id} type="button" role="tab" aria-selected={tab === entry.id}
              disabled={entry.later} data-testid={`tab-${entry.id}`}
              title={entry.later ? 'SetKycPolicy arrives with milestone M1b' : unavailable
                ? `This asset's ${entry.power} power is not set` : undefined}
              onClick={() => { setTab(entry.id); setDraft({ action: null, incomplete: 'Fill in the command.', refusal: null }); }}
              className={clsx('flex items-center gap-1.5 rounded-xl px-3 py-1.5 text-sm font-medium transition',
                tab === entry.id ? 'bg-surface text-ink shadow-sm' : 'text-muted hover:text-ink',
                unavailable && 'opacity-50', entry.later && 'cursor-not-allowed')}>
              <entry.icon size={14} /> {entry.label}{entry.later && <Badge className="ml-1">M1b</Badge>}
            </button>
          );
        })}
      </div>
      <div className="space-y-4 p-5">
        {tab === 'freeze' && <FreezeForm {...formProps} freeze />}
        {tab === 'unfreeze' && <FreezeForm {...formProps} freeze={false} />}
        {tab === 'forced' && <ForcedForm {...formProps} />}
        {tab === 'pause' && <PauseForm {...formProps} />}
        {tab === 'role' && <RoleForm {...formProps} />}
        {tab === 'rotate' && <RotateForm {...formProps} />}
        {tab === 'kyc' && <KycPolicyForm {...formProps} />}
        <Field label="Valid for (minutes)" hint={`The command expires then, signed or not: collect every signature and submit
          before. This chain allows ${formatDuration(bounds.minMs)} to ${formatDuration(bounds.maxMs)} (its TTL for
          issuer commands).`}>
          <input className={clsx(inputClass, 'max-w-[140px] font-mono')} inputMode="decimal"
            value={minutes ?? String(Math.round(bounds.defaultMs / 600) / 100)}
            onChange={(event) => setMinutes(event.target.value)} data-testid="validity" />
        </Field>
        {draft.refusal && <ErrorBox data-testid="compose-refusal">{draft.refusal}</ErrorBox>}
        {problem && <ErrorBox data-testid="compose-problem">{problem}</ErrorBox>}
        {error && <ErrorBox data-testid="compose-error">{error}</ErrorBox>}
        <div className="flex items-center justify-end gap-2">
          {draft.incomplete && <span className="text-xs text-faint" data-testid="compose-incomplete">{draft.incomplete}</span>}
          <Button onClick={() => void go()} busy={busy} disabled={blocked} data-testid="compose-go">
            Encode and review</Button>
        </div>
      </div>
    </Card>
  );
}

interface FormProps {
  vault: VaultView;
  onDraft: (draft: Draft) => void;
  share: boolean;
  onShare: (share: boolean) => void;
}

/** Reports the form's draft to the parent whenever it changes. */
function useDraft(onDraft: (draft: Draft) => void, draft: Draft) {
  const key = JSON.stringify(draft, (_, value) => (typeof value === 'bigint' ? value.toString() : value));
  const latest = useRef(draft);
  latest.current = draft;
  useEffect(() => onDraft(latest.current), [key, onDraft]);
}

function Explain({ children }: { children: ReactNode }) {
  return <p className="text-xs text-muted">{children}</p>;
}

function FreezeForm({ vault, onDraft, share, onShare, freeze }: FormProps & { freeze: boolean }) {
  const { info } = useConsole();
  const [account, setAccount] = useState('');
  const [reason, setReason] = useState('');
  const resolved = useResolved(account, info!.intentDomain.addressNetworkId);
  const id = resolved.account?.accountId;
  const action: IssuerAction | null = id ? (freeze ? { type: 'FREEZE_ACCOUNT', account: id, reasonHash: reasonHash(reason) }
    : { type: 'UNFREEZE_ACCOUNT', account: id }) : null;
  const { status, error } = useAccountStatus(id ?? null, vault.vaultId);
  useDraft(onDraft, { action, incomplete: !id ? 'Enter the account.' : !status ? (error
    ? `Cannot read the account: ${error}` : 'Reading the account…') : null,
    // Derived only from a completed controls read (status is null until both reads are in).
    refusal: !freeze && status && !status.frozen ? `${describeCode('NOT_FROZEN')} (NOT_FROZEN)` : null,
    reasonText: freeze ? reason : undefined });
  return (<>
    <Explain>{freeze
      ? `The account can no longer send, receive or voluntarily withdraw ${vaultLabel(vault)}. Its deposits still credit, `
        + 'and its forced withdrawal and exit stay available (ADR-066 I62).'
      : `Lifts the account's freeze for ${vaultLabel(vault)}.`}</Explain>
    <AccountField label="Account" value={account} onChange={setAccount} vaultId={vault.vaultId} decimals={vault.decimals}
      ticker={vaultLabel(vault)} testId="account" />
    {freeze && <ReasonField value={reason} onChange={setReason} share={share} onShare={onShare} />}
  </>);
}

function ForcedForm({ vault, onDraft, share, onShare }: FormProps) {
  const { info } = useConsole();
  const networkId = info!.intentDomain.addressNetworkId;
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [amount, setAmount] = useState('');
  const [reason, setReason] = useState('');
  const source = useResolved(from, networkId).account;
  const target = useResolved(to, networkId).account;
  const fromRead = useAccountStatus(source?.accountId ?? null, vault.vaultId);
  const toRead = useAccountStatus(target?.accountId ?? null, vault.vaultId);
  const fromStatus = fromRead.status;
  const toStatus = toRead.status;
  let units: bigint | null = null;
  let amountProblem: string | null = null;
  try {
    units = amount.trim() ? toBaseUnits(amount, vault.decimals) : null;
    if (units === 0n) amountProblem = 'The amount must be positive.';
  } catch (error) {
    amountProblem = (error as Error).message;
  }
  const code = units && fromStatus && toStatus ? forcedTransferProblem(units, fromStatus, toStatus) : null;
  const action: IssuerAction | null = source && target && units && units > 0n ? { type: 'FORCED_TRANSFER',
    from: source.accountId, to: target.accountId, amount: units, reasonHash: reasonHash(reason) } : null;
  const reading = fromRead.error || toRead.error ? `Cannot read an account: ${fromRead.error ?? toRead.error}`
    : !fromStatus || !toStatus ? 'Reading the accounts…' : null;
  useDraft(onDraft, { action, incomplete: !source || !target ? 'Enter both accounts.' : amountProblem
    ?? (units ? reading : 'Enter the amount.'), refusal: code ? `${describeCode(code)} (${code})` : null, reasonText: reason });
  return (<>
    <div role="alert" className="flex gap-2 rounded-xl border border-rose/30 bg-rose/10 px-3 py-2 text-sm text-rose"
      data-testid="forced-warning">
      <AlertTriangle size={16} className="mt-0.5 shrink-0" />
      <span>A forced transfer moves a holder's balance without the holder's signature. It needs the forced-transfer
        authority's (or the admin's) threshold, at least two keys; it moves only available balance, never amounts
        reserved for withdrawals, and is recorded publicly with its reason hash.</span>
    </div>
    <AccountField label="From (the holder)" value={from} onChange={setFrom} vaultId={vault.vaultId}
      decimals={vault.decimals} ticker={vaultLabel(vault)} testId="forced-from" />
    <AccountField label="To (the destination)" value={to} onChange={setTo} vaultId={vault.vaultId}
      decimals={vault.decimals} ticker={vaultLabel(vault)} testId="forced-to" kyc={vault.controls?.powers.includes('KYC')}
      hint="The destination must be registered, not frozen for this asset and not held." />
    <Field label={`Amount (${vaultLabel(vault)})`} hint={units ? `${units} base units` : `${vault.decimals} decimals`}>
      <input className={clsx(inputClass, 'font-mono')} value={amount} onChange={(event) => setAmount(event.target.value)}
        inputMode="decimal" data-testid="forced-amount" />
    </Field>
    {amountProblem && amount.trim() && <p className="text-xs text-rose">{amountProblem}</p>}
    <ReasonField value={reason} onChange={setReason} share={share} onShare={onShare} />
  </>);
}

function PauseForm({ vault, onDraft, share, onShare }: FormProps) {
  const paused = !!vault.controls?.issuerPaused;
  const [reason, setReason] = useState('');
  useDraft(onDraft, { action: { type: 'PAUSE_TRANSFERS', paused: !paused, reasonHash: reasonHash(reason) },
    incomplete: null, refusal: null, reasonText: reason });
  return (<>
    <div className="flex items-center gap-2 text-sm" data-testid="pause-intent">
      {paused ? <PlayCircle size={16} className="text-accent" /> : <PauseCircle size={16} className="text-amber" />}
      {paused ? `${vaultLabel(vault)} is paused by the issuer. This command resumes its transfers and withdrawals.`
        : `This command pauses every transfer and voluntary withdrawal of ${vaultLabel(vault)}. Deposits, forced `
          + 'withdrawals, exits and forced transfers continue.'}
    </div>
    <ReasonField value={reason} onChange={setReason} share={share} onShare={onShare} />
  </>);
}

function AuthorityInputs({ threshold, onThreshold, keys, onKeys, testId, label }: { threshold: string;
  onThreshold: (value: string) => void; keys: string; onKeys: (value: string) => void; testId: string; label: string }) {
  return (
    <div className="grid gap-3 sm:grid-cols-[120px_minmax(0,1fr)]">
      <Field label="Threshold (M)">
        <input className={clsx(inputClass, 'font-mono')} inputMode="numeric" value={threshold}
          onChange={(event) => onThreshold(event.target.value)} data-testid={`${testId}-threshold`} />
      </Field>
      <KeysField label={label} value={keys} onChange={onKeys} testId={`${testId}-keys`} />
    </div>
  );
}

function buildAuthority(threshold: string, keys: string): { value: ReturnType<typeof authority> | null;
  problem: string | null } {
  const parsed = parseKeys(keys);
  if (parsed.problems.length > 0) return { value: null, problem: parsed.problems[0] };
  if (parsed.keys.length === 0) return { value: null, problem: 'Enter the key hashes.' };
  try {
    return { value: authority(Number(threshold), parsed.keys), problem: null };
  } catch (error) {
    return { value: null, problem: (error as Error).message };
  }
}

function RoleForm({ vault, onDraft }: FormProps) {
  const controls = vault.controls!;
  const enabled = ROLES.filter((role) => controls.roles[ROLE_KEYS[role]]?.enabled);
  const [role, setRole] = useState<Role>(enabled[0] ?? 'FREEZER');
  const [toAdmin, setToAdmin] = useState(false);
  const [threshold, setThreshold] = useState('1');
  const [keys, setKeys] = useState('');
  const built = buildAuthority(threshold, keys);
  const current = controls.roles[ROLE_KEYS[role]];
  useDraft(onDraft, { action: toAdmin ? { type: 'SET_ROLE', role, holder: null }
    : built.value ? { type: 'SET_ROLE', role, holder: built.value } : null,
  incomplete: toAdmin ? null : built.problem, refusal: null });
  return (<>
    <Explain>Only the issuer admin assigns a role: its threshold signs. A role without its own holder is the admin's.</Explain>
    <Field label="Role">
      <select className={inputClass} value={role} onChange={(event) => setRole(event.target.value as Role)}
        data-testid="role-select">
        {ROLES.map((entry) => <option key={entry} value={entry} disabled={!enabled.includes(entry)}>
          {entry}{enabled.includes(entry) ? '' : ' (power not set)'}</option>)}
      </select>
    </Field>
    <p className="text-xs text-faint">Now: {current?.holder ? `held by a ${current.holder.mOfN} authority`
      : 'held by the admin'}.</p>
    <label className="flex items-center gap-2 text-sm text-muted">
      <input type="checkbox" checked={toAdmin} onChange={(event) => setToAdmin(event.target.checked)}
        data-testid="role-to-admin" className="h-4 w-4 accent-[var(--color-accent)]" />
      Remove the holder: the admin holds this role
    </label>
    {!toAdmin && <AuthorityInputs threshold={threshold} onThreshold={setThreshold} keys={keys} onKeys={setKeys}
      testId="holder" label="Holder's key hashes" />}
    {!toAdmin && built.value && <p className="text-xs text-muted">New holder: {mOfN(built.value)}</p>}
  </>);
}

function RotateForm({ vault, onDraft }: FormProps) {
  const controls = vault.controls!;
  const [threshold, setThreshold] = useState('2');
  const [keys, setKeys] = useState('');
  const built = buildAuthority(threshold, keys);
  useDraft(onDraft, { action: built.value ? { type: 'ROTATE_ADMIN', newAdmin: built.value } : null,
    incomplete: built.problem, refusal: null });
  return (<>
    <div className="flex gap-2 rounded-xl border border-amber/30 bg-amber/10 px-3 py-2 text-sm text-amber">
      <AlertTriangle size={16} className="mt-0.5 shrink-0" />
      <span>Rotating the admin needs <b>both</b> thresholds: the current admin's ({controls.admin.mOfN}) and the new
        admin's. The ledger has no recovery for a lost admin; with forced transfers enabled the new admin needs at
        least two keys.</span>
    </div>
    <AuthorityInputs threshold={threshold} onThreshold={setThreshold} keys={keys} onKeys={setKeys} testId="admin"
      label="New admin's key hashes" />
    {built.value && <p className="text-xs text-muted">New admin: {mOfN(built.value)}</p>}
  </>);
}

function KycPolicyForm({ vault, onDraft }: FormProps) {
  const current = vault.controls?.kycPolicy;
  const [requireSender, setRequireSender] = useState(current?.requireSender ?? false);
  const [requireReceiver, setRequireReceiver] = useState(current?.requireReceiver ?? false);
  const [keys, setKeys] = useState(() => (current?.verifiers ?? []).join('\n'));
  const parsed = parseKeys(keys);
  const duplicate = keys.split(/[\s,]+/).filter(Boolean).length > parsed.keys.length + parsed.problems.length;
  useDraft(onDraft, { action: parsed.problems.length === 0 && parsed.keys.length <= 8 && !duplicate
    ? { type: 'SET_KYC_POLICY', policy: { requireSender, requireReceiver, verifiers: parsed.keys } } : null,
  incomplete: parsed.problems[0] ?? (parsed.keys.length > 8 ? 'A policy trusts at most 8 verifiers.'
    : duplicate ? 'A verifier appears once in a policy.' : null), refusal: null });
  return (<>
    <Explain>The KYC manager (or the admin) sets which verifiers this asset trusts and what they gate. The ledger stores
      attestations, never personal data: the account, the verifier, the dates and a hash of the verifier's own record.
      Removing a verifier ends the effect of all its attestations for this asset at once. Deposits, withdrawals,
      forced withdrawals and exits are never gated by KYC.</Explain>
    <p className="text-xs text-faint" data-testid="kyc-current">Now: {current ? `sender ${current.requireSender
      ? 'required' : 'not required'}, receiver ${current.requireReceiver ? 'required' : 'not required'}, `
      + `${current.verifiers.length} verifier(s)` : 'no policy'}.</p>
    <label className="flex items-center gap-2 text-sm text-muted">
      <input type="checkbox" checked={requireSender} onChange={(event) => setRequireSender(event.target.checked)}
        data-testid="kyc-require-sender" className="h-4 w-4 accent-[var(--color-accent)]" />
      Require KYC to send (KYC_REQUIRED)
    </label>
    <label className="flex items-center gap-2 text-sm text-muted">
      <input type="checkbox" checked={requireReceiver} onChange={(event) => setRequireReceiver(event.target.checked)}
        data-testid="kyc-require-receiver" className="h-4 w-4 accent-[var(--color-accent)]" />
      Require KYC to receive (RECIPIENT_KYC_REQUIRED); a forced transfer's destination always needs it
    </label>
    <KeysField label="Trusted verifier key hashes (0 to 8)" value={keys} onChange={setKeys} testId="kyc-verifiers" />
  </>);
}
