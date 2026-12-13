/** Adapted from examples/payments-client/src/components/WalletPicker.tsx: no stake-key option, no DevKit SDK. */
import { ChevronRight, Wallet } from 'lucide-react';
import { useState } from 'react';
import { UnsupportedWalletError, type WalletDescriptor } from '../lib/wallet';
import { EmptyState, ErrorBox, Modal, Spinner } from '../ui';

export function connectErrorText(error: unknown): string {
  const message = error instanceof Error ? error.message : String((error as { info?: string })?.info ?? error);
  return error instanceof UnsupportedWalletError ? `Unsupported wallet: ${message}` : `Cannot connect: ${message}`;
}

export function WalletPicker({ wallets, onConnect, onClose }: {
  wallets: WalletDescriptor[];
  onConnect: (descriptor: WalletDescriptor) => Promise<void>;
  onClose: () => void;
}) {
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  const connect = async (descriptor: WalletDescriptor) => {
    setBusy(descriptor.key);
    setError(null);
    try {
      await onConnect(descriptor);
      onClose();
    } catch (failure) {
      setError(connectErrorText(failure));
    } finally {
      setBusy(null);
    }
  };

  return (
    <Modal title="Connect a wallet" icon={<Wallet size={18} />} onClose={onClose} data-testid="wallet-picker"
      subtitle="Any CIP-30 wallet on the deployment's network. Your keys stay in the wallet.">
      <div className="space-y-4">
        <div className="grid gap-2" data-testid="wallet-list">
          {wallets.length === 0 && (
            <EmptyState icon={<Wallet size={18} />} title="No CIP-30 wallet found in this page">
              Install or enable a Cardano wallet extension, then reload.
            </EmptyState>
          )}
          {wallets.map((descriptor) => (
            <button key={descriptor.key} type="button" data-testid={`wallet-${descriptor.key}`}
              disabled={busy !== null} onClick={() => void connect(descriptor)}
              className="group flex w-full items-center gap-3 rounded-xl border border-line bg-surface px-3 py-2.5 text-left transition hover:border-accent/50 hover:bg-accent/5 disabled:opacity-60">
              {descriptor.icon
                ? <img src={descriptor.icon} alt="" className="h-8 w-8 rounded-lg" />
                : <span className="grid h-8 w-8 place-items-center rounded-lg bg-ink/5 text-muted"><Wallet size={16} /></span>}
              <span className="min-w-0 flex-1">
                <span className="block truncate text-sm font-semibold">{descriptor.name}</span>
                <span className="block truncate text-[11px] text-faint">window.cardano.{descriptor.key}</span>
              </span>
              {busy === descriptor.key ? <Spinner className="text-accent" />
                : <ChevronRight size={16} className="text-faint transition group-hover:text-accent" />}
            </button>
          ))}
        </div>
        {error && <ErrorBox data-testid="wallet-error">{error}</ErrorBox>}
      </div>
    </Modal>
  );
}
