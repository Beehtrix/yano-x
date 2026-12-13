import { Wallet } from 'lucide-react';
import type { WalletDescriptor } from '../lib/wallet';
import { EmptyState, ErrorBox, Modal } from '../ui';

/** The CIP-30 wallets this browser offers. Each signer picks their own. */
export function WalletPicker({ wallets, sdkError, onConnect, onClose }: { wallets: WalletDescriptor[];
  sdkError: string | null; onConnect: (wallet: WalletDescriptor) => void; onClose: () => void }) {
  return (
    <Modal title="Connect a wallet" subtitle="CIP-30 with signData (CIP-8)" icon={<Wallet size={18} />} onClose={onClose}
      data-testid="wallet-picker">
      <div className="space-y-2">
        {sdkError && <ErrorBox>{sdkError}</ErrorBox>}
        {wallets.length === 0 && <EmptyState icon={<Wallet size={18} />} title="No CIP-30 wallet found">
          Install or unlock a Cardano wallet extension that supports signData, then try again.</EmptyState>}
        {wallets.map((wallet) => (
          <button key={wallet.key} type="button" onClick={() => onConnect(wallet)} data-testid={`wallet-${wallet.key}`}
            className="flex w-full items-center gap-3 rounded-xl border border-line px-3 py-2 text-left text-sm font-medium transition hover:border-accent/50">
            {wallet.icon ? <img src={wallet.icon} alt="" width={24} height={24} /> : <Wallet size={20} className="text-faint" />}
            {wallet.name}
          </button>
        ))}
      </div>
    </Modal>
  );
}
