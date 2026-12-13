import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import clsx from 'clsx';
import { ArrowDownToLine, ArrowUpFromLine, History, KeyRound, PackageCheck, Send, Undo2, UserPlus, XCircle } from 'lucide-react';
import { short } from '../lib/display';
import { describeCode } from '../lib/errors';
import { receiptSource } from '../lib/receipts';
import { intentState, receiptQuery, useForcedTransfers, usePayments, type Activity, type IntentActivity }
  from '../state';
import { ForcedTransfers } from './Controls';
import { Badge, Card, EmptyState, LiveDot } from '../ui';
import { Stepper, type Step } from './common';
import { ReceiptProof } from './ReceiptProof';
import { DepositTracker } from './flows/DepositFlow';
import { RefundHint } from './HeldDeposits';

const ICONS = {
  REGISTER_ACCOUNT: UserPlus, TRANSFER: Send, AUTHORIZE_SESSION: KeyRound, REVOKE_SESSION: XCircle,
  REQUEST_WITHDRAWAL: ArrowUpFromLine, ROTATE_OWNER: KeyRound, CLAIM_DEPOSIT: PackageCheck, RELEASE_DEPOSIT: Undo2,
} as const;

/** What this tab submitted, newest first, each followed to its receipt or deposit record. */
export function ActivityFeed() {
  const { activity, account, info } = usePayments();
  const [forcedStart, setForcedStart] = useState(0);
  const forced = useForcedTransfers(account?.accountId, forcedStart);
  return (
    <section className="space-y-3 lg:sticky lg:top-20 lg:self-start" aria-labelledby="activity-title">
      <div className="flex items-center justify-between">
        <h2 id="activity-title" className="flex items-center gap-2 text-lg font-semibold">
          <History size={18} className="text-accent" /> Your activity</h2>
        <span className="text-xs text-faint">this browser tab</span>
      </div>
      <div className="space-y-3" data-testid="activity">
        {activity.length === 0 && (
          <EmptyState icon={<Send size={18} />} title="Nothing submitted yet">
            Each action shows here as it is signed, sequenced and decided, with its receipt and a state proof.
          </EmptyState>
        )}
        {activity.map((item) => <ActivityCard key={item.id} item={item} />)}
      </div>
      {account && info && <ForcedTransfers accountId={account.accountId} info={info} page={forced.data}
        loading={false} error={forced.error} title="Forced transfers on your account" hideEmpty
        start={forcedStart} onStart={setForcedStart} />}
    </section>
  );
}

function ActivityCard({ item }: { item: Activity }) {
  if (item.kind === 'deposit') {
    return (
      <Card className="rise overflow-hidden" data-testid={`deposit-${item.txId}`}>
        <div className="flex items-center gap-3 border-b border-line/70 px-4 py-3">
          <span className="grid h-8 w-8 place-items-center rounded-lg bg-lime/10 text-lime"><ArrowDownToLine size={15} /></span>
          <div className="min-w-0 flex-1">
            <div className="truncate text-sm font-semibold">Deposit {item.label}</div>
            <div className="text-[11px] text-faint">{new Date(item.createdAtMs).toLocaleTimeString()} · L1 transaction</div>
          </div>
        </div>
        <div className="px-4 py-3"><DepositTracker item={item} testId="deposit-record" compact /></div>
      </Card>
    );
  }
  return <IntentCard item={item} />;
}

function IntentCard({ item }: { item: IntentActivity }) {
  const { api, now, info } = usePayments();
  const source = receiptSource(info);
  const receipt = useQuery({ ...receiptQuery(api!, item, source), enabled: !!api });
  const state = intentState(item, receipt, now);
  const Icon = ICONS[item.action] ?? Send;
  const session = item.fields.some(([label]) => label === 'Signed by');
  const final = state.state === 'accepted' || state.state === 'rejected';
  const steps: Step[] = [
    { label: session ? 'Session-signed' : 'Signed', state: 'done' },
    { label: 'Submitted', state: 'done' },
    { label: state.state === 'rejected' ? 'Rejected' : state.state === 'expired' ? 'Expired' : 'Final',
      state: state.state === 'accepted' ? 'done' : state.state === 'pending' || state.state === 'unavailable'
        ? 'active' : 'failed' },
  ];
  const outcome = state.state === 'accepted' ? 'ACCEPTED' : state.state === 'rejected' ? `REJECTED ${state.reason}`
    : state.state === 'expired' ? 'EXPIRED' : state.state === 'unavailable' ? 'UNAVAILABLE'
      : state.state === 'unknown' ? 'OUTCOME UNAVAILABLE' : 'PENDING';
  const summary = item.fields.find(([label]) => ['Send', 'Withdraw', 'Limit', 'Revoke grant', 'Owner (payment key)',
    'Owner (stake key)', 'Deposit'].includes(label));
  return (
    <Card className={clsx('rise overflow-hidden', state.state === 'rejected' && 'border-rose/40',
      state.state === 'accepted' && 'border-accent/40')} data-testid={`receipt-${item.intentId}`}>
      <div className="flex items-center gap-3 border-b border-line/70 px-4 py-3">
        <span className="grid h-8 w-8 shrink-0 place-items-center rounded-lg bg-accent/10 text-accent"><Icon size={15} /></span>
        <div className="min-w-0 flex-1">
          <div className="truncate text-sm font-semibold">{item.title}{summary && item.action !== 'REVOKE_SESSION'
            ? <span className="font-normal text-muted"> · {summary[1]}</span> : null}</div>
          <div className="text-[11px] text-faint">{new Date(item.createdAtMs).toLocaleTimeString()} · intent{' '}
            <span className="font-mono" title={item.intentId}>{short(item.intentId, 6)}</span></div>
        </div>
        <Badge tone={state.state === 'accepted' ? 'accent' : state.state === 'pending' ? 'default'
          : state.state === 'unavailable' || state.state === 'unknown' ? 'amber' : 'rose'}>
          {state.state === 'pending' && <LiveDot tone="amber" />}
          <span data-testid="outcome">{outcome}</span>
        </Badge>
      </div>
      <div className="space-y-2 px-4 py-3">
        <Stepper steps={steps} />
        {state.state === 'accepted' && <p className="text-xs text-muted">Final at height <b className="font-mono text-ink">{state.height}</b>.</p>}
        {state.state === 'rejected' && (
          <p className="text-xs text-rose" data-testid="outcome-detail">{describeCode(state.reason) ?? 'The ledger rejected it.'}</p>
        )}
        {state.state === 'unavailable' && (
          <p className="text-xs text-amber" data-testid="outcome-detail">Unavailable: {state.reason
            ?? 'the receipt could not be read.'} Still checking.</p>
        )}
        {state.state === 'expired' && (
          <p className="text-xs text-rose" data-testid="outcome-detail">No receipt is indexed on this node and the
            intent has expired. Most likely it was refused at admission or never sequenced; this node cannot prove
            that it never executed.</p>
        )}
        {state.state === 'unknown' && (
          <p className="text-xs text-amber" data-testid="outcome-detail">Decided (its single-use marker is in state),
            but its outcome is not indexed on this node: historical outcome unavailable here.</p>
        )}
        {state.state === 'accepted' && item.action === 'RELEASE_DEPOSIT' && item.deposit && (
          <RefundHint deposit={item.deposit} />
        )}
        {final && <ReceiptProof intentId={item.intentId} source={source} view={state.receipt} />}
      </div>
    </Card>
  );
}
