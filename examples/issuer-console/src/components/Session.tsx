/**
 * A command being signed: exactly what is signed, decoded from the body bytes themselves; who has signed and whether
 * each threshold is met; signing with a CIP-30 wallet; exporting and importing the request and partial signatures;
 * then assembly, submission and the issuer receipt.
 */
import clsx from 'clsx';
import {
  CheckCircle2, CircleDashed, ClipboardCopy, Download, FileUp, PenLine, Send, Trash2, Upload, X
} from 'lucide-react';
import { useRef, useState } from 'react';
import { assembleAndSubmit } from '../flows';
import type { Info, VaultView } from '../lib/api';
import { formatUnits } from '../lib/amounts';
import { countdown, short, vaultLabel } from '../lib/display';
import { errorMessage } from '../lib/errors';
import { fromHex } from '../lib/hex';
import { actionTitle, mOfN, reasonHash, type Authority, type IssuerBody } from '../lib/issuer';
import {
  addSignatures, bodyOf, exportRequest, parseRequest, removeSignature, requestFileName, requestProblem, signersOf,
  thresholdProgress, verifyAll, verifySignature, withSignatures, type Progress, type SigningRequest
} from '../lib/signing';
import { connectWallet, matchingKeys, signBody, type ConnectedWallet, type WalletDescriptor } from '../lib/wallet';
import { useConsole } from '../state';
import { Badge, Button, Card, Copy, ErrorBox, Facts, inputClass, Mono } from '../ui';
import { AccountIds } from './Fields';
import { ReceiptLine } from './Vaults';
import { WalletPicker } from './WalletPicker';

function authorityText(value: Authority) {
  return <span className="flex flex-col gap-0.5"><span>{mOfN(value)}</span>
    {value.keys.map((key) => <Mono key={key} className="block break-all text-[11px]">{key}</Mono>)}</span>;
}

/** Every field of the body, decoded from the bytes the wallets sign. */
export function commandFacts(body: IssuerBody, request: SigningRequest, info: Info, vault: VaultView | undefined,
                             now: number): [string, React.ReactNode][] {
  const networkId = info.intentDomain.addressNetworkId;
  const action = body.action;
  const asset = vault ? vaultLabel(vault) : `vault ${short(body.vaultId)}`;
  const rows: [string, React.ReactNode][] = [
    ['Action', <b data-testid="fact-action">{actionTitle(action)}</b>],
    ['Asset', <span className="flex flex-col"><span>{asset}</span><Mono className="break-all text-[11px]">
      vault {body.vaultId}</Mono></span>],
  ];
  const account = (label: string, id: string, testId: string) =>
    rows.push([label, <AccountIds accountId={id} networkId={networkId} testId={testId} />]);
  const reason = (hash: string) => rows.push(['Reason hash', <span className="flex flex-col gap-0.5">
    <Mono className="break-all text-[11px]" data-testid="fact-reason-hash">{hash}</Mono>
    {request.reasonText !== undefined && reasonHash(request.reasonText) === hash
      && <span className="text-[11px] text-muted">= blake2b-256 of “{request.reasonText}”</span>}
    <span className="text-[11px] text-faint">Only the hash goes on the ledger.</span></span>]);
  switch (action.type) {
    case 'FREEZE_ACCOUNT':
      account('Account to freeze', action.account, 'fact-account');
      reason(action.reasonHash);
      break;
    case 'UNFREEZE_ACCOUNT':
      account('Account to unfreeze', action.account, 'fact-account');
      break;
    case 'FORCED_TRANSFER':
      account('From', action.from, 'fact-from');
      account('To', action.to, 'fact-to');
      rows.push(['Amount', <span data-testid="fact-amount">{vault ? `${formatUnits(action.amount, vault.decimals)} ${asset}`
        : ''} <Mono className="text-[11px]">({action.amount.toString()} base units)</Mono></span>]);
      reason(action.reasonHash);
      break;
    case 'PAUSE_TRANSFERS':
      rows.push(['Transfers', action.paused ? 'pause every transfer and voluntary withdrawal' : 'resume']);
      reason(action.reasonHash);
      break;
    case 'SET_ROLE':
      rows.push(['Role', action.role]);
      rows.push(['New holder', action.holder ? authorityText(action.holder) : 'none: the admin holds it']);
      break;
    case 'ROTATE_ADMIN':
      rows.push(['New admin', authorityText(action.newAdmin)]);
      break;
    case 'SET_KYC_POLICY':
      rows.push(['KYC policy', JSON.stringify(action.policy)]);
      break;
  }
  const expiry = Number(body.notAfterMs);
  rows.push(['Expires', <span data-testid="fact-expiry">{new Date(expiry).toLocaleString()}{' '}
    <Badge tone={expiry > now ? 'default' : 'rose'}>{countdown(expiry, now)}</Badge></span>]);
  rows.push(['Command id', <Mono className="break-all text-[11px]" data-testid="fact-command-id">{body.commandId}</Mono>]);
  rows.push(['Chain', <span>{request.chainId} · domain <Mono className="break-all text-[11px]">{body.domainId}</Mono>{' '}
    <Badge tone={info.domainId === body.domainId ? 'accent' : 'rose'} data-testid="fact-domain">
      {info.domainId === body.domainId ? 'this chain' : 'another chain'}</Badge></span>]);
  return rows;
}

