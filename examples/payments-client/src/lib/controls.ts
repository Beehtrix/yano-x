/**
 * ADR-066 asset controls as a holder sees them: the trust label additions of a controlled asset (what its issuer can
 * do, with each authority's M-of-N), the account's frozen, held, issuer-paused and KYC status per asset, and the
 * client's pre-check, which refuses before signing a transfer or withdrawal the ledger would refuse, in the ledger's
 * own order (AssetPaymentsStateMachine.transfer, then AssetControls.transferRefusal): the members' asset status, the
 * issuer pause, the sender's hold, freeze and KYC, then the recipient's hold, freeze and KYC. A voluntary withdrawal
 * is refused by the issuer pause, a hold or a freeze only (withdrawalRefusal); KYC never gates it.
 *
 * The ledger decides again at block time; this check only spares the user a signature that cannot succeed. A
 * control never stops a deposit from crediting, nor a forced withdrawal or an exit (ADR-066 I59, I62).
 */
import type {
  AccountControlsView, AccountKycAsset, AccountKycView, AssetControlStatus, AuthorityView, ControlsView, RoleName
} from './api';

/** What the ledger's controls leave available (I59, I62). */
export const ESCAPE_NOTE = 'Ledger controls never block deposits, forced withdrawals or exits; the asset\'s own L1 '
  + 'rules and the vault\'s status still apply.';

/**
 * W10: whether deposits of the asset credit now, from its registry status: not while the members hold the asset
 * (ISSUER_HOLD) or pause its deposits (depositsEnabled false). Null when the asset is not known here.
 */
export function depositsCredit(vault: { status?: string; depositsEnabled?: boolean } | undefined): boolean | null {
  if (!vault?.status) return null;
  return vault.status !== 'ISSUER_HOLD' && vault.depositsEnabled !== false;
}

/** ADR-066 D1, §1.5: for a CIP-113 token the exit itself still follows the issuer's own L1 rules. */
export const CIP113_EXIT_NOTE = 'This is an issuer-controlled (CIP-113) token: its exit still follows the issuer\'s '
  + 'own rules on Cardano, which can include an L1 freeze or pause.';

/** The exit app's documentation: forced withdrawal and exit without this client or the operator. */
export const EXIT_APP_DOCS = 'https://github.com/bloxbean/yano-x/blob/main/examples/exit-app/README.md';

/** The trust labels of ADR-066 D9 in plain words. */
export const TRUST_LABELS: Record<string, string> = {
  ISSUER_CONTROLLED: 'Issuer-controlled token (CIP-113): the issuer\'s own L1 rules apply to it',
  ISSUER_CAN_FREEZE_ACCOUNTS: 'Issuer can freeze accounts',
  ISSUER_CAN_FORCE_TRANSFERS: 'Issuer can force transfers',
  ISSUER_CAN_PAUSE_TRANSFERS: 'Issuer can pause transfers',
  KYC_POLICY: 'KYC may be required to send or to receive',
};

export function trustLabelText(label: string): string {
  return TRUST_LABELS[label] ?? label;
}

/** The control labels (ADR-066), apart from the asset-kind label ISSUER_CONTROLLED. */
export function controlLabels(labels: string[] | undefined): string[] {
  return (labels ?? []).filter((label) => label !== 'ISSUER_CONTROLLED' && label in TRUST_LABELS);
}

export const ROLE_NAMES: Record<RoleName, string> = {
  freezer: 'Freezer', forcedTransfer: 'Forced transfer', pauser: 'Pauser', kycManager: 'KYC manager',
};

/** Who exercises each power: an authority's M-of-N, the admin's included (the admin may act for every role). */
export interface AuthorityRow {
  role: string;
  mOfN: string;
  keys: string[];
  note: string;
}

