import { Clock, DoorOpen, LifeBuoy, Lock } from 'lucide-react';
import { triggersOf, type Exit, type StatusResponse } from '../lib/api';
import { cardAmount } from '../lib/flow';
import { formatDuration, formatQuantity, shortHex } from '../lib/format';
import { KIND_HELP, KIND_LABELS, USER_KINDS, VAULT_KINDS } from '../lib/kinds';
import type { ActionKind } from '../lib/txcheck';
import { unitsOf } from '../lib/value';
import { useState } from 'react';
import { Badge, Button, Card, EmptyState, ErrorBox, Field, inputClass, Skeleton } from '../ui';

/** The card's amount (main unit first, then ADA and every carried token), or a maintenance card's counts. */
export function amountText(exit: Exit): string {
  const value = cardAmount(exit);
  if (value && exit.amount) {
    const main = exit.amount.unit;
    const units = [main, ...unitsOf(value).filter((unit) => unit !== main)].filter((unit) => value.has(unit));
    return units.map((unit) => formatQuantity(unit, value.get(unit)!)).join(' + ');
  }
  const plural = (n: number, word: string) => `${n} ${word}${n === 1 ? '' : 's'}`;
  if (exit.detail?.deposits !== undefined) return plural(exit.detail.deposits, 'deposit');
  if (exit.detail?.outputs !== undefined) return plural(exit.detail.outputs, 'output');
  return '';
}

export function ExitCard({ exit, now, canAct, onAct }: {
  exit: Exit; now: number; canAct: boolean; onAct: (exit: Exit) => void;
}) {
  const remaining = exit.state === 'NOT_YET' && typeof exit.readyAtMs === 'number' ? exit.readyAtMs - now : null;
  const ready = exit.state === 'READY' || (remaining !== null && remaining <= 0);
  return (
    <div className="space-y-2 rounded-xl border border-line bg-surface px-3 py-3" data-testid={`exit-${exit.id}`}
      data-state={exit.state}>
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0">
          <div className="text-sm font-semibold">{KIND_LABELS[exit.kind] ?? exit.kind}</div>
          {exit.vault && <div className="text-[11px] text-faint">{exit.vault.kind.toLowerCase().replace('_', ' ')}
            {exit.vault.index !== undefined ? ` #${exit.vault.index}` : ''} · {shortHex(exit.vault.vaultId)}</div>}
        </div>
        {amountText(exit) && <div className="text-right text-base font-semibold" data-testid="exit-amount">
          {amountText(exit)}</div>}
      </div>
      <div className="flex flex-wrap items-center justify-between gap-2">
        {exit.state === 'BLOCKED' ? (
          <Badge tone="rose" data-testid="exit-state"><Lock size={11} /> blocked</Badge>
        ) : ready ? (
          <Badge tone="accent" data-testid="exit-state">ready</Badge>
        ) : (
          <Badge tone="amber" data-testid="exit-state"><Clock size={11} />
            {remaining !== null ? `ready in ${formatDuration(remaining)}` : 'not yet'}</Badge>
        )}
        {exit.state !== 'BLOCKED' && (
          <Button onClick={() => onAct(exit)} disabled={!ready || !canAct} data-testid="exit-act"
            title={canAct ? undefined : 'Connect a wallet first'}>
            {VAULT_KINDS.includes(exit.kind) ? 'Run' : exit.kind === 'FORCED_BURN' ? 'Burn'
              : exit.kind === 'FORCED_RELEASE' ? 'Request' : 'Exit'}
          </Button>
        )}
      </div>
      {exit.reason && <p className="text-xs text-muted" data-testid="exit-reason">{exit.reason}</p>}
    </div>
  );
}

function Group({ kind, exits, now, canAct, onAct }: {
  kind: ActionKind; exits: Exit[]; now: number; canAct: boolean; onAct: (exit: Exit) => void;
}) {
  if (exits.length === 0) return null;
  return (
    <section className="space-y-2" data-testid={`group-${kind}`}>
      <div>
        <h3 className="text-sm font-semibold">{KIND_LABELS[kind]} <span className="text-faint">({exits.length})</span></h3>
        <p className="text-xs text-muted">{KIND_HELP[kind]}</p>
      </div>
      {exits.map((exit) => <ExitCard key={exit.id} exit={exit} now={now} canAct={canAct} onAct={onAct} />)}
    </section>
  );
}