function ProgressView({ progress, request }: { progress: Progress; request: SigningRequest }) {
  return (
    <div className="space-y-3" data-testid="threshold">
      <div className={clsx('flex items-center gap-2 rounded-xl border px-3 py-2 text-sm font-medium',
        progress.met ? 'border-accent/40 bg-accent/10 text-accent-strong' : 'border-line bg-surface-2 text-muted')}
        data-testid="threshold-status" data-met={progress.met}>
        {progress.met ? <CheckCircle2 size={15} /> : <CircleDashed size={15} />}
        {progress.met ? 'Threshold met: ready to submit' : 'Threshold not met yet'}
      </div>
      {progress.paths.map((path, i) => (
        <div key={path.label} className="space-y-2 rounded-xl border border-line/70 p-3" data-testid={`path-${i}`}>
          <div className="text-xs font-semibold text-muted">{i > 0 ? 'or ' : ''}{path.label}
            {path.authorities.length > 1 && ': every authority below'}</div>
          {path.authorities.map((entry) => (
            <div key={entry.label} className="space-y-1">
              <div className="flex items-center justify-between gap-2 text-sm">
                <span>{entry.label}</span>
                <Badge tone={entry.met ? 'accent' : 'default'} data-testid="authority-count">
                  {entry.signed.length} of {entry.authority.threshold} needed</Badge>
              </div>
              <ul className="space-y-0.5">
                {entry.authority.keys.map((key) => {
                  const signature = request.signatures.find((item) => item.keyHash === key);
                  return (
                    <li key={key} className="flex items-center gap-1.5 text-[11px]" data-testid={`key-${key}`}
                      data-signed={!!signature}>
                      {signature ? <CheckCircle2 size={12} className="text-accent" /> : <CircleDashed size={12}
                        className="text-faint" />}
                      <Mono className="break-all text-[11px]">{key}</Mono>
                      {signature?.label && <span className="text-faint">· {signature.label}</span>}
                    </li>
                  );
                })}
              </ul>
            </div>
          ))}
        </div>
      ))}
      {progress.irrelevant.length > 0 && (
        <p className="text-xs text-amber">{progress.irrelevant.length} signature(s) from keys that count for no
          authority of this action; they are not submitted.</p>
      )}
    </div>
  );
}

