/** Display helpers. Nothing here decides what is signed. */
import type { VaultView } from './api';

export function short(hex: string, keep = 8): string {
  return hex.length <= 2 * keep + 3 ? hex : `${hex.slice(0, keep)}…${hex.slice(-keep)}`;
}

export function vaultLabel(vault: Pick<VaultView, 'ticker' | 'asset'>): string {
  return vault.ticker || (vault.asset.ada ? 'ADA' : short(vault.asset.unit, 8));
}

export function assetIdText(vault: Pick<VaultView, 'asset'>): string {
  return vault.asset.ada ? 'lovelace (ADA)' : `${vault.asset.policyId}.${vault.asset.assetName}`;
}

/** "in 4m 05s", or "expired". */
export function countdown(untilMs: number, nowMs: number): string {
  const left = Math.floor((untilMs - nowMs) / 1_000);
  if (left <= 0) return 'expired';
  const minutes = Math.floor(left / 60);
  return minutes > 0 ? `in ${minutes}m ${String(left % 60).padStart(2, '0')}s` : `in ${left}s`;
}

export const POWER_TEXT: Record<string, string> = {
  FREEZE: 'Freeze accounts', FORCED_TRANSFER: 'Force transfers', PAUSE: 'Pause transfers', KYC: 'Require KYC',
};

export const ROLE_TEXT: Record<string, string> = {
  freezer: 'Freezer', forcedTransfer: 'Forced transfer', pauser: 'Pauser', kycManager: 'KYC manager',
  FREEZER: 'Freezer', FORCED_TRANSFER: 'Forced transfer', PAUSER: 'Pauser', KYC_MANAGER: 'KYC manager',
};
