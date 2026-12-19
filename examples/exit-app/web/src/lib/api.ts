/**
 * The exit builder's HTTP API (examples/exit-app/builder). The builder holds no keys and signs nothing; this page
 * treats every answer as untrusted for value and checks each transaction itself (txcheck.ts).
 */
import type { Manifest } from './deployment';
import type { ActionKind, BuildResponse } from './txcheck';

export class BuilderError extends Error {
  constructor(readonly code: string, message: string, readonly status: number) {
    super(message);
  }
}

export interface ManifestResponse extends Manifest {
  builderVersion?: string;
  l1?: { networkId?: number; tipSlot?: number; tipTimeMs?: number };
}

export interface Trigger {
  name: string;
  satisfied: boolean;
  /** When it can be satisfied, if it is not yet. */
  atMs: number | null;
  detail: string | null;
  /** For a censored-request trigger, the forced request's outpoint ("tx id#index"), which ENTER_EXIT_MODE takes. */
  request?: string;
}

export interface StatusResponse {
  mode: 'NORMAL' | 'EXIT';
  frozenHeight?: number | string | null;
  frozenRoot?: string | null;
  frozenAtMs?: number | null;
  anchor?: { height?: number | string; root?: string; postedAtMs?: number } | null;
  exitModeTriggers?: unknown;
}

export type ExitState = 'READY' | 'NOT_YET' | 'BLOCKED';

export interface Action {
  kind: ActionKind;
  [field: string]: unknown;
}

export interface ExitAmount {
  unit: string;
  quantity: string;
  lovelace?: string | null;
  /** Every token the payout carries (a refund's or a forced request's), decimal quantities. */
  assets?: { unit: string; quantity: string }[];
}

export interface Exit {
  id: string;
  kind: ActionKind;
  vault?: { kind: 'DEDICATED' | 'OPEN_LANE' | 'CIP113'; index?: number; unit: string; vaultId: string } | null;
  /** A payout's amount; null for maintenance and for a card whose amount is malformed. */
  amount?: ExitAmount | null;
  /** Maintenance counts (ACCEPT_PROVED: deposits, CONSOLIDATE: outputs). */
  detail?: { deposits?: number; outputs?: number } | null;
  state: ExitState;
  readyAtMs?: number | null;
  reason?: string | null;
  signer?: string | null;
  action: Action;
}

/** One account discovery looked at, and whether this wallet can post a forced request for it. */
export interface DiscoveredAccount {
  accountId: string;
  credentialKind: 'PAYMENT_KEY' | 'STAKE_KEY' | 'ENTERED' | string;
  keyHash?: string | null;
  forcedRequests?: 'READY' | 'BLOCKED' | string;
  reason?: string | null;
}

export interface DiscoverResponse {
  mode: 'NORMAL' | 'EXIT';
  exits: Exit[];
  accounts?: DiscoveredAccount[];
}

export interface DiscoverRequest {
  addresses: string[];
  accountIds?: string[];
  /** Claim ids to look up directly (at most 16, 64 hex characters each). */
  claimIds?: string[];
  snapshot?: unknown;
}

const KINDS = new Set<string>(['EXIT_CLAIM', 'BALANCE_EXIT', 'REFUND_RELEASED', 'REFUND_UNCREDITED', 'REFUND_ABSENT',
  'ACCEPT_PROVED', 'CONSOLIDATE', 'ENTER_EXIT_MODE', 'FORCED_WITHDRAW', 'FORCED_RELEASE', 'FORCED_BURN']);
const STATES = new Set<string>(['READY', 'NOT_YET', 'BLOCKED']);
const DECIMAL = /^\d{1,30}$/;

function plain(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : null;
}

function amountOf(value: unknown): ExitAmount | null {
  const a = plain(value);
  if (!a || typeof a.unit !== 'string' || typeof a.quantity !== 'string' || !DECIMAL.test(a.quantity)) return null;
  const lovelace = a.lovelace;
  if (lovelace !== undefined && lovelace !== null && (typeof lovelace !== 'string' || !DECIMAL.test(lovelace))) {
    return null;
  }
  let assets: ExitAmount['assets'];
  if (a.assets !== undefined && a.assets !== null) {
    if (!Array.isArray(a.assets)) return null;
    assets = [];
    for (const item of a.assets) {
      const asset = plain(item);
      if (!asset || typeof asset.unit !== 'string' || typeof asset.quantity !== 'string'
        || !DECIMAL.test(asset.quantity)) return null;
      assets.push({ unit: asset.unit, quantity: asset.quantity });
    }
  }
  return { unit: a.unit, quantity: a.quantity, ...(typeof a.lovelace === 'string' ? { lovelace: a.lovelace } : {}),
    ...(assets ? { assets } : {}) };
}

function count(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isInteger(value) && value >= 0 ? value : undefined;
}

/**
 * Discovery as this page can show it: a card that is not an object with an id, a known kind and state and an action
 * object is dropped; an amount without a string unit and decimal quantities becomes null (the card is shown without
 * one, and a payout built from it is refused for lacking an amount), so builder JSON cannot crash the page.
 */
