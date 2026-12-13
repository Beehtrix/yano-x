import { Megaphone } from 'lucide-react';
import { useMemo, useState } from 'react';
import { displayAddress, paymentKeyHash } from '../lib/address';
import type { DiscoveredAccount, Exit, ManifestResponse } from '../lib/api';
import type { Deployment } from '../lib/deployment';
import type { FlowInput } from '../lib/flow';
import { fromHex, toHex } from '../lib/hex';
import { accountId, PAYMENT_KEY, STAKE_KEY } from '../lib/ids';
import { enterpriseAddress, smartWalletAddress } from '../lib/ownership';
import type { ForcedRequestSpec } from '../lib/plutus';
import { Button, Card, ErrorBox, Field, inputClass } from '../ui';
import { ExitCard } from './Exits';

export interface WalletKeys {
  /** Wallet addresses (hex) a payout may go to. */
  addresses: string[];
  paymentKeys: string[];
  stakeKeys: string[];
}

/** The manifest's vault ids and kinds, for the vault picker; any 32-byte id may also be typed. */
export function manifestVaults(manifest: ManifestResponse): { vaultId: string; kind: string; label: string }[] {
  const vaults = Array.isArray(manifest.vaults) ? manifest.vaults as Record<string, unknown>[] : [];
  return vaults.filter((v) => typeof v?.vaultId === 'string' && /^[0-9a-f]{64}$/i.test(v.vaultId as string))
    .map((v) => ({ vaultId: (v.vaultId as string).toLowerCase(), kind: String(v.kind ?? ''),
      label: `${String(v.kind ?? 'vault').toLowerCase()}${v.unit ? ` · ${String(v.unit).slice(0, 16)}` : ''}` }));
}

export interface AccountOption {
  id: string;
  kind: 'PAYMENT_KEY' | 'STAKE_KEY' | 'ENTERED';
  /**
   * The wallet key that owns the account (payment or stake); for an entered account, the wallet payment key its id
   * was derived from, if any (only the default of the requester picker), else null.
   */
  key: string | null;
  label: string;
  /** Why this wallet cannot post a forced request for it, or null. */
  blocked: string | null;
  /** Discovery's note on the account, if any. */
  note: string | null;
}

const STAKE_BLOCKED = 'A stake-key account\'s forced request is funded and signed at the stake key\'s enterprise '
  + 'address, which a CIP-30 wallet cannot hold; use the payment-key account.';

/**
 * The accounts a forced request may name: each wallet payment key's account (that key requests), each stake key's
 * (blocked: a wallet cannot fund it), and each entered id (after an owner rotation; the user picks which wallet
 * payment key is the account's current owner). An entered id is always an entered account, even when it is the
 * account of a key still in the wallet (items 27, 40): after a rotation that old key is no longer the owner, so the
 * picker is shown, defaulting to that payment key, or to the first payment key for a stake key's account.
 */
export function accountOptions(keys: WalletKeys | null, extraAccountIds: string[], discovered: DiscoveredAccount[] = [])
  : AccountOption[] {
  if (!keys) return [];
  const note = (id: string) => discovered.find((a) => a.accountId === id)?.reason ?? null;
  const entered = new Set(extraAccountIds);
  const options: AccountOption[] = [
    ...keys.paymentKeys.map((k) => {
      const id = accountId(PAYMENT_KEY, k);
      return entered.has(id)
        ? { id, kind: 'ENTERED' as const, key: k, label: 'entered', blocked: null, note: note(id) }
        : { id, kind: 'PAYMENT_KEY' as const, key: k, label: `payment key ${k.slice(0, 8)}…`, blocked: null,
          note: null };
    }),
    ...keys.stakeKeys.map((k): AccountOption => {
      const id = accountId(STAKE_KEY, k);
      return entered.has(id)
        ? { id, kind: 'ENTERED', key: null, label: 'entered', blocked: null, note: note(id) }
        : { id, kind: 'STAKE_KEY', key: k, label: `stake key ${k.slice(0, 8)}…`, blocked: note(id) ?? STAKE_BLOCKED,
          note: null };
    })];
  for (const id of extraAccountIds) {
    if (!options.some((o) => o.id === id)) {
      options.push({ id, kind: 'ENTERED', key: null, label: 'entered', blocked: null, note: note(id) });
    }
  }
  return options;
}

