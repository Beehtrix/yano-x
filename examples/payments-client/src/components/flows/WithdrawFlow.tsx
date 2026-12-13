import { ArrowUpFromLine } from 'lucide-react';
import { useEffect, useState } from 'react';
import { settlementMinAda, withdraw } from '../../flows';
import { formatUnits } from '../../lib/amounts';
import { addressToBech32 } from '../../lib/bech32';
import { inputTicker, vaultLabel } from '../../lib/display';
import { describeCode } from '../../lib/errors';
import { statusRefusal, withdrawalRefusal } from '../../lib/controls';
import { useAccountControls, useAccountView, usePayments } from '../../state';
import { EscapeNote } from '../Controls';
import { Button, ErrorBox, Field, inputClass, Modal } from '../../ui';
import { AmountInput, AssetSelect, Stepper, useAction } from '../common';

export function WithdrawFlow({ onClose, initialVault }: { onClose: () => void; initialVault?: string }) {
  const { info, wallet, account, flow, track, toast } = usePayments();
  const view = useAccountView().data;
  const controls = useAccountControls(account?.accountId).data;
  const vaults = info?.vaults ?? [];
  const [vaultId, setVaultId] = useState(initialVault ?? vaults[0]?.vaultId ?? '');
  const [amount, setAmount] = useState('');
  const [all, setAll] = useState(false);
  const [lovelace, setLovelace] = useState('0');
  const [to, setTo] = useState(() => (wallet ? addressToBech32(wallet.changeAddress) : ''));
  const action = useAction();
  const vault = vaults.find((entry) => entry.vaultId === vaultId);
  const balance = view?.balances.find((entry) => entry.vaultId === vaultId);
  const minAda = info && vault ? settlementMinAda(info, vault) : null;
  const credit = BigInt(balance?.minAdaCredit ?? '0');
  // A token payout carries min-ADA from the asset's credit: offer as much as one payout may take.
  useEffect(() => {
    if (!vault || vault.asset.ada || !info) return;
    const cap = BigInt(info.payoutLovelaceCap);
    setLovelace((credit < cap ? credit : cap).toString());
  }, [vaultId, balance?.minAdaCredit]); // the vault and its credit only: the user may edit the field after
  const lovelaceValue = /^\d+$/.test(lovelace.trim()) ? BigInt(lovelace.trim()) : 0n;
  const exitOnly = minAda !== null && lovelaceValue < minAda;
  // ADR-066: a hold, a freeze or the issuer pause refuses a voluntary withdrawal; a forced withdrawal still works.
  const refused = statusRefusal(vault, 'withdraw') ?? (controls ? withdrawalRefusal(controls, vaultId, vault) : null);

  const go = () => action.run(async () => {
    const submitted = await withdraw(flow(), { vaultId, amount, all, lovelace, to }, balance);
    track(submitted);
    toast({ tone: 'default', title: 'Withdrawal submitted', detail: 'Reserved on the ledger once accepted.' });
    onClose();
  });

  return (
    <Modal title="Withdraw to Cardano" icon={<ArrowUpFromLine size={18} />} onClose={onClose} data-testid="withdraw-sheet"
      subtitle="Reserves the amount on the ledger; a settlement batch pays it to your L1 address."
      footer={<>
        <Button variant="ghost" onClick={onClose}>Cancel</Button>
        <Button onClick={() => void go()} busy={action.busy}
          disabled={!vault || !to.trim() || (!all && !amount.trim()) || !info?.withdrawalsEnabled || exitOnly || !!refused}
          data-testid="withdraw-go">Review &amp; sign</Button>
      </>}>
      <form className="space-y-4" onSubmit={(event) => { event.preventDefault(); void go(); }}>
        {info && !info.withdrawalsEnabled && <ErrorBox>{describeCode('WITHDRAWALS_DISABLED')}</ErrorBox>}
        <Field label="Asset">
          <AssetSelect vaults={vaults} value={vaultId} onChange={setVaultId} balances={view?.balances}
            disabled={action.busy} data-testid="withdraw-vault" />
        </Field>
        {refused && (
          <div role="alert" data-testid="controls-refusal"
            className="space-y-1 rounded-xl border border-rose/30 bg-rose/10 px-3 py-2 text-sm text-rose">
            <div>{describeCode(refused)} <span className="font-mono text-[11px]">({refused})</span></div>
            <EscapeNote cip113={vault?.trustLabels?.includes('ISSUER_CONTROLLED')} vault={vault} />
          </div>
        )}
        <Field label="Amount" hint={<>
          {balance && `${formatUnits(balance.available, balance.decimals)} available. `}
          {vault?.asset.ada && info && `At least ${formatUnits(info.minAdaPayout, 6)} ADA.`}
        </>}>
          <AmountInput value={all && balance ? formatUnits(balance.available, balance.decimals) : amount}
            onChange={setAmount} ticker={vault ? inputTicker(vault) : ''} disabled={action.busy || all}
            data-testid="withdraw-amount" />
        </Field>
        <label className="flex items-center gap-2 text-sm text-muted">
          <input type="checkbox" checked={all} onChange={(event) => setAll(event.target.checked)} disabled={action.busy}
            data-testid="withdraw-all" className="h-4 w-4 accent-[var(--color-accent)]" />
          Withdraw everything available
        </label>
        {vault && !vault.asset.ada && (
          <Field label="Min-ADA credit to spend (lovelace)"
            hint={balance && `${formatUnits(balance.minAdaCredit, 6)} ADA credit available for this asset.`}>
            <input className={`${inputClass} font-mono`} inputMode="numeric" value={lovelace} disabled={action.busy}
              onChange={(event) => setLovelace(event.target.value)} data-testid="withdraw-lovelace" />
          </Field>
        )}
        {exitOnly && minAda !== null && (
          <ErrorBox data-testid="withdraw-exit-only">
            A {vault ? vaultLabel(vault) : ''} payout must carry at least {formatUnits(minAda, 6)} ADA of min-ADA credit,
            or the operator never settles it and only Exit can pay it.{' '}
            {credit < minAda
              ? `This account has ${formatUnits(credit, 6)} ADA of credit for this asset. Tokens received by transfer `
                + 'carry no credit; deposit this asset from Cardano (its lovelace becomes the credit) to withdraw it.'
              : `Enter at least ${minAda} lovelace.`}
          </ErrorBox>
        )}
        <Field label="Destination address" hint="Defaults to your wallet's change address.">
          <input className={`${inputClass} font-mono`} value={to} onChange={(event) => setTo(event.target.value)}
            disabled={action.busy} spellCheck={false} data-testid="withdraw-to" />
        </Field>
        <div className="space-y-2 rounded-xl border border-line/70 bg-surface-2 px-3 py-2.5">
          <div className="text-xs font-semibold text-muted">What happens next</div>
          <Stepper steps={[{ label: 'Reserved', state: 'todo' }, { label: 'Settling', state: 'todo' },
            { label: 'Paid on L1', state: 'todo' }]} />
          <p className="text-[11px] text-faint">Reserved when the ledger accepts it. Settling while a settlement batch
            is open. Paid when the payout observer sees the L1 payout, with its transaction id.</p>
        </div>
        {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
      </form>
    </Modal>
  );
}