export function ExitsPanel({ exits, loading, error, connected, now, onAct }: {
  exits: Exit[] | undefined; loading: boolean; error: string | null; connected: boolean; now: number;
  onAct: (exit: Exit) => void;
}) {
  const mine = (exits ?? []).filter((exit) => USER_KINDS.includes(exit.kind));
  return (
    <Card className="space-y-3 p-4" data-testid="exits">
      <div className="flex items-center gap-2">
        <DoorOpen size={18} className="text-accent" />
        <h2 className="text-base font-semibold">Your exits</h2>
      </div>
      {!connected ? <EmptyState icon={<DoorOpen size={18} />} title="Connect your wallet to find your exits" />
        : error ? <ErrorBox>{error}</ErrorBox>
          : loading ? <Skeleton className="h-20" />
            : mine.length === 0 ? <EmptyState icon={<DoorOpen size={18} />} title="Nothing to exit right now">
              No reserved withdrawal, frozen balance or refundable deposit was found for this wallet.
            </EmptyState>
              : USER_KINDS.map((kind) => <Group key={kind} kind={kind} now={now} canAct={connected} onAct={onAct}
                exits={mine.filter((exit) => exit.kind === kind)} />)}
    </Card>
  );
}

/** Maintenance anyone may run (ACCEPT_PROVED, CONSOLIDATE) and entering exit mode when a trigger holds. */
export function HelpVaultPanel({ exits, status, connected, now, onAct }: {
  exits: Exit[] | undefined; status: StatusResponse | undefined; connected: boolean; now: number;
  onAct: (exit: Exit) => void;
}) {
  const vault = (exits ?? []).filter((exit) => VAULT_KINDS.includes(exit.kind));
  const satisfied = status && status.mode === 'NORMAL' ? triggersOf(status).filter((t) => t.satisfied) : [];
  // Item 34: a censored-request trigger carries its request's outpoint, which the action needs; each request is its
  // own card, and one discovery already offers (same trigger and request) is not offered twice.
  const triggerKey = (trigger: unknown, request: unknown) => `${String(trigger ?? '')}|${String(request ?? '')
    .toLowerCase()}`;
  const offered = new Set(vault.filter((e) => e.kind === 'ENTER_EXIT_MODE')
    .map((e) => triggerKey(e.action.trigger, e.action.request)));
  const fromStatus: Exit[] = satisfied.filter((t) => !offered.has(triggerKey(t.name, t.request))).map((t) => ({
    id: t.request ? `enter-censored-${t.request}` : `enter-${t.name}`, kind: 'ENTER_EXIT_MODE', state: 'READY',
    reason: t.detail,
    action: { kind: 'ENTER_EXIT_MODE', trigger: t.name, ...(t.request ? { request: t.request } : {}) }
  }));
  const all = [...fromStatus, ...vault];
  return (
    <Card className="space-y-3 p-4" data-testid="help-vault">
      <div className="flex items-center gap-2">
        <LifeBuoy size={18} className="text-accent" />
        <h2 className="text-base font-semibold">Help the vault</h2>
      </div>
      {all.length === 0 ? <p className="text-xs text-muted">Nothing to run: no exit-mode trigger holds and no deposit
        or custody needs maintenance.</p>
        : VAULT_KINDS.map((kind) => <Group key={kind} kind={kind} now={now} canAct={connected} onAct={onAct}
          exits={all.filter((exit) => exit.kind === kind)} />)}
      {status?.mode === 'NORMAL' && <CensoredRequest connected={connected} onAct={onAct} />}
    </Card>
  );
}

/** A forced request outpoint, "transaction id#index". */
export function parseOutpoint(text: string): string {
  const value = text.trim().toLowerCase();
  if (!/^[0-9a-f]{64}#\d{1,5}$/.test(value)) throw new Error('Enter the request as <64 hex transaction id>#<index>.');
  return value;
}

/**
 * Enter exit mode for one censored forced request the user names: the builder evaluates that request's trigger
 * directly, wherever it sits in the inbox.
 */
function CensoredRequest({ connected, onAct }: { connected: boolean; onAct: (exit: Exit) => void }) {
  const [text, setText] = useState('');
  const [error, setError] = useState<string | null>(null);
  return (
    <form className="space-y-2 border-t border-line pt-3" data-testid="censored-request" onSubmit={(event) => {
      event.preventDefault();
      try {
        const request = parseOutpoint(text);
        setError(null);
        onAct({ id: `ENTER_EXIT_MODE:censored:${request}`, kind: 'ENTER_EXIT_MODE', state: 'READY',
          action: { kind: 'ENTER_EXIT_MODE', trigger: 'censored', request } });
      } catch (failure) {
        setError(failure instanceof Error ? failure.message : String(failure));
      }
    }}>
      <Field label="Censored forced request" optional hint="The inbox output of a request the operators did not
        process in time (transaction id#index). The builder checks its trigger.">
        <input className={inputClass} value={text} placeholder="txid#0" data-testid="censored-request-outpoint"
          onChange={(event) => setText(event.target.value)} />
      </Field>
      {error && <ErrorBox>{error}</ErrorBox>}
      <Button type="submit" variant="ghost" disabled={!connected} data-testid="censored-request-act">
        Enter exit mode for this request</Button>
    </form>
  );
}
