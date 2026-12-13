/** Display helpers shared by the views. Nothing here decides what is signed. */
import type { Committed, Listing, ProofRef, VaultView } from './api';
import type { Fact } from './proof';

export function short(hex: string, keep = 10): string {
  return hex.length <= 2 * keep + 3 ? hex : `${hex.slice(0, keep)}…${hex.slice(-keep)}`;
}

/** The bare ticker (ADA, or a shortened unit): only where the full label is shown next to it. */
export function tickerOf(vault: Pick<VaultView, 'ticker' | 'asset'>): string {
  return vault.ticker || (vault.asset.ada ? 'ADA' : short(vault.asset.unit, 8));
}

/**
 * The suffix of an amount input: the bare ticker for ADA and a dedicated vault's token, and none for a lane, whose
 * selector and caption next to the input name it with its policy id and listing source (a lane ticker never stands
 * alone, ADR-065 D13).
 */
export function inputTicker(vault: Pick<VaultView, 'ticker' | 'asset'> & { kind?: string }): string {
  return vault.kind === 'LANE' ? '' : tickerOf(vault);
}

/**
 * The asset's display name: the registry ticker, ADA, or a shortened unit. A lane's ticker is never shown alone
 * (ADR-065 D13): it carries its policy id and listing source, e.g. "NEWT (policy e1e1e1…e1e1e1, governed @12)".
 * Display metadata only; the ledger acts on the asset id.
 */
export function vaultLabel(vault: Pick<VaultView, 'ticker' | 'asset'> & { kind?: string; listing?: Listing }): string {
  const ticker = tickerOf(vault);
  if (vault.kind !== 'LANE') return ticker;
  const listing = vault.listing ? `, ${listingBadge(vault.listing)!.toLowerCase()}` : ', not listed';
  return `${ticker} (${policyText(vault)}${listing})`;
}

/** The full AssetId the ledger uses (policy id and asset name hex), independent of the node's ticker. */
export function assetIdText(vault: Pick<VaultView, 'asset'>): string {
  return vault.asset.ada ? 'lovelace (ADA)' : `${vault.asset.policyId}.${vault.asset.assetName}`;
}

/** A view's fact for the proof check: its key and value, with the height and root the view was read at. */
export function factOf(ref: ProofRef, committed: Committed): Fact {
  return { keyHex: ref.keyHex, valueHex: ref.valueHex, height: committed.height, stateRoot: committed.stateRoot };
}

/** The registry status as a short label and tone. */
export function vaultStatus(status: string): { label: string; tone: 'accent' | 'amber' | 'rose' | 'default' } {
  switch (status) {
    case 'ACTIVE': return { label: 'Active', tone: 'accent' };
    case 'DEPOSITS_PAUSED': return { label: 'Deposits paused', tone: 'amber' };
    case 'TRANSFERS_PAUSED': return { label: 'Transfers paused', tone: 'amber' };
    case 'WIND_DOWN': return { label: 'Winding down', tone: 'amber' };
    case 'RETIRED': return { label: 'Retired', tone: 'rose' };
    default: return { label: status, tone: 'default' };
  }
}

export function explorerLink(template: string, txId: string | null | undefined): string | null {
  // The id may come from the node, so only a plain 32-byte hex transaction id is put into a link.
  return template && txId && /^[0-9a-f]{64}$/i.test(txId) ? template.replace('{tx}', txId.toLowerCase()) : null;
}

/**
 * Where a registry entry came from (ADR-065 D13): its kind and listing source. A lane is never identified by its
 * ticker alone: this caption goes next to every lane ticker, with the policy id.
 */
export function listingText(vault: { kind?: string; listing?: Listing }): string {
  const kind = vault.kind === 'LANE' ? 'open-vault lane' : 'dedicated vault';
  if (!vault.listing) return kind;
  return vault.listing.source === 'GOVERNED' ? `${kind}, listed by governance at height ${vault.listing.height}`
    : `${kind}, listed at genesis`;
}

/** The short listing badge: Genesis, or Governed @height. */
export function listingBadge(listing: Listing | undefined): string | null {
  if (!listing) return null;
  return listing.source === 'GOVERNED' ? `Governed @${listing.height}` : 'Genesis';
}

/** The policy id, shortened, that goes next to a ticker. */
export function policyText(vault: Pick<VaultView, 'asset'>): string {
  return vault.asset.ada ? 'lovelace' : `policy ${short(vault.asset.policyId, 6)}`;
}

/** A lane's credit state as a badge: creditable, or held with the reason (D6 gates). */
export function laneState(vault: Pick<VaultView, 'kind' | 'creditable' | 'creditBlockedBy' | 'funded'>):
  { label: string; tone: 'accent' | 'amber' | 'default'; title: string } | null {
  if (vault.kind !== 'LANE') return null;
  const blockers = vault.creditBlockedBy ?? [];
  if (vault.creditable === true) return { label: 'Creditable', tone: 'accent', title: 'Deposits are credited now' };
  if (blockers.length > 0 || vault.creditable === false) {
    return { label: vault.funded === false ? 'Not funded' : 'Deposits held', tone: 'amber',
      title: `Deposits are held until: ${blockers.join(', ') || 'the lane is creditable'}` };
  }
  return { label: 'Lane', tone: 'default', title: 'The node did not report the lane\'s credit state' };
}
