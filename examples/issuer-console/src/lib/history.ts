/**
 * The commands this browser submitted, per chain, so their receipts can be followed and looked up again. Browser
 * storage is a convenience: it may be empty (a private window, cleared data), and every read is guarded.
 */
export interface SubmittedCommand {
  vaultId: string;
  commandId: string;
  title: string;
  notAfterMs: number;
  submittedAtMs: number;
}

const KEY = (chainId: string) => `yano-x-issuer-console/${chainId}/submitted`;
const MAX = 50;

export function loadHistory(chainId: string): SubmittedCommand[] {
  try {
    const raw = JSON.parse(localStorage.getItem(KEY(chainId)) ?? '[]') as SubmittedCommand[];
    return Array.isArray(raw) ? raw.filter((entry) => typeof entry?.commandId === 'string'
      && /^[0-9a-f]{64}$/.test(entry.commandId) && /^[0-9a-f]{64}$/.test(entry.vaultId)).slice(0, MAX) : [];
  } catch {
    return [];
  }
}

export function saveHistory(chainId: string, list: SubmittedCommand[]): void {
  try {
    localStorage.setItem(KEY(chainId), JSON.stringify(list.slice(0, MAX)));
  } catch {
    // Storage unavailable: the list lives until the tab closes.
  }
}