/**
 * The forced request form (NORMAL mode, censorship path): a forced withdrawal or a D18 release posted on L1. The
 * page keeps exactly what was entered and checks the inbox datum against it (rule 11). The requester is the
 * selected account's owner key, so the ledger does not refuse the request as NOT_OWNER after its fee is paid; a
 * withdrawal from a CIP-113 vault pays the requester's smart wallet. The held deposits the builder found are offered
 * for a forced release; old requests to burn are listed below the form.
 */
export function ForcedPanel({ manifest, deployment, keys, extraAccountIds, accounts: discovered = [],
  releases = [], burns, now, onAct }: {
  manifest: ManifestResponse; deployment: Deployment; keys: WalletKeys | null; extraAccountIds: string[];
  accounts?: DiscoveredAccount[]; releases?: Exit[]; burns: Exit[]; now: number; onAct: (input: FlowInput) => void;
}) {
  const { networkId } = deployment;
  const [kind, setKind] = useState<'FORCED_WITHDRAW' | 'FORCED_RELEASE'>('FORCED_WITHDRAW');
  const [account, setAccount] = useState('');
  const [requesterChoice, setRequesterChoice] = useState('');
  const [vaultId, setVaultId] = useState('');
  const [amount, setAmount] = useState('');
  const [all, setAll] = useState(false);
  const [recipient, setRecipient] = useState('');
  const [error, setError] = useState<string | null>(null);
  const vaults = useMemo(() => manifestVaults(manifest), [manifest]);
  const accounts = useMemo(() => accountOptions(keys, extraAccountIds, discovered),
    [keys, extraAccountIds, discovered]);
  const selected = accounts.find((a) => a.id === account) ?? accounts[0] ?? null;
  const requester = !selected || selected.blocked ? null
    : selected.kind === 'PAYMENT_KEY' ? selected.key : requesterChoice || selected.key || keys?.paymentKeys[0] || null;
  const target = (vaultId || vaults[0]?.vaultId || '').trim().toLowerCase();
  // A CIP-113 vault pays the requester's smart wallet under that vault's own programmable logic base (item 25).
  const cip113 = kind === 'FORCED_WITHDRAW' && (deployment.plbByVault.has(target)
    || vaults.some((v) => v.vaultId === target && v.kind === 'CIP113'));

  /**
   * A held deposit's forced release, from a discovered card. The card is the builder's, so its account and requester
   * must be this wallet's before the page takes them as what the user asks for (rule 11 then checks the datum). For
   * an entered (rotated) account the card's requester is the key that derives the account, not its owner now (item
   * 40), so the requester is the one chosen in the form for that account.
   */
  const release = (exit: Exit) => {
    setError(null);
    const { accountId: account0, depositId, requesterKeyHash } = exit.action as Record<string, unknown>;
    let requesterKey = String(requesterKeyHash ?? '').toLowerCase();
    const accountIdHex = String(account0 ?? '').toLowerCase();
    const deposit = String(depositId ?? '').toLowerCase();
    const option = accounts.find((a) => a.id === accountIdHex);
    if (option?.kind === 'ENTERED') {
      if (selected?.id !== option.id) {
        setAccount(option.id);
        setRequesterChoice('');
        setError('This account was entered by id: choose its requesting key above, then press Request again.');
        return;
      }
      if (!keys || !requester || !keys.paymentKeys.includes(requester)) {
        setError('Choose which of your payment keys owns the account now.');
        return;
      }
      requesterKey = requester;
    } else {
      if (!keys || !keys.paymentKeys.includes(requesterKey)) {
        setError('This release would be signed by a key that is not this wallet\'s; it is not offered.');
        return;
      }
      if (!option) {
        setError('This release names an account that is not this wallet\'s; it is not offered.');
        return;
      }
      if (option.blocked) {
        setError(option.blocked);
        return;
      }
      if (option.kind === 'PAYMENT_KEY' && option.key !== requesterKey) {
        setError('This release would be requested by another key than the account\'s owner; it is not offered.');
        return;
      }
    }
    if (!/^[0-9a-f]{64}$/.test(deposit)) {
      setError('This release names no deposit id.');
      return;
    }
    const spec: ForcedRequestSpec = { accountId: accountIdHex, vaultId: deposit, amount: null,
      requesterKeyHash: requesterKey, recipient: toHex(enterpriseAddress(requesterKey, networkId)) };
    onAct({ action: { kind: 'FORCED_RELEASE', accountId: accountIdHex, depositId: deposit,
      requesterKeyHash: requesterKey }, request: spec, title: 'Forced deposit release' });
  };

  const submit = () => {
    setError(null);
    try {
      if (!keys || keys.paymentKeys.length === 0) throw new Error('Connect a wallet with a payment key first.');
      if (!selected) throw new Error('Choose the account.');
      if (selected.blocked) throw new Error(selected.blocked);
      if (!requester || !keys.paymentKeys.includes(requester)) {
        throw new Error('Choose which of your payment keys owns the account now.');
      }
      if (!/^[0-9a-f]{64}$/.test(target)) {
        throw new Error(`Enter the ${kind === 'FORCED_RELEASE' ? 'deposit' : 'vault'} id (64 hex characters).`);
      }
      let spec: ForcedRequestSpec;
      if (kind === 'FORCED_RELEASE') {
        spec = { accountId: selected.id, vaultId: target, amount: null, requesterKeyHash: requester,
          recipient: toHex(enterpriseAddress(requester, networkId)) };
      } else {
        let to: string;
        if (cip113) {
          const plb = deployment.plbByVault.get(target);
          if (!plb) throw new Error('The pinned manifest names no programmable logic base for this CIP-113 vault.');
          to = toHex(smartWalletAddress(plb, requester, networkId));
        } else {
          to = recipient || keys.addresses[0];
          if (!to || paymentKeyHash(fromHex(to)) === null) {
            throw new Error('Choose one of your addresses as recipient.');
          }
        }
        let quantity: bigint | null = null;
        if (!all) {
          if (!/^\d+$/.test(amount.trim()) || BigInt(amount.trim()) <= 0n) {
            throw new Error('Enter the amount in base units (a whole number), or tick ALL.');
          }
          quantity = BigInt(amount.trim());
        }
        spec = { accountId: selected.id, vaultId: target, amount: quantity, recipient: to,
          requesterKeyHash: requester };
      }
      const action = kind === 'FORCED_RELEASE'
        ? { kind, accountId: spec.accountId, depositId: spec.vaultId, requesterKeyHash: requester }
        : { kind, accountId: spec.accountId, vaultId: spec.vaultId, amount: spec.amount === null ? 'ALL'
          : spec.amount.toString(), recipient: spec.recipient, requesterKeyHash: requester };
      onAct({ action, request: spec, title: kind === 'FORCED_RELEASE' ? 'Forced deposit release' : 'Forced withdrawal' });
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : String(failure));
    }
  };

  return (
    <Card className="space-y-3 p-4" data-testid="forced">
      <div className="flex items-center gap-2">
        <Megaphone size={18} className="text-accent" />
        <h2 className="text-base font-semibold">Forced request</h2>
      </div>
      <p className="text-xs text-muted">If the operators ignore your withdrawal, post it on Cardano. They must process it
        in time, or anyone may put the vault into exit mode. The request locks a little ADA in the inbox, which you
        get back when you burn it.</p>
      <div className="grid gap-3 sm:grid-cols-2">
        <Field label="Request">
          <select className={inputClass} value={kind} data-testid="forced-kind"
            onChange={(event) => setKind(event.target.value as typeof kind)}>
            <option value="FORCED_WITHDRAW">Withdraw a balance</option>
            <option value="FORCED_RELEASE">Release a held deposit</option>
          </select>
        </Field>
        <Field label="Account" hint={selected?.blocked ?? selected?.note ?? undefined}>
          <select className={inputClass} value={selected?.id ?? ''} data-testid="forced-account"
            onChange={(event) => {
              setAccount(event.target.value);
              setRequesterChoice('');
            }}>
            {accounts.map((a) => <option key={a.id} value={a.id}>{a.id.slice(0, 12)}… ({a.label}{a.blocked
              ? ', unavailable' : ''})</option>)}
          </select>
        </Field>
        {selected?.kind === 'ENTERED' && (
          <Field label="Requesting key" hint="The payment key that owns this account now (after a rotation, the new
            owner). The request is funded and signed by it.">
            <select className={inputClass} value={requester ?? ''} data-testid="forced-requester"
              onChange={(event) => setRequesterChoice(event.target.value)}>
              {(keys?.paymentKeys ?? []).map((k) => <option key={k} value={k}>payment key {k.slice(0, 12)}…</option>)}
            </select>
          </Field>
        )}
        <Field label={kind === 'FORCED_RELEASE' ? 'Deposit id' : 'Vault or lane id'}>
          <input className={inputClass} list="forced-vaults" value={vaultId} data-testid="forced-vault"
            placeholder={vaults[0]?.vaultId ?? '64 hex characters'} onChange={(event) => setVaultId(event.target.value)} />
          <datalist id="forced-vaults">{vaults.map((v) => <option key={v.vaultId} value={v.vaultId}>{v.label}</option>)}
          </datalist>
        </Field>
        {kind === 'FORCED_WITHDRAW' && (<>
          <Field label="Amount (base units)">
            <input className={inputClass} inputMode="numeric" value={amount} disabled={all} data-testid="forced-amount"
              onChange={(event) => setAmount(event.target.value)} />
            <label className="mt-1 flex items-center gap-2 text-xs text-muted">
              <input type="checkbox" checked={all} onChange={(event) => setAll(event.target.checked)}
                data-testid="forced-all" /> ALL of it
            </label>
          </Field>
          {cip113 ? (
            <p className="text-xs text-muted sm:col-span-2" data-testid="forced-smart-wallet">A CIP-113 vault pays your
              smart wallet: the programmable logic base staked to the requesting key.</p>
          ) : (
            <Field label="Pay to" className="sm:col-span-2">
              <select className={inputClass} value={recipient} data-testid="forced-recipient"
                onChange={(event) => setRecipient(event.target.value)}>
                {(keys?.addresses ?? []).map((a) => <option key={a} value={a}>{displayAddress(fromHex(a))}</option>)}
              </select>
            </Field>
          )}
        </>)}
      </div>
      {error && <ErrorBox>{error}</ErrorBox>}
      <Button onClick={submit} disabled={!keys || !requester} data-testid="forced-submit"
        title={selected?.blocked ?? undefined}>Review the request</Button>
      {releases.length > 0 && (
        <div className="space-y-2 pt-2" data-testid="group-FORCED_RELEASE">
          <h3 className="text-sm font-semibold">Your held deposits</h3>
          <p className="text-xs text-muted">The ledger holds these deposits. Ask on Cardano for their release; once
            released, take the refund above.</p>
          {releases.map((exit) => <ExitCard key={exit.id} exit={exit} now={now} canAct={!!keys} onAct={release} />)}
        </div>
      )}
      {burns.length > 0 && (
        <div className="space-y-2 pt-2" data-testid="group-FORCED_BURN">
          <h3 className="text-sm font-semibold">Your old requests</h3>
          {burns.map((exit) => <ExitCard key={exit.id} exit={exit} now={now} canAct={!!keys}
            onAct={(e) => onAct({ action: e.action, exit: e, title: 'Burn an old forced request' })} />)}
        </div>
      )}
    </Card>
  );
}
