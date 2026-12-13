/**
 * D18 (ADR-059 D8g §9, r28): the trust label as data, with its data-availability field. The node supplies the mode,
 * its one sentence of meaning and the notices; the client words the label and states, as a fallback, what each mode
 * means when an older node sends no meaning.
 */
import type { TrustView } from './api';

export const CUSTODY_LABEL_TEXT: Record<string, string> = {
  FEDERATED_COSIGNED_WITH_ESCAPE_HATCH: 'A threshold of members co-signs payouts; it can censor withdrawals and could'
    + ' authorize an invalid root. Once a reserved, anchored claim is older than the exit delay, anyone can pay it;'
    + ' if operators censor a forced withdrawal or stop anchoring, anyone can put the vault into exit mode and every'
    + ' user withdraws their balance as of the last anchored root.',
};

/** The meaning of each data-availability label, as the ledger words it (DataAvailability.Mode). */
export const DATA_AVAILABILITY_TEXT: Record<string, string> = {
  PUBLISHED: 'Exits work with every operator gone: anyone rebuilds the state at the frozen root from L1 and the data'
    + ' published to independent stores.',
  MEMBER_RETENTION: 'Exits work while one member organization survives and serves proofs, or with the user\'s own saved'
    + ' proofs for the frozen root.',
  OPERATORS_ONLY: 'Exits need an operator\'s proofs, or the user\'s own saved proofs for the frozen root.',
};

export interface TrustSummary {
  label: string;
  labelText: string;
  /** PUBLISHED, MEMBER_RETENTION or OPERATORS_ONLY; null when the node sends no data-availability field. */
  dataAvailability: string | null;
  meaning: string;
  notices: string[];
  receiptsRetention: string | null;
  /** True when saved proofs are what the user's exits may rely on (every mode but PUBLISHED). */
  saveProofs: boolean;
}

/** The trust label to show, from {@code info.trust}; null when the node shows none. */
export function trustSummary(trust: TrustView | undefined | null): TrustSummary | null {
  if (!trust || typeof trust.label !== 'string') return null;
  const da = trust.dataAvailability;
  const label = da && typeof da.label === 'string' ? da.label : null;
  const notices = Array.isArray(da?.notices) ? da!.notices.filter((n): n is string => typeof n === 'string') : [];
  return {
    label: trust.label,
    labelText: CUSTODY_LABEL_TEXT[trust.label] ?? '',
    dataAvailability: label,
    meaning: (typeof da?.meaning === 'string' && da.meaning) || (label ? DATA_AVAILABILITY_TEXT[label] ?? '' : ''),
    notices,
    receiptsRetention: typeof da?.receiptsRetention === 'string' ? da.receiptsRetention : null,
    saveProofs: label !== 'PUBLISHED',
  };
}
