/**
 * The verifier's page (ADR-066 D6a): a trusted KYC verifier connects its single-key wallet, writes an attestation or a
 * revocation for an account, signs it with CIP-30 signData and submits it on asset-payments.kyc.
 *
 * The verifier's own record of the check (free text or a file) is hashed here with blake2b-256 and never leaves the
 * browser: the ledger stores only the account, the verifier, seq, the dates and that hash (I65).
 *
 * Review is gated in the ledger's order (AssetControls / the kyc/attestations/message pre-check): a known verifier,
 * a registered account, a seq greater than the stored one, then permission to create the pair (a verifier no asset
 * trusts may only update an existing entry). A failed read is never taken for an absent entry. The reviewed body and
 * its signature are dropped whenever a signed field or the key changes, and each encode starts a new submission whose
 * status follows exactly that statement's (account, verifier) entry.
 */
import { useQuery } from '@tanstack/react-query';
import clsx from 'clsx';
import { BadgeCheck, FileUp, PenLine, Send, ShieldOff, Wallet } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { composeAttestation, submitAttestation } from '../flows';
import { ApiError, type IssuerApi, type KnownVerifiersPage, type KycEntryView } from '../lib/api';
import { short } from '../lib/display';
import { errorMessage } from '../lib/errors';
import { toHex } from '../lib/hex';
import {
  claimsHash, confirmation, decodeAttestationBody, decodeStoredEntry, kycKeyHex, type Attestation, type StoredEntry
} from '../lib/kyc';
import { connectWallet, signBody, type ConnectedWallet, type WalletDescriptor, type WalletKey } from '../lib/wallet';
import { useConsole } from '../state';
import { Badge, Button, Card, ErrorBox, Facts, Field, inputClass, Mono } from '../ui';
import { AccountIds, useResolved } from './Fields';
import { WalletPicker } from './WalletPicker';

const DAY_MS = 86_400_000;
const MAX_LONG = (1n << 63n) - 1n;

function dateInput(ms: number): string {
  return new Date(ms).toISOString().slice(0, 10);
}

type Known = KnownVerifiersPage['verifiers'][number];

/**
 * W4: the selected verifier among the known ones, following the cursor until it is exhausted (null: absent). A
 * cursor that does not move toward the first record is an error, never an endless scan.
 */
export async function findVerifier(api: Pick<IssuerApi, 'kycVerifiers'>, verifier: string): Promise<Known | null> {
  let before = 0;
  for (;;) {
    const page = await api.kycVerifiers(before);
    const found = page.verifiers.find((entry) => entry.verifier === verifier);
    if (found) return found;
    if (!page.nextBefore) return null;
    if (before !== 0 && page.nextBefore >= before) throw new Error('the known verifiers\' cursor does not advance');
    before = page.nextBefore;
  }
}

/**
 * W3: the stored (account, verifier) entry, from kyc/entries/{account}/{verifier}: served whether or not an asset
 * trusts the verifier now. 404 KYC_ENTRY_NOT_FOUND is "nothing stored"; any other failure is a failed read, never an
 * absent entry. seq and the times are decoded from the proven value (bigint), bound to this pair's key.
 */
export async function readEntry(api: Pick<IssuerApi, 'kycEntry'>, account: string, verifier: string):
  Promise<{ entry: StoredEntry | null; view: KycEntryView | null }> {
  let view: KycEntryView;
  try {
    view = await api.kycEntry(account, verifier);
  } catch (error) {
    if (error instanceof ApiError && error.status === 404 && error.code === 'KYC_ENTRY_NOT_FOUND') {
      return { entry: null, view: null };
    }
    throw error;
  }
  if (view.proof?.keyHex !== kycKeyHex(account, verifier) || !view.proof.valueHex) {
    throw new Error('the node answered with another pair\'s entry');
  }
  const entry = decodeStoredEntry(view.proof.valueHex);
  if (entry.account !== account || entry.verifier !== verifier) throw new Error('the stored entry names another pair');
  return { entry, view };
}

interface Review {
  /** The draft the body was encoded from: a change to any signed field or the key drops the review. */
  key: string;
  body: Uint8Array;
}

