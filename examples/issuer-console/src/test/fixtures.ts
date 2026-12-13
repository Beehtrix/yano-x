/** Shared fixtures: a chain whose USDM vault declares controls, on the Java vectors' domain and keys. */
import type { AuthorityView, ControlsView, Info, VaultView } from '../lib/api';
import { V } from './vectors';

export const [W1, W2, W3] = V.wallets;
const proof = { keyHex: 'aa', valueHex: null, height: 7, proofPath: '' };

export function view(threshold: number, keys: string[]): AuthorityView {
  return { threshold, keys: [...keys].sort(), mOfN: `${threshold}-of-${keys.length}` };
}

/** Admin 2-of-3 (wallets 1-3); freezer 1-of-1 (wallet 3); forced transfer 2-of-2 (wallets 1, 2); pauser: the admin. */
export const CONTROLS: ControlsView = {
  powers: ['FREEZE', 'FORCED_TRANSFER', 'PAUSE'],
  admin: view(2, [W1.keyHash, W2.keyHash, W3.keyHash]),
  roles: {
    freezer: { enabled: true, holder: view(1, [W3.keyHash]), heldByAdmin: false },
    forcedTransfer: { enabled: true, holder: view(2, [W1.keyHash, W2.keyHash]), heldByAdmin: false },
    pauser: { enabled: true, holder: null, heldByAdmin: true },
    kycManager: { enabled: false, holder: null, heldByAdmin: true },
  },
  kycPolicy: null,
  trustLabels: ['ISSUER_CAN_FREEZE_ACCOUNTS', 'ISSUER_CAN_FORCE_TRANSFERS', 'ISSUER_CAN_PAUSE_TRANSFERS'],
  issuerPaused: false, issuerPause: null, issuerTopic: 'asset-payments.issuer', proof, pauseProof: proof,
};

export const USDM: VaultView = {
  vaultId: V.vaultId,
  asset: { policyId: 'f0'.repeat(28), assetName: '5553444d', unit: 'f0'.repeat(28) + '5553444d', ada: false },
  ticker: 'USDM', decimals: 6, status: 'ACTIVE', trustLabels: ['ISSUER_CONTROLLED', ...CONTROLS.trustLabels],
  controls: CONTROLS,
};

export const ADA: VaultView = { vaultId: '01'.repeat(32), asset: { policyId: '', assetName: '', unit: 'lovelace',
  ada: true }, ticker: 'ADA', decimals: 6, status: 'ACTIVE', trustLabels: [] };

export const INFO: Info = {
  chainId: 'payments-devnet-1', committed: { height: 7, stateRoot: '3c'.repeat(32) },
  intentDomain: { networkMagic: 42, addressNetworkId: 0, chainId: 'payments-devnet-1', genesisId: '6c'.repeat(32),
    applicationId: 'asset-payments' },
  domainId: V.domainId, maxIntentTtlMs: 600_000, vaults: [ADA, USDM], exitMode: { frozen: false },
};
