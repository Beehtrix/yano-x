import { useQuery } from '@tanstack/react-query';
import { ArrowDownToLine, ExternalLink, Hourglass, Info } from 'lucide-react';
import { useState } from 'react';
import {
  deposit, DEPOSIT_DEADLINE_MS, readVerdict, unlistedTarget, type DepositSubmitted, type DepositVerdict as Verdict
} from '../../flows';
import type { VaultView } from '../../lib/api';
import { toHex } from '../../lib/hex';
import { recoveryText } from '../../lib/recovery';
import { formatUnits } from '../../lib/amounts';
import { walletAssets } from '../../lib/deposit';
import { explorerLink, short, inputTicker, vaultLabel } from '../../lib/display';
import { describeCode, errorMessage } from '../../lib/errors';
import { depositUnavailable, exitAppHref, hostedExitApp, manifestDigest } from '../../lib/gateway';
import { assetNameText, unitOf, type AssetRef } from '../../lib/lanes';
import { depositQuery, useAccountView, usePayments } from '../../state';
import { Button, ErrorBox, Field, inputClass, Modal } from '../../ui';
import {
  AmountInput, AssetCaption, assetOptionLabel, Stepper, useAction, useLast, type Step
} from '../common';
import { infoPoint, stale } from '../HeldDeposits';

/**
 * ADR-065 D7-D9: the sheet's promise, from the node's deposit-instructions verdict for this asset and account (which
 * applies the activation gate, the credit gate, the freeze and the balance headroom). Never-credited deposits are
 * never promised a credit, and nothing is promised while the verdict is being read.
 */
export type SheetOutcome = 'CREDITED' | 'HELD' | 'NEVER' | 'REFUSED' | 'UNAVAILABLE';

export const SUBTITLES: Record<SheetOutcome, string> = {
  CREDITED: 'Your wallet signs an L1 transaction to the asset\'s vault; the ledger credits it once Cardano is stable, '
    + 'if the amount fits your balance limits (checked when it is built).',
  HELD: 'Your wallet signs an L1 transaction to the open vault; the ledger holds the deposit until you can claim it, '
    + 'or you release it for a refund.',
  NEVER: 'The ledger would never credit a deposit of this asset now, so this client does not build it.',
  REFUSED: 'The node refuses this deposit (the reason is below), so this client does not build it.',
  UNAVAILABLE: 'Reading the node\'s verdict for a deposit of this asset at the chain\'s current height…',
};

export const MIN_ADA_HINTS: Record<SheetOutcome, string> = {
  CREDITED: 'Becomes your min-ADA credit for this asset; withdrawable later.',
  HELD: 'Held with the token; it becomes your min-ADA credit when you claim, or comes back with a release.',
  NEVER: 'Nothing is built.',
  REFUSED: 'Nothing is built.',
  UNAVAILABLE: 'Unavailable until the node\'s verdict is read.',
};

export function sheetOutcome(verdict: Verdict | undefined, pending: boolean): SheetOutcome {
  if (!verdict || pending) return 'UNAVAILABLE';
  if ('refused' in verdict) {
    return ['NEVER_CREDITED', 'EXIT_MODE'].includes(verdict.refused.code) ? 'NEVER' : 'REFUSED';
  }
  return verdict.instructions.outcome === 'HELD' ? 'HELD' : 'CREDITED';
}

/** The select value of a token the registry does not list: "unit:" and its policy id and asset name in hex. */
const UNLISTED = 'unit:';