function download(name: string, text: string) {
  const url = URL.createObjectURL(new Blob([text], { type: 'application/json' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1_000);
}

/** Reads a request from a file or pasted text: opens it, or merges its signatures into the session. */
export function ImportRequest({ mode }: { mode: 'open' | 'merge' }) {
  const { session, setSession, info } = useConsole();
  const [text, setText] = useState('');
  const [message, setMessage] = useState<{ tone: 'ok' | 'error'; text: string } | null>(null);
  const file = useRef<HTMLInputElement>(null);
  const take = async (raw: string) => {
    setMessage(null);
    try {
      if (!info) throw new Error('the chain is not loaded yet');
      const incoming = parseRequest(raw);
      // V2: judged from the body bytes and the node's info, never from the request's own fields.
      const problem = requestProblem(incoming, { chainId: info.chainId, domainId: info.domainId,
        addressNetworkId: info.intentDomain.addressNetworkId });
      if (problem) throw new Error(`${problem}; refusing it`);
      const network = info.intentDomain.addressNetworkId;
      if (mode === 'open' || !session) {
        const opened = await addSignatures({ ...incoming, signatures: [] }, incoming.signatures, network);
        setSession(opened.request);
        setMessage({ tone: opened.rejected.length ? 'error' : 'ok', text: `Opened, with ${opened.added.length} valid `
          + `signature(s)${opened.rejected.length ? `; refused ${opened.rejected.length}: ${opened.rejected[0].reason}` : ''}.` });
      } else {
        if (incoming.bodyHex !== session.bodyHex) {
          throw new Error('this request is for another command (its body bytes differ); open it instead of merging');
        }
        const { verified, rejected } = await verifyAll(session, incoming.signatures, network);
        // V5: merged into the latest session, so a signature collected meanwhile is kept.
        setSession((latest) => (latest ? withSignatures(latest, incoming.bodyHex, verified).request : latest));
        // The counts as of this render's session; the update above merges into whichever session is latest.
        const result = withSignatures(session, incoming.bodyHex, verified);
        setMessage({ tone: rejected.length ? 'error' : 'ok', text: `Added ${result.added.length} signature(s)`
          + (result.duplicates.length ? `, ${result.duplicates.length} already here` : '')
          + (rejected.length ? `; refused ${rejected.length}: ${rejected[0].reason}` : '') + '.' });
      }
      setText('');
    } catch (error) {
      setMessage({ tone: 'error', text: errorMessage(error) });
    }
  };
  return (
    <div className="space-y-2" data-testid={`import-${mode}`}>
      <textarea className={clsx(inputClass, 'min-h-[72px] font-mono text-[11px]')} value={text}
        onChange={(event) => setText(event.target.value)} spellCheck={false} data-testid="import-text"
        placeholder={mode === 'open' ? 'Paste a signing request someone sent you' : 'Paste a co-signer\'s copy (their partial signatures)'} />
      <div className="flex flex-wrap gap-2">
        <Button variant="ghost" disabled={!text.trim()} onClick={() => void take(text)} data-testid="import-go">
          <Upload size={14} /> {mode === 'open' ? 'Open request' : 'Add signatures'}</Button>
        <Button variant="subtle" onClick={() => file.current?.click()}><FileUp size={14} /> From a file</Button>
        <input ref={file} type="file" accept="application/json,.json" className="hidden" data-testid="import-file"
          onChange={(event) => {
            const chosen = event.target.files?.[0];
            event.target.value = '';
            if (chosen) void chosen.text().then(take);
          }} />
      </div>
      {message && <p className={clsx('text-xs', message.tone === 'ok' ? 'text-accent-strong' : 'text-rose')}
        data-testid="import-result">{message.text}</p>}
    </div>
  );
}

export function SigningSession({ request }: { request: SigningRequest }) {
  const { info, api, setSession, wallets, rescanWallets, walletSdkError, remember, now } = useConsole();
  const [picker, setPicker] = useState(false);
  const [wallet, setWallet] = useState<ConnectedWallet | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [includeReason, setIncludeReason] = useState(true);
  const [submitted, setSubmitted] = useState<{ messageId?: string } | null>(null);
  if (!info || !api) return null;
  const body = bodyOf(request);
  const vault = info.vaults.find((entry) => entry.vaultId === body.vaultId);
  const controls = vault?.controls;
  const expired = now > request.notAfterMs;
  // V3: only verified signatures count.
  const progress = controls ? thresholdProgress(body.action, controls, signersOf(request)) : null;
  const mine = wallet && progress ? matchingKeys(wallet, progress.keys) : [];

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
    setWallet(await connectWallet(descriptor, info.intentDomain.addressNetworkId));
  });
  const sign = (keyHash: string) => run(`sign-${keyHash}`, async () => {
    const signer = mine.find((entry) => entry.keyHash === keyHash)!;
    const result = await signBody(wallet!, signer, fromHex(request.bodyHex));
    const entry = await verifySignature(request, { keyHash, coseSign1Hex: result.signature, coseKeyHex: result.key },
      info.intentDomain.addressNetworkId);
    // V5: merge into the latest session (an import may have landed during the wallet prompt), same body only.
    setSession((latest) => (latest ? withSignatures(latest, request.bodyHex, [{ ...entry, label: wallet!.name }]).request
      : latest));
  });
  const submit = () => run('submit', async () => {
    const result = await assembleAndSubmit(api, request, progress!);
    remember({ vaultId: request.vaultId, commandId: request.commandId, title: actionTitle(body.action),
      notAfterMs: request.notAfterMs, submittedAtMs: Date.now() });
    setSubmitted({ messageId: result.messageId });
  });

  return (
    <div className="grid gap-6 lg:grid-cols-[minmax(0,1.2fr)_minmax(0,1fr)]" data-testid="session">
      <div className="space-y-6">
        <Card className="space-y-3 p-5">
          <div className="flex items-start justify-between gap-3">
            <div>
              <h2 className="text-lg font-semibold">What is signed</h2>
              <p className="text-xs text-muted">Decoded from the exact bytes every signer's wallet signs.</p>
            </div>
            <Button variant="subtle" onClick={() => setSession(null)} data-testid="session-discard"><X size={14} /> Close</Button>
          </div>
          <Facts rows={commandFacts(body, request, info, vault, now)} data-testid="command-facts" />
          <details className="rounded-xl border border-line/70 bg-surface-2 text-xs">
            <summary className="cursor-pointer px-3 py-2 font-medium">Body bytes ({request.bodyHex.length / 2})</summary>
            <div className="flex items-start gap-1 border-t border-line/70 px-3 py-2">
              <pre className="min-w-0 flex-1 whitespace-pre-wrap break-all font-mono text-[11px] text-muted"
                data-testid="body-hex">{request.bodyHex}</pre>
              <Copy value={request.bodyHex} label="Copy body hex" />
            </div>
          </details>
          {expired && <ErrorBox data-testid="session-expired">This command has expired: its signatures can no longer be
            used. Compose it again.</ErrorBox>}
        </Card>
        {submitted ? (
          <Card className="space-y-3 p-5" data-testid="submitted">
            <h2 className="flex items-center gap-2 text-lg font-semibold"><Send size={17} className="text-accent" />
              Submitted</h2>
            {submitted.messageId && <p className="text-xs text-muted">Message <Mono>{short(submitted.messageId)}</Mono> on
              asset-payments.issuer. The ledger authenticates it again at block time and writes a receipt.</p>}
            <ul><ReceiptLine vaultId={request.vaultId} commandId={request.commandId} notAfterMs={request.notAfterMs}
              title={actionTitle(body.action)} /></ul>
          </Card>
        ) : (
          <Card className="space-y-3 p-5">
            <h2 className="text-lg font-semibold">Submit</h2>
            <p className="text-xs text-muted">The node assembles the same signatures and pre-checks them as the ledger will;
              the console submits only if its assembly equals the node's.</p>
            <Button onClick={() => void submit()} busy={busy === 'submit'} disabled={!progress?.met || expired}
              data-testid="submit"><Send size={14} /> Assemble and submit</Button>
          </Card>
        )}
        {error && <ErrorBox data-testid="session-error">{error}</ErrorBox>}
      </div>
      <div className="space-y-6">
        <Card className="space-y-3 p-5">
          <h2 className="text-lg font-semibold">Signatures</h2>
          {!controls && <ErrorBox>This chain does not show controls for the command's vault.</ErrorBox>}
          {progress && <ProgressView progress={progress} request={request} />}
          {request.signatures.length > 0 && (
            <ul className="space-y-1" data-testid="collected">
              {request.signatures.map((entry) => (
                <li key={entry.keyHash} className="flex items-center gap-2 text-[11px]">
                  <Badge tone={entry.verified === true ? 'accent' : 'rose'}>{entry.verified === true ? 'verified here'
                    : 'not verified: not counted'}</Badge>
                  <Mono>{short(entry.keyHash, 10)}</Mono>
                  <button type="button" className="ml-auto text-faint hover:text-rose" title="Remove" aria-label="Remove signature"
                    onClick={() => setSession(removeSignature(request, entry.keyHash))}><Trash2 size={13} /></button>
                </li>
              ))}
            </ul>
          )}
        </Card>
        <Card className="space-y-3 p-5" data-testid="sign-panel">
          <h3 className="flex items-center gap-2 font-semibold"><PenLine size={16} className="text-accent" /> Sign with your
            wallet</h3>
          <p className="text-xs text-muted">Your wallet signs the body bytes with CIP-30 signData. Your key never leaves
            the wallet; the console sends no key anywhere.</p>
          {!wallet && <Button variant="ghost" onClick={() => { rescanWallets(); setPicker(true); }} disabled={expired}
            busy={busy === 'connect'} data-testid="connect-wallet">Connect a wallet</Button>}
          {wallet && (
            <div className="space-y-2">
              <div className="text-xs text-muted" data-testid="wallet-connected">{wallet.name}: {mine.length} of its keys
                count for this command.</div>
              {mine.length === 0 && <p className="text-xs text-rose" data-testid="wallet-no-keys">None of this wallet's
                keys ({wallet.keys.map((key) => short(key.keyHash, 6)).join(', ') || 'none reported'}) belongs to an
                authority of this action.</p>}
              {mine.map((entry) => {
                const done = request.signatures.some((item) => item.keyHash === entry.keyHash);
                return (
                  <Button key={entry.keyHash} variant={done ? 'subtle' : 'primary'} disabled={done || expired}
                    busy={busy === `sign-${entry.keyHash}`} onClick={() => void sign(entry.keyHash)}
                    data-testid={`sign-${entry.keyHash}`}>
                    {done ? <CheckCircle2 size={14} /> : <PenLine size={14} />} {done ? 'Signed' : 'Sign'} with key{' '}
                    {short(entry.keyHash, 6)}</Button>
                );
              })}
              <Button variant="subtle" onClick={() => setWallet(null)}>Use another wallet</Button>
            </div>
          )}
        </Card>
        <Card className="space-y-3 p-5" data-testid="share-panel">
          <h3 className="font-semibold">Collect from other signers</h3>
          <p className="text-xs text-muted">Send the request to each co-signer (file or text). They open it in their own
            console, sign with their wallet and send it back; add their copy here. It holds the body and signatures only,
            no secret.</p>
          <label className="flex items-center gap-2 text-xs text-muted">
            <input type="checkbox" checked={includeReason} onChange={(event) => setIncludeReason(event.target.checked)}
              className="h-4 w-4 accent-[var(--color-accent)]" disabled={request.reasonText === undefined} />
            Include the reason text{request.reasonText === undefined ? ' (not shared when composed)' : ''}
          </label>
          <div className="flex flex-wrap gap-2">
            <Button variant="ghost" onClick={() => download(requestFileName(request), exportRequest(request, includeReason))}
              data-testid="export-file"><Download size={14} /> Download .json</Button>
            <Button variant="ghost" onClick={() => void navigator.clipboard?.writeText(exportRequest(request, includeReason))}
              data-testid="export-copy"><ClipboardCopy size={14} /> Copy as text</Button>
          </div>
          <textarea readOnly className={clsx(inputClass, 'min-h-[72px] font-mono text-[10px]')}
            value={exportRequest(request, includeReason)} data-testid="export-text" />
          <ImportRequest mode="merge" />
        </Card>
      </div>
      {picker && <WalletPicker wallets={wallets} sdkError={walletSdkError} onConnect={(descriptor) => void connect(descriptor)}
        onClose={() => setPicker(false)} />}
    </div>
  );
}