export function sanitizeDiscovery(raw: unknown): DiscoverResponse {
  const response = plain(raw) ?? {};
  const exits: Exit[] = [];
  for (const item of Array.isArray(response.exits) ? response.exits : []) {
    const e = plain(item);
    const action = plain(e?.action);
    if (!e || !action || typeof e.id !== 'string' || typeof e.kind !== 'string' || !KINDS.has(e.kind)
      || typeof e.state !== 'string' || !STATES.has(e.state) || typeof action.kind !== 'string') continue;
    const vault = plain(e.vault);
    const detail = plain(e.detail);
    exits.push({
      id: e.id, kind: e.kind as ActionKind, state: e.state as ExitState, action: action as Action,
      vault: vault && typeof vault.kind === 'string' && typeof vault.vaultId === 'string'
        ? { kind: vault.kind as 'DEDICATED', vaultId: vault.vaultId, unit: typeof vault.unit === 'string' ? vault.unit
          : '', ...(count(vault.index) !== undefined ? { index: count(vault.index) } : {}) } : null,
      amount: amountOf(e.amount),
      detail: detail && (count(detail.deposits) !== undefined || count(detail.outputs) !== undefined)
        ? { deposits: count(detail.deposits), outputs: count(detail.outputs) } : null,
      readyAtMs: typeof e.readyAtMs === 'number' ? e.readyAtMs : null,
      reason: typeof e.reason === 'string' ? e.reason : null,
      signer: typeof e.signer === 'string' ? e.signer : null
    });
  }
  const accounts: DiscoveredAccount[] = [];
  for (const item of Array.isArray(response.accounts) ? response.accounts : []) {
    const a = plain(item);
    if (!a || typeof a.accountId !== 'string' || typeof a.credentialKind !== 'string') continue;
    accounts.push({ accountId: a.accountId.toLowerCase(), credentialKind: a.credentialKind,
      keyHash: typeof a.keyHash === 'string' ? a.keyHash.toLowerCase() : null,
      forcedRequests: typeof a.forcedRequests === 'string' ? a.forcedRequests : undefined,
      reason: typeof a.reason === 'string' ? a.reason : null });
  }
  return { mode: response.mode === 'EXIT' ? 'EXIT' : 'NORMAL', exits, accounts };
}

export interface BuildRequest {
  action: Action;
  wallet: { utxos: string[]; changeAddress: string };
  snapshot?: unknown;
}

/** exitModeTriggers as a list, from either a list or an object keyed by trigger name. */
export function triggersOf(status: StatusResponse): Trigger[] {
  const raw = status.exitModeTriggers;
  const entries: [string, unknown][] = Array.isArray(raw)
    ? raw.map((item, i) => [String((item as { name?: unknown; trigger?: unknown })?.name
      ?? (item as { trigger?: unknown })?.trigger ?? `trigger ${i + 1}`), item])
    : raw && typeof raw === 'object' ? Object.entries(raw as Record<string, unknown>) : [];
  return entries.map(([name, value]) => {
    const item = (value ?? {}) as Record<string, unknown>;
    const at = item.atMs ?? item.satisfiableAtMs ?? item.readyAtMs;
    const request = typeof item.request === 'string' && /^[0-9a-f]{64}#\d{1,5}$/i.test(item.request)
      ? item.request.toLowerCase() : undefined;
    return {
      name,
      satisfied: item.satisfied === true,
      atMs: typeof at === 'number' ? at : null,
      detail: typeof item.detail === 'string' ? item.detail : typeof item.reason === 'string' ? item.reason : null,
      ...(request ? { request } : {})
    };
  });
}

export function createBuilder(baseUrl: string, fetcher: typeof fetch = (...args) => fetch(...args)) {
  async function call<T>(path: string, body?: unknown): Promise<T> {
    let response: Response;
    try {
      response = await fetcher(`${baseUrl}${path}`, body === undefined ? { cache: 'no-store' } : {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
      });
    } catch (error) {
      throw new BuilderError('UNREACHABLE', `The builder at ${baseUrl || 'this origin'} cannot be reached (${
        error instanceof Error ? error.message : error}).`, 0);
    }
    const text = await response.text();
    let json: unknown = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    if (!response.ok) {
      const error = (json as { error?: { code?: string; message?: string } } | null)?.error;
      throw new BuilderError(error?.code ?? `HTTP_${response.status}`, error?.message ?? (text.slice(0, 300)
        || `HTTP ${response.status}`), response.status);
    }
    if (json === null) throw new BuilderError('BAD_RESPONSE', 'The builder returned no JSON.', response.status);
    return json as T;
  }
  return {
    baseUrl,
    manifest: () => call<ManifestResponse>('/api/manifest'),
    status: () => call<StatusResponse>('/api/status'),
    discover: async (request: DiscoverRequest) => sanitizeDiscovery(await call<unknown>('/api/discover', request)),
    build: (request: BuildRequest) => call<BuildResponse>('/api/build', request),
    submit: (signedTxCborHex: string) => call<{ txId: string }>('/api/submit', { signedTxCborHex }),
    tx: (txId: string) => call<{ confirmed: boolean; slot?: number | null }>(`/api/tx/${encodeURIComponent(txId)}`)
  };
}

export type Builder = ReturnType<typeof createBuilder>;