export function authorityRows(controls: Pick<ControlsView, 'admin' | 'roles'>): AuthorityRow[] {
  const rows: AuthorityRow[] = [{ role: 'Issuer admin', mOfN: controls.admin.mOfN, keys: controls.admin.keys,
    note: 'holds every role; assigns role holders; rotates only with the new admin\'s signatures too' }];
  for (const name of Object.keys(ROLE_NAMES) as RoleName[]) {
    const role = controls.roles[name];
    if (!role?.enabled) continue;
    const holder: AuthorityView | null = role.holder;
    rows.push(holder
      ? { role: ROLE_NAMES[name], mOfN: holder.mOfN, keys: holder.keys, note: 'or the admin' }
      : { role: ROLE_NAMES[name], mOfN: controls.admin.mOfN, keys: controls.admin.keys, note: 'held by the admin' });
  }
  return rows;
}

/** An account's restrictions for one asset: the members' hold (every asset) and the issuer's freeze and pause. */
export interface Restriction {
  held: boolean;
  frozen: boolean;
  issuerPaused: boolean;
}

export function restrictionOf(view: AccountControlsView | undefined, vaultId: string): Restriction {
  const asset: AssetControlStatus | undefined = view?.assets.find((entry) => entry.vaultId === vaultId);
  return { held: !!view?.held, frozen: !!asset?.frozen, issuerPaused: !!asset?.issuerPaused };
}

/** Statuses whose transfers the members allow (PaymentsRecords.AssetStatus.transfersEnabled). */
const TRANSFER_STATUSES = ['ACTIVE', 'DEPOSITS_PAUSED'];

/** What the registry entry says (payments/info): its members' status, the issuer pause, transfersEnabled. */
export interface AssetGate {
  status?: string;
  transfersEnabled?: boolean;
  controls?: Pick<ControlsView, 'issuerPaused'>;
}

/**
 * W7: the members' asset status, at the point each Java handler checks it: a transfer (owner or session) is refused
 * TRANSFERS_PAUSED before its recipient is looked at (AssetPaymentsStateMachine.transfer); a voluntary withdrawal is
 * refused ASSET_RETIRED, then ASSET_HELD (ISSUER_HOLD), before the controls (AssetPaymentsStateMachine.withdraw).
 */
export function statusRefusal(vault: Pick<AssetGate, 'status'> | undefined, action: 'transfer' | 'withdraw'):
  string | null {
  const status = vault?.status;
  if (!status) return null;
  if (action === 'transfer') return TRANSFER_STATUSES.includes(status) ? null : 'TRANSFERS_PAUSED';
  if (status === 'RETIRED') return 'ASSET_RETIRED';
  if (status === 'ISSUER_HOLD') return 'ASSET_HELD';
  return null;
}

export interface RefusalInput {
  /** The asset's registry entry, from payments/info. */
  vault?: AssetGate;
  /** accounts/{id}/kyc of the sender and the recipient, when read (absent: KYC is read from canSend / canReceive). */
  senderKyc?: AccountKycView | null;
  recipientKyc?: AccountKycView | null;
}

function kycOf(view: AccountKycView | null | undefined, vaultId: string): AccountKycAsset | undefined {
  return view?.assets.find((entry) => entry.vaultId === vaultId);
}

export function restricted(restriction: Restriction): boolean {
  return restriction.held || restriction.frozen || restriction.issuerPaused;
}

/**
 * The code the ledger would refuse a transfer of {@code vaultId} with, or null. The account controls' {@code canSend}
 * and {@code canReceive} account for both pauses, the hold, the freeze and KYC; a false one that none of the named
 * flags explains is a missing KYC attestation.
 */
