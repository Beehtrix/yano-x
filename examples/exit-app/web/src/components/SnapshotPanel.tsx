import { FileJson, X } from 'lucide-react';
import { useState } from 'react';
import { parseAccountIds, parseClaimIds } from '../lib/ids';
import { Button, Card, ErrorBox, Field, inputClass } from '../ui';

export interface LoadedSnapshot {
  name: string;
  size: number;
  data: unknown;
  summary: string;
}

export const MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024;

export function summarizeSnapshot(data: unknown): string {
  if (!data || typeof data !== 'object' || Array.isArray(data)) return 'not a snapshot object';
  const snapshot = data as Record<string, unknown>;
  const count = (key: string) => (Array.isArray(snapshot[key]) ? `${(snapshot[key] as unknown[]).length} ${key}` : null);
  return [snapshot.height !== undefined ? `height ${String(snapshot.height)}` : null,
    typeof snapshot.mode === 'string' ? snapshot.mode : null, count('proofs'), count('claims'), count('requests')]
    .filter(Boolean).join(' · ') || 'no recognised fields';
}

/** The file's text, through FileReader where Blob.text is missing. */
function fileText(file: File): Promise<string> {
  if (typeof file.text === 'function') return file.text();
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(reader.error ?? new Error('cannot read the file'));
    reader.readAsText(file);
  });
}

export async function readSnapshotFile(file: File): Promise<LoadedSnapshot> {
  if (file.size > MAX_SNAPSHOT_BYTES) throw new Error('the file is larger than 16 MiB');
  const data: unknown = JSON.parse(await fileText(file));
  if (!data || typeof data !== 'object' || Array.isArray(data)) throw new Error('a snapshot is a JSON object');
  return { name: file.name, size: file.size, data, summary: summarizeSnapshot(data) };
}

/**
 * The optional saved snapshot (kept in this page's memory only, sent with discovery and builds), extra account ids
 * to look up (an account whose owner key changed, for example) and claim ids to look up directly (an older claim
 * that node discovery no longer lists).
 */
export function SnapshotPanel({ snapshot, onSnapshot, accountIds, onAccountIds, claimIds = [], onClaimIds }: {
  snapshot: LoadedSnapshot | null; onSnapshot: (snapshot: LoadedSnapshot | null) => void;
  accountIds: string[]; onAccountIds: (ids: string[]) => void;
  claimIds?: string[]; onClaimIds?: (ids: string[]) => void;
}) {
  const [error, setError] = useState<string | null>(null);
  const [text, setText] = useState(accountIds.join('\n'));
  const [claimText, setClaimText] = useState(claimIds.join('\n'));
  return (
    <Card className="space-y-3 p-4" data-testid="snapshot">
      <div className="flex items-center gap-2">
        <FileJson size={18} className="text-accent" />
        <h2 className="text-base font-semibold">Saved data <span className="text-xs font-normal text-faint">optional</span></h2>
      </div>
      <p className="text-xs text-muted">
        If the operators are gone, load the snapshot file you (or anyone) saved. It stays in this page and is sent
        only to the builder with your requests. Every proof in it is checked against the root on L1.
      </p>
      {snapshot ? (
        <div className="flex items-center justify-between gap-2 rounded-xl border border-line bg-surface-2 px-3 py-2 text-sm"
          data-testid="snapshot-loaded">
          <span className="min-w-0 truncate"><b>{snapshot.name}</b> · {snapshot.summary}</span>
          <Button variant="subtle" onClick={() => onSnapshot(null)} aria-label="Remove the snapshot"><X size={15} /></Button>
        </div>
      ) : (
        <Field label="Snapshot file (JSON)">
          <input type="file" accept="application/json,.json" data-testid="snapshot-file" className={inputClass}
            onChange={(event) => {
              const file = event.target.files?.[0];
              if (!file) return;
              setError(null);
              readSnapshotFile(file).then(onSnapshot, (failure: unknown) =>
                setError(`Cannot read ${file.name}: ${failure instanceof Error ? failure.message : failure}`));
            }} />
        </Field>
      )}
      <Field label="Extra account ids" optional hint="56 hex characters each; your wallet's own accounts are found anyway.">
        <textarea rows={2} value={text} data-testid="account-ids" className={inputClass}
          onChange={(event) => setText(event.target.value)}
          onBlur={() => {
            try {
              onAccountIds(parseAccountIds(text));
              setError(null);
            } catch (failure) {
              setError(failure instanceof Error ? failure.message : String(failure));
            }
          }} />
      </Field>
      {onClaimIds && (
        <Field label="Claim ids" optional hint="64 hex characters each, at most 16: a withdrawal reserved for you that
          discovery does not list (an older one, for example).">
          <textarea rows={2} value={claimText} data-testid="claim-ids" className={inputClass}
            onChange={(event) => setClaimText(event.target.value)}
            onBlur={() => {
              try {
                onClaimIds(parseClaimIds(claimText));
                setError(null);
              } catch (failure) {
                setError(failure instanceof Error ? failure.message : String(failure));
              }
            }} />
        </Field>
      )}
      {error && <ErrorBox>{error}</ErrorBox>}
    </Card>
  );
}