export function DepositFlow({ onClose, initialVault }: { onClose: () => void; initialVault?: string }) {
  const { api, config, info, flow, track, wallet, account } = usePayments();
  const digest = manifestDigest(info?.gateway);
  const view = useAccountView().data;
  const vaults = info?.vaults ?? [];
  const [choice, setChoice] = useState(initialVault ?? vaults[0]?.vaultId ?? '');
  const [amount, setAmount] = useState('');
  const [lovelace, setLovelace] = useState('1500000');
  const [step, setStep] = useState<string | null>(null);
  const [submitted, setSubmitted] = useState<DepositSubmitted | null>(null);
  const action = useAction();
  // ADR-065 D13: any token the wallet holds; one the registry does not list goes to the open vault and is held.
  const openAddress = info?.openVault?.address;
  const walletTokens = useQuery({
    queryKey: ['wallet-assets', wallet?.key, wallet?.name],
    queryFn: async () => walletAssets((await wallet!.api.getUtxos()) ?? []),
    enabled: !!wallet && !!openAddress,
    staleTime: 30_000,
  });
  const unlisted = (walletTokens.data ?? []).filter((token) => !vaults.some((vault) =>
    vault.asset.policyId === token.policyId && vault.asset.assetName === token.assetName));
  const asset: AssetRef | undefined = choice.startsWith(UNLISTED)
    ? { policyId: choice.slice(UNLISTED.length, UNLISTED.length + 56), assetName: choice.slice(UNLISTED.length + 56) }
    : undefined;
  let vault: VaultView | undefined;
  let targetError: string | null = null;
  try {
    vault = asset ? (info ? unlistedTarget(info, asset) : undefined) : vaults.find((entry) => entry.vaultId === choice);
  } catch (error) {
    targetError = errorMessage(error);
  }
  const unavailable = depositUnavailable(vault, info?.gateway);
  const frozen = !!info?.exitMode?.frozen;
  const unit = vault ? unitOf(vault.asset) : null;
  // The node's verdict for exactly this target at the chain's current point, re-read whenever the point or freeze
  // changes; a failed read is shown with Retry and retried on an interval while it fails.
  const verdict = useQuery({
    queryKey: ['instructions', api?.chainId, unit, vault?.vaultId, account?.accountId, infoPoint(info)],
    queryFn: (): Promise<Verdict> => readVerdict(api!, unit!, vault!.vaultId, toHex(wallet!.changeAddress),
      account!.accountId),
    enabled: !!api && !!info && !!unit && !!vault && !!wallet && !!account,
    retry: false,
    refetchInterval: (query) => query.state.status === 'error' ? 5_000 : false,
  });
  const outcome = sheetOutcome(verdict.data, verdict.isPending || verdict.isFetching || verdict.isError);
  const notes: [string, string][] = verdict.data && 'refused' in verdict.data
    ? [[outcome === 'NEVER' ? 'Never credited' : 'Refused',
      `${verdict.data.refused.code}: ${verdict.data.refused.message}`]]
    : (verdict.data?.instructions.warnings ?? []).map((warning) => [outcome === 'HELD' ? 'Held' : 'Note', warning]);

  const go = () => action.run(async () => {
    const result = await deposit(flow(), { vaultId: asset ? '' : choice, amount, lovelace, asset }, setStep);
    track(result);
    setSubmitted(result);
  }).finally(() => setStep(null));

  return (
    <Modal title="Deposit from Cardano" icon={<ArrowDownToLine size={18} />} onClose={onClose} data-testid="deposit-sheet"
      subtitle={SUBTITLES[outcome]}
      footer={submitted ? <Button variant="ghost" onClick={onClose}>Done</Button> : <>
        <Button variant="ghost" onClick={onClose}>Cancel</Button>
        <Button onClick={() => void go()} busy={action.busy}
          disabled={!vault || !amount.trim() || !vault.depositsEnabled || frozen
            || (outcome !== 'CREDITED' && outcome !== 'HELD')}
          data-testid="deposit-go">
          Build &amp; review</Button>
      </>}>
      {submitted ? <DepositTracker item={submitted} testId="deposit-state" /> : (
        <form className="space-y-4" onSubmit={(event) => { event.preventDefault(); void go(); }}>
          <Field label="Asset">
            <select className={inputClass} value={choice} disabled={action.busy} data-testid="deposit-vault"
              onChange={(event) => setChoice(event.target.value)}>
              <optgroup label="Listed on this ledger">
                {vaults.map((entry) => {
                  const balance = view?.balances.find((item) => item.vaultId === entry.vaultId);
                  return <option key={entry.vaultId} value={entry.vaultId}>{assetOptionLabel(entry)}
                    {balance ? ` · ${formatUnits(balance.available, balance.decimals)} available` : ''}
                    {entry.status !== 'ACTIVE' ? ` (${entry.status.toLowerCase().replace('_', ' ')})` : ''}</option>;
                })}
              </optgroup>
              {unlisted.length > 0 && (
                <optgroup label="Other tokens in your wallet (not listed: held)">
                  {unlisted.map((token) => (
                    <option key={`${token.policyId}.${token.assetName}`} value={UNLISTED + token.policyId + token.assetName}
                      data-testid="deposit-unlisted-option">
                      {assetNameText(token.assetName) ?? (short(token.assetName, 6) || '(no name)')} · policy{' '}
                      {short(token.policyId, 6)} · {token.quantity.toString()} in wallet · not listed
                    </option>
                  ))}
                </optgroup>
              )}
            </select>
            <AssetCaption vault={vault} />
          </Field>
          {frozen && <ErrorBox>{describeCode('EXIT_MODE')}</ErrorBox>}
          {targetError && <ErrorBox>{targetError}</ErrorBox>}
          {vault && !vault.depositsEnabled && (unavailable
            ? <ErrorBox data-testid="deposit-unavailable">{unavailable}</ErrorBox>
            : <ErrorBox>Deposits of {vaultLabel(vault)} are paused ({vault.status}). {describeCode('DEPOSITS_PAUSED')}</ErrorBox>
          )}
          {vault && digest && (
            <p className="text-[11px] text-muted" data-testid="deposit-manifest">Deployment manifest{' '}
              <span className="break-all font-mono" title={digest}>{short(digest, 10)}</span>
              {config?.exitAppUrl && hostedExitApp(config.exitAppUrl) && <>{' · '}<a href={exitAppHref(config.exitAppUrl, digest)} target="_blank"
                rel="noopener noreferrer" data-testid="deposit-exit-link"
                className="font-medium text-accent-strong hover:underline">exit app pinned to it</a></>}</p>
          )}
          {verdict.isError && !verdict.isFetching && (
            <div className="flex flex-wrap items-center gap-2" data-testid="deposit-verdict-error">
              <ErrorBox>Unavailable: the node's verdict for this deposit could not be read
                ({errorMessage(verdict.error)}). Retrying.</ErrorBox>
              <Button variant="ghost" onClick={() => void verdict.refetch()} data-testid="deposit-verdict-retry">
                Retry</Button>
            </div>
          )}
          {notes.map(([label, text]) => (
            <div key={label} role="note" data-testid="deposit-held-warning"
              className="flex gap-2 rounded-xl border border-amber/30 bg-amber/5 px-3 py-2 text-xs text-muted">
              <Hourglass size={14} className="mt-0.5 shrink-0 text-amber" /><span><b className="text-ink">{label}.</b> {text}</span>
            </div>
          ))}
          <Field label="Amount" hint={vault?.asset.ada ? 'Converted at lovelace\'s 6 decimals.'
            : asset ? 'In base units: an unlisted token has no registry decimals.' : undefined}>
            <AmountInput value={amount} onChange={setAmount} ticker={vault ? inputTicker(vault) : ''} placeholder="10"
              disabled={action.busy} data-testid="deposit-amount" />
          </Field>
          {vault && !vault.asset.ada && (
            <Field label="Lovelace sent with the token" hint={MIN_ADA_HINTS[outcome]}>
              <input className={`${inputClass} font-mono`} inputMode="numeric" value={lovelace} disabled={action.busy}
                onChange={(event) => setLovelace(event.target.value)} data-testid="deposit-lovelace" />
            </Field>
          )}
          <div className="flex gap-2 rounded-xl border border-lime/20 bg-lime/5 px-3 py-2 text-xs text-muted">
            <Info size={14} className="mt-0.5 shrink-0 text-lime" />
            <span>The node builds the transaction from your wallet's UTxOs, but this client decodes it and refuses it
              unless it spends only your UTxOs, pays exactly this vault with your deposit datum, returns the rest to
              you and pays at most the configured fee. You review the decoded values before the wallet signs.</span>
          </div>
          {step && <p className="text-sm text-muted" role="status" data-testid="deposit-step">{step}</p>}
          {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
        </form>
      )}
    </Modal>
  );
}

/**
 * A deposit from submission to its ledger record; polls until the record exists (or the deadline passes). The record
 * is decoded from its proof and checked; its guidance is the node's, re-read whenever the chain's committed point or
 * freeze changes.
 */
export function DepositTracker({ item, testId, compact }: { item: DepositSubmitted; testId: string; compact?: boolean }) {
  const { api, config, info, now } = usePayments();
  const record = useQuery({ ...depositQuery(api!, info!, item, infoPoint(info)), enabled: !!api && !!info });
  // The last record stays shown while the chain's new point is re-read; a failed read never unshows it.
  const shown = useLast(record.data?.found ? record.data : undefined);
  const deposit = shown?.deposit;
  const late = !deposit && now > item.submittedAtMs + DEPOSIT_DEADLINE_MS;
  const vault = info?.vaults.find((entry) => entry.vaultId === item.vaultId);
  const decimals = vault?.decimals ?? 0;
  const credited = deposit?.status === 'CREDITED';
  const held = deposit?.reason === 'PENDING_LISTING';
  const guidance = shown?.recovery;
  // The node's guidance, credited records included (exit mode turns a credit into a BalanceExit), only at the
  // chain's current point and freeze.
  const recovery = !deposit ? null
    : record.isError ? `Unavailable: the re-read failed (${errorMessage(record.error)}); retrying.`
      : record.isPlaceholderData || record.isFetching || stale(shown?.committed, guidance, info) || !guidance
        ? 'Unavailable: re-reading the deposit at the chain\'s current height.'
      : recoveryText(guidance);
  const steps: Step[] = [
    { label: 'Signed', state: 'done' },
    { label: 'On Cardano', state: 'done' },
    { label: held ? 'Held' : deposit && !credited ? deposit.status.toLowerCase() : 'Credited',
      state: credited || held ? 'done' : deposit ? 'failed' : late ? 'todo' : 'active' },
  ];
  const link = explorerLink(config?.explorerTxUrl ?? '', item.txId);
  const text = credited ? `CREDITED ${formatUnits(deposit.creditedAmount, decimals)} ${vault ? vaultLabel(vault) : ''}`.trim()
    : deposit ? `${deposit.status} (${deposit.reason})`
      : record.isError ? `Unavailable: ${errorMessage(record.error)}. Retrying.`
        : late ? 'not credited within 10 minutes; check the deposit record later'
          : 'waiting for L1 stability and the next app-ledger block…';
  return (
    <div className="space-y-3">
      {!compact && <div className="text-sm">Deposit of <b>{item.label}</b> submitted.</div>}
      <Stepper steps={steps} />
      <p className={credited ? 'text-sm font-semibold text-accent-strong' : held ? 'text-sm text-amber'
        : deposit ? 'text-sm text-rose' : 'text-sm text-muted'}
        data-testid={testId} aria-live="polite">{text}</p>
      {recovery && <p className="text-xs text-muted" data-testid="deposit-recovery">{recovery}</p>}
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-faint" data-testid="deposit-tx">
        <span>L1 tx <span className="font-mono">{short(item.txId, 10)}</span>#{item.outputIndex}</span>
        {link && <a href={link} target="_blank" rel="noreferrer" className="inline-flex items-center gap-1 text-accent-strong hover:underline">
          view on explorer <ExternalLink size={11} /></a>}
      </div>
    </div>
  );
}