export function VerifierPage() {
  const { api, info, wallets, rescanWallets, walletSdkError } = useConsole();
  const [picker, setPicker] = useState(false);
  const [wallet, setWallet] = useState<ConnectedWallet | null>(null);
  const [signer, setSigner] = useState<WalletKey | null>(null);
  const [accountText, setAccountText] = useState('');
  const [revoke, setRevoke] = useState(false);
  const [expires, setExpires] = useState(() => dateInput(Date.now() + 365 * DAY_MS));
  const [seqText, setSeqText] = useState('');
  const [record, setRecord] = useState<{ name: string; hash: string } | null>(null);
  const [notes, setNotes] = useState('');
  const [review, setReview] = useState<Review | null>(null);
  /** X1: a wallet signature, bound to the body bytes it was requested for. */
  const [signature, setSignature] = useState<{ bodyHex: string; coseSign1Hex: string; coseKeyHex: string } | null>(
    null);
  const [submitted, setSubmitted] = useState<Attestation | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const file = useRef<HTMLInputElement>(null);
  // The reviewed body now, read when a wallet prompt returns: a signature for an older body is discarded (X1).
  const reviewedHex = useRef<string | null>(null);
  const networkId = info?.intentDomain.addressNetworkId ?? 0;
  const resolved = useResolved(accountText, networkId);
  const accountId = resolved.account?.accountId ?? null;
  const known = useQuery({ queryKey: ['kyc-verifier', api?.chainId, signer?.keyHash],
    queryFn: () => findVerifier(api!, signer!.keyHash), enabled: !!api && !!signer, retry: false });
  const pairRead = useQuery({ queryKey: ['kyc-entry', api?.chainId, accountId, signer?.keyHash],
    queryFn: () => readEntry(api!, accountId!, signer!.keyHash), enabled: !!api && !!accountId && !!signer,
    retry: false, refetchInterval: 15_000 });
  const account = useQuery({ queryKey: ['account', api?.chainId, accountId], queryFn: () => api!.account(accountId!),
    enabled: !!api && !!accountId, retry: false });
  // The submitted statement's own pair, polled until its outcome is known (W1).
  const followed = useQuery({
    // The same key as the page's own read of this pair, so the stored entry shown above follows it too.
    queryKey: ['kyc-entry', api?.chainId, submitted?.account, submitted?.verifier],
    queryFn: () => readEntry(api!, submitted!.account, submitted!.verifier),
    enabled: !!api && !!submitted,
    refetchInterval: (query) => !submitted || !query.state.data
      || confirmation(submitted, query.state.data.entry).state === 'waiting' ? 2_000 : false,
  });

  // The stored entry; null when the read failed (then, and only then, seq is entered by hand).
  const pair = signer && accountId && pairRead.isSuccess ? pairRead.data : null;
  const stored = pair?.entry ?? null;
  const nextSeq = stored ? stored.seq + 1n : 1n;
  const seq = seqText.trim() ? (/^\d+$/.test(seqText.trim()) ? BigInt(seqText.trim()) : -1n)
    : pair ? nextSeq : -1n;
  const expiresAtMs = revoke ? 0n : BigInt(Date.parse(`${expires}T00:00:00Z`) || 0);
  const claims = record?.hash ?? (notes.trim() ? claimsHash(notes) : null);
  const draftKey = JSON.stringify([signer?.keyHash, accountId, seq.toString(), expiresAtMs.toString(), claims]);

  reviewedHex.current = review ? toHex(review.body) : null;
  // W2: a change to any signed field or the key drops the reviewed body and its signature.
  useEffect(() => {
    if (review && review.key !== draftKey) {
      setReview(null);
      setSignature(null);
    }
  }, [draftKey, review]);

  if (!api || !info) return null;
  const trustedBy = known.data?.trustedBy ?? [];
  const problem = !signer ? 'Connect the verifier\'s wallet and pick its key.'
    : known.isError ? `Cannot read the known verifiers: ${errorMessage(known.error)}`
      : !known.isSuccess ? 'Reading the known verifiers…'
        : known.data === null ? 'This key is not a known verifier: no asset\'s policy has ever listed it, so the ledger '
          + 'writes nothing from it (UNKNOWN_VERIFIER).'
          : !accountId ? (resolved.problem ?? 'Enter the account.')
            : account.isError ? `Cannot read the account: ${errorMessage(account.error)}`
              : !account.isSuccess ? 'Reading the account…'
                : !account.data.registered ? 'The account is not registered: attestations are accepted only for '
                  + 'registered accounts (UNKNOWN_ACCOUNT).'
                  : pairRead.isPending && !pairRead.isError ? 'Reading the stored entry…'
                    : seq < 0n ? (pair ? 'seq is a whole number.' : `Cannot read the stored entry (`
                      + `${errorMessage(pairRead.error)}): enter seq yourself, greater than your last one.`)
                      : seq > MAX_LONG ? 'seq is at most 2^63-1 (OUT_OF_RANGE).'
                        : stored && seq <= stored.seq ? `seq must be greater than the stored ${stored.seq} (STALE_SEQ).`
                          : pair && !stored && trustedBy.length === 0 ? 'No asset trusts this verifier now, and it has '
                            + 'no entry for this account: it may only update existing entries (UNTRUSTED_VERIFIER).'
                              : !revoke && expiresAtMs <= BigInt(Date.now()) ? 'The expiry must be in the future.'
                                : !claims ? 'Add the verifier\'s record (text or a file) to hash.' : null;

  const run = async (label: string, action: () => Promise<void>) => {
    setBusy(label);
    setError(null);
    try {
      await action();
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(null);
    }
  };
  const connect = (descriptor: WalletDescriptor) => run('connect', async () => {
    setPicker(false);
    const connected = await connectWallet(descriptor, networkId);
    setWallet(connected);
    setSigner(connected.keys[0] ?? null);
  });
  const encode = () => run('encode', async () => {
    if (!signer || !accountId || !claims || !info.domainId) throw new Error('the attestation is incomplete');
    // U9: each encode starts a new statement: no signature or submission carries over.
    setSignature(null);
    setSubmitted(null);
    setReview(null);
    const key = draftKey;
    const body = await composeAttestation(api, { domainId: info.domainId, account: accountId,
      verifier: signer.keyHash, seq, issuedAtMs: BigInt(Date.now()), expiresAtMs, claimsHash: claims });
    setReview({ key, body });
  });
  const sign = () => run('sign', async () => {
    const requested = toHex(review!.body);
    const result = await signBody(wallet!, signer!, review!.body);
    if (reviewedHex.current !== requested) {
      throw new Error('The attestation changed while the wallet was signing; that signature was discarded. Sign again.');
    }
    setSignature({ bodyHex: requested, coseSign1Hex: result.signature, coseKeyHex: result.key });
  });
  const submit = () => run('submit', async () => {
    if (!signature || signature.bodyHex !== toHex(review!.body)) throw new Error('sign the reviewed attestation first');
    await submitAttestation(api, review!.body, { coseSign1Hex: signature.coseSign1Hex,
      coseKeyHex: signature.coseKeyHex }, networkId);
    setSubmitted(decodeAttestationBody(review!.body));
  });
  const decoded = review ? decodeAttestationBody(review.body) : null;
  const outcome = submitted && followed.data ? confirmation(submitted, followed.data.entry) : null;

  return (
    <div className="grid gap-6 lg:grid-cols-[minmax(0,1.3fr)_minmax(0,1fr)]" data-testid="verifier-page">
      <Card className="space-y-4 p-5">
        <h2 className="flex items-center gap-2 text-lg font-semibold"><BadgeCheck size={18} className="text-accent" />
          Attest an account (KYC verifier)</h2>
        <p className="text-xs text-muted">A trusted verifier signs that an account passed its KYC check, until a date, or
          revokes that. One key per verifier; your review, including any maker-checker step, happens before you sign.</p>
        {!wallet ? (
          <Button variant="ghost" onClick={() => { rescanWallets(); setPicker(true); }} busy={busy === 'connect'}
            data-testid="verifier-connect"><Wallet size={14} /> Connect the verifier's wallet</Button>
        ) : (
          <Field label="Verifier key" hint="The key hash is the verifier the attestation names.">
            <select className={inputClass} value={signer?.keyHash ?? ''} data-testid="verifier-key"
              onChange={(event) => setSigner(wallet.keys.find((key) => key.keyHash === event.target.value) ?? null)}>
              {wallet.keys.map((key) => <option key={key.keyHash} value={key.keyHash}>{key.keyHash}</option>)}
            </select>
          </Field>
        )}
        {signer && known.isSuccess && (
          <div className="flex flex-wrap gap-1" data-testid="verifier-status">
            {known.data ? <Badge tone="accent">known verifier</Badge> : <Badge tone="rose">not a known verifier</Badge>}
            {known.data && (trustedBy.length ? <Badge tone="accent">trusted by {trustedBy.length} asset(s)</Badge>
              : <Badge tone="amber">trusted by no asset now: it can only update existing entries</Badge>)}
          </div>
        )}
        <Field label="Account" hint="An account id (bech32 or hex), or an address whose key opened it.">
          <input className={clsx(inputClass, 'font-mono')} value={accountText} spellCheck={false}
            onChange={(event) => setAccountText(event.target.value)} data-testid="verifier-account" />
        </Field>
        {resolved.problem && <p className="text-xs text-rose">{resolved.problem}</p>}
        {accountId && <div className="rounded-xl border border-line/70 bg-surface-2 px-3 py-2">
          <AccountIds accountId={accountId} networkId={networkId} testId="verifier-account-ids" />
          {signer && pairRead.isError && <p className="mt-1 text-[11px] text-amber" data-testid="verifier-stored">
            Cannot read the stored entry: {errorMessage(pairRead.error)}. Enter seq yourself.</p>}
          {signer && pair && <p className="mt-1 text-[11px] text-faint" data-testid="verifier-stored">{stored
            ? `Stored from this verifier: seq ${stored.seq}, ${stored.expiresAtMs === 0n ? 'revoked'
              : `valid until ${new Date(Number(stored.expiresAtMs)).toLocaleDateString()}`}`
              + (pair.view && !pair.view.verifierTrusted ? '; no asset trusts this verifier now, so it counts for none.'
                : '.')
            : 'Nothing stored from this verifier for the account yet.'}</p>}
        </div>}
        <div className="flex gap-4 text-sm">
          <label className="flex items-center gap-2"><input type="radio" checked={!revoke} onChange={() => setRevoke(false)}
            data-testid="kind-attest" /> Attest</label>
          <label className="flex items-center gap-2"><input type="radio" checked={revoke} onChange={() => setRevoke(true)}
            data-testid="kind-revoke" /> Revoke (expiresAtMs = 0)</label>
        </div>
        {!revoke && <Field label="Valid until (UTC date)">
          <input type="date" className={clsx(inputClass, 'max-w-[200px]')} value={expires}
            onChange={(event) => setExpires(event.target.value)} data-testid="verifier-expires" />
        </Field>}
        <Field label="seq" hint={pair ? `The verifier's sequence for this pair: greater than the stored one. `
          + `Default ${nextSeq}.` : 'The verifier\'s sequence for this pair: greater than your last one for it.'}>
          <input className={clsx(inputClass, 'max-w-[220px] font-mono')} value={seqText}
            placeholder={pair ? nextSeq.toString() : 'required'}
            onChange={(event) => setSeqText(event.target.value)} inputMode="numeric" data-testid="verifier-seq" />
        </Field>
        <Field label="Your record of the check" hint="Hashed here (blake2b-256); the text or file never leaves this browser.">
          <textarea className={clsx(inputClass, 'min-h-[64px]')} value={notes} disabled={!!record}
            onChange={(event) => setNotes(event.target.value)} data-testid="verifier-notes"
            placeholder="e.g. your case reference and the documents you checked" />
        </Field>
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <Button variant="subtle" onClick={() => file.current?.click()}><FileUp size={14} /> Hash a file instead</Button>
          {record && <span>{record.name} <button type="button" className="text-faint underline"
            onClick={() => setRecord(null)}>clear</button></span>}
          <input ref={file} type="file" className="hidden" data-testid="verifier-file" onChange={(event) => {
            const chosen = event.target.files?.[0];
            event.target.value = '';
            if (chosen) void chosen.arrayBuffer().then((buffer) => setRecord({ name: chosen.name,
              hash: claimsHash(new Uint8Array(buffer)) }));
          }} />
        </div>
        <div className="rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-[11px] text-faint" data-testid="claims">
          On the ledger: claims hash <Mono className="break-all text-[11px]" data-testid="claims-hash">{claims ?? '—'}</Mono>.
          No personal data goes on the ledger: only the account id, your key hash, seq, the dates and this hash.
        </div>
        {problem && <p className="text-xs text-faint" data-testid="verifier-problem">{problem}</p>}
        <Button onClick={() => void encode()} disabled={!!problem || busy === 'sign'} busy={busy === 'encode'}
          title={busy === 'sign' ? 'A wallet prompt is open' : undefined} data-testid="verifier-encode">
          {revoke ? <ShieldOff size={14} /> : <BadgeCheck size={14} />} Encode and review</Button>
      </Card>
      <div className="space-y-6">
        {decoded && review && (
          <Card className="space-y-3 p-5" data-testid="attestation-review">
            <h2 className="text-lg font-semibold">What you sign</h2>
            <Facts rows={[
              ['Kind', decoded.expiresAtMs === 0n ? 'Revocation' : 'Attestation'],
              ['Account', <AccountIds accountId={decoded.account} networkId={networkId} testId="attestation-account" />],
              ['Verifier (your key hash)', decoded.verifier],
              ['seq', decoded.seq.toString()],
              ['Issued', new Date(Number(decoded.issuedAtMs)).toISOString()],
              ['Valid until', decoded.expiresAtMs === 0n ? 'revoked (0)' : new Date(Number(decoded.expiresAtMs))
                .toISOString()],
              ['Claims hash', decoded.claimsHash],
              ['Chain domain', <span>{short(decoded.domainId)} <Badge tone={decoded.domainId === info.domainId ? 'accent'
                : 'rose'}>{decoded.domainId === info.domainId ? 'this chain' : 'another chain'}</Badge></span>],
            ]} data-testid="attestation-facts" />
            <details className="text-xs"><summary className="cursor-pointer">Body bytes</summary>
              <pre className="whitespace-pre-wrap break-all font-mono text-[11px] text-muted">{toHex(review.body)}</pre></details>
            {!signature || signature.bodyHex !== toHex(review.body) ? <Button onClick={() => void sign()} busy={busy === 'sign'} data-testid="verifier-sign">
              <PenLine size={14} /> Sign with key {short(signer?.keyHash ?? '', 6)}</Button>
              : !submitted ? <Button onClick={() => void submit()} busy={busy === 'submit'} data-testid="verifier-submit">
                <Send size={14} /> Check and submit</Button> : null}
          </Card>
        )}
        {submitted && (
          <Card className="space-y-2 p-5 text-sm" data-testid="verifier-submitted"
            data-state={outcome?.state ?? 'unknown'}>
            <div className="font-semibold">{submitted.expiresAtMs === 0n ? 'Revocation' : 'Attestation'} seq
              {' '}{submitted.seq.toString()} for <Mono>{short(submitted.account, 6)}</Mono></div>
            {followed.isError && <p className="text-amber">Cannot read the pair now: {errorMessage(followed.error)}</p>}
            {outcome?.state === 'recorded' && <Badge tone="accent">Recorded as signed: seq {submitted.seq.toString()}</Badge>}
            {outcome?.state === 'superseded' && <Badge tone="amber" title={outcome.text}>{outcome.text}</Badge>}
            {outcome?.state === 'waiting' && <Badge>Submitted; waiting for its block (stored seq
              {' '}{outcome.storedSeq?.toString() ?? 'none'})</Badge>}
          </Card>
        )}
        {error && <ErrorBox data-testid="verifier-error">{error}</ErrorBox>}
      </div>
      {picker && <WalletPicker wallets={wallets} sdkError={walletSdkError} onConnect={(descriptor) => void connect(descriptor)}
        onClose={() => setPicker(false)} />}
    </div>
  );
}