export function transferRefusal(sender: AccountControlsView, recipient: AccountControlsView | null, vaultId: string,
                                input: RefusalInput = {}): string | null {
  const asset = (view: AccountControlsView) => view.assets.find((entry) => entry.vaultId === vaultId);
  const from = restrictionOf(sender, vaultId);
  if (input.vault?.status && !TRANSFER_STATUSES.includes(input.vault.status)) return 'TRANSFERS_PAUSED';
  if (from.issuerPaused || input.vault?.controls?.issuerPaused) return 'ASSET_PAUSED_BY_ISSUER';
  if (input.vault?.transfersEnabled === false || asset(sender)?.transfersEnabled === false) return 'TRANSFERS_PAUSED';
  if (from.held) return 'ACCOUNT_HELD';
  if (from.frozen) return 'ACCOUNT_FROZEN';
  const senderKyc = kycOf(input.senderKyc, vaultId);
  if (senderKyc ? senderKyc.canSendByKyc === false : asset(sender)?.canSend === false) return 'KYC_REQUIRED';
  if (recipient) {
    const to = restrictionOf(recipient, vaultId);
    if (to.held) return 'RECIPIENT_HELD';
    if (to.frozen) return 'RECIPIENT_FROZEN';
    const recipientKyc = kycOf(input.recipientKyc, vaultId);
    if (recipientKyc ? recipientKyc.canReceiveByKyc === false : asset(recipient)?.canReceive === false) {
      return 'RECIPIENT_KYC_REQUIRED';
    }
  }
  return null;
}

/**
 * The code the ledger would refuse a voluntary withdrawal of {@code vaultId} with, or null: the issuer pause, the
 * hold, the freeze (AssetControls.withdrawalRefusal). The members' TRANSFERS_PAUSED and KYC never gate a withdrawal.
 */
export function withdrawalRefusal(account: AccountControlsView, vaultId: string,
                                  vault?: AssetGate): string | null {
  const restriction = restrictionOf(account, vaultId);
  if (restriction.issuerPaused || vault?.controls?.issuerPaused) return 'ASSET_PAUSED_BY_ISSUER';
  if (restriction.held) return 'ACCOUNT_HELD';
  if (restriction.frozen) return 'ACCOUNT_FROZEN';
  return null;
}

/** The account's KYC for one asset, in words: verified by whom and until when, or what is missing. */
export interface KycSummary {
  required: boolean;
  /** Null: unknown (the node had no committed block time to judge expiry). */
  verified: boolean | null;
  text: string;
  verifier?: string;
  expiresAtMs?: number;
}

export function kycSummary(view: AccountKycView | undefined, vaultId: string): KycSummary | null {
  const asset = kycOf(view, vaultId);
  if (!asset?.kycEnabled) return null;
  const required = asset.requireSender || asset.requireReceiver;
  const needs = [asset.requireSender && 'send', asset.requireReceiver && 'receive'].filter(Boolean).join(' and ');
  if (asset.verified === null) {
    return { required, verified: null, text: 'KYC status unknown: the node could not judge expiry at the committed '
      + 'block time' };
  }
  const valid = asset.attestations.filter((entry) => entry.validNow)
    .sort((left, right) => (right.expiresAtMs ?? 0) - (left.expiresAtMs ?? 0))[0];
  if (asset.verified && valid) {
    return { required, verified: true, verifier: valid.verifier, expiresAtMs: valid.expiresAtMs,
      text: `KYC verified until ${new Date(valid.expiresAtMs ?? 0).toLocaleDateString()}` };
  }
  const revoked = asset.attestations.some((entry) => entry.revoked);
  const expired = asset.attestations.some((entry) => entry.seq !== undefined && !entry.revoked
    && entry.validNow === false);
  return { required, verified: false, text: required
    ? `Not KYC-verified${revoked ? ' (revoked)' : expired ? ' (expired)' : ''}: needed to ${needs} this asset`
    : 'Not KYC-verified (not required now)' };
}

/** What a restricted account still cannot do with one asset, for a balance card. */
export function restrictionText(restriction: Restriction): string | null {
  const reasons: string[] = [];
  if (restriction.held) reasons.push('the ledger\'s members have put this account on hold (every asset)');
  if (restriction.frozen) reasons.push('the issuer has frozen this account for this asset');
  if (restriction.issuerPaused) reasons.push('the issuer has paused this asset\'s transfers and withdrawals');
  if (reasons.length === 0) return null;
  const sentence = reasons.join('; ');
  return `${sentence.charAt(0).toUpperCase()}${sentence.slice(1)}. Sending and voluntary withdrawals are refused.`;
}

/** Thrown before review when the controls would refuse the action; carries the ledger's code. */
export class ControlsRefusal extends Error {
  constructor(readonly code: string, message: string) {
    super(message);
  }
}
