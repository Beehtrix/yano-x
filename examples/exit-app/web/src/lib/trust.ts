/**
 * The trust label's data-availability field (ADR-059 D8g §7 and §9, r28), read from the pinned manifest's
 * `dataAvailability.mode` and worded here, so a builder cannot change what the page says about it. The builder's own
 * `dataAvailabilityLabel` and `proofSources` are left out of the pin and only describe that builder.
 */
import { pinnedView, type Manifest } from './deployment';

export type DataAvailabilityLabel = 'PUBLISHED' | 'MEMBER_RETENTION' | 'OPERATORS_ONLY' | 'UNSTATED' | 'INVALID';

export interface DataAvailability {
  mode: string;
  label: DataAvailabilityLabel;
  meaning: string;
  /** The store notices the pinned manifest states, each in plain words (empty when none). */
  notices: string[];
}

const MODES: Record<string, Omit<DataAvailability, 'mode' | 'notices'>> = {
  published: { label: 'PUBLISHED', meaning: 'Anyone can rebuild the state at the frozen root from L1 and the published'
    + ' data, so exits work with every operator gone for as long as a store keeps that data: only a store run'
    + ' independently of the operators outlives them.' },
  'member-retention': { label: 'MEMBER_RETENTION', meaning: 'Exits work while one member organization survives and'
    + ' serves proofs, or with the user\'s own saved proofs for the frozen root.' },
  none: { label: 'OPERATORS_ONLY', meaning: 'Exits need an operator\'s proofs, or the user\'s own saved proofs for the'
    + ' frozen root.' },
};

/** The plain words for the ledger's store notices (DataAvailability in asset-payments). */
const NOTICES: Record<string, string> = {
  'local files only (demo)': 'Local files only (demo): the published data is kept only in files on the operators\''
    + ' own machines, so it does not outlive them. Keep your own saved snapshot.',
  'no independent store declared': 'No independent store declared: every store is run by the operators themselves,'
    + ' so the published data may disappear with them. Keep your own saved snapshot.',
};

/** The manifest's notices in plain words; an unknown notice is shown as stated, bounded. */
export function noticesOf(field: unknown): string[] {
  const list = field !== null && typeof field === 'object' && !Array.isArray(field)
    ? (field as Record<string, unknown>).notices : undefined;
  if (!Array.isArray(list)) return [];
  return list.filter((n): n is string => typeof n === 'string' && n.length > 0).slice(0, 8)
    .map((n) => NOTICES[n] ?? n.slice(0, 200));
}

/** The deployment's data-availability mode, from the pinned manifest only. */
export function dataAvailabilityOf(manifest: Manifest): DataAvailability {
  const field = pinnedView(manifest).dataAvailability;
  if (field === undefined || field === null) {
    return { mode: 'unstated', label: 'UNSTATED', meaning: 'The deployment manifest does not state the'
      + ' data-availability mode: exits work with proofs from a node, from published data, or from your own saved'
      + ' snapshot.', notices: [] };
  }
  const mode = typeof field === 'object' && !Array.isArray(field) ? (field as Record<string, unknown>).mode : null;
  const known = typeof mode === 'string' && Object.hasOwn(MODES, mode) ? MODES[mode] : null;
  if (!known) {
    return { mode: String(mode), label: 'INVALID', meaning: 'The manifest names an unknown data-availability mode;'
      + ' do not rely on proofs being available without the operators.', notices: [] };
  }
  const notices = noticesOf(field);
  // A file-only demo never promises independent stores.
  const meaning = notices.some((n) => n.startsWith('Local files only')) && mode === 'published'
    ? 'Anyone can rebuild the state from L1 and the published data while the data is reachable; this deployment keeps'
      + ' it only in local files (a demo), so it does not outlive the operators.'
    : known.meaning;
  return { mode: mode as string, ...known, meaning, notices };
}

/** Where this builder takes proofs from, in plain words (from its own, unpinned `proofSources`). */
export function proofSourcesText(manifest: Manifest): string {
  const sources = manifest.proofSources;
  const object = sources !== null && typeof sources === 'object' && !Array.isArray(sources)
    ? sources as Record<string, unknown> : {};
  const names = ['your saved snapshot'];
  if (object.published === true) names.push('published data rebuilt from L1');
  if (object.nodes === true || manifest.nodes === true) names.push('the configured nodes');
  return `This builder takes proofs from ${names.join(', ')}. Every proof is checked against the root on L1.`;
}
