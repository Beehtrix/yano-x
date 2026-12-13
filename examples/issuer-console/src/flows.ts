/**
 * The console's actions, independent of the UI: compose a command (encode it here, cross-check the node's encoder,
 * refuse what the ledger would refuse for certain), and assemble and submit a fully signed one (assemble it here,
 * cross-check the node's assembly and pre-check, submit through the host's SUBMIT route). Signing is in wallet.ts and
 * collection in signing.ts.
 */
import type { AccountControlsView, AccountView, Info, IssuerApi, VaultView } from './lib/api';
import { fromHex, toHex } from './lib/hex';
import { decodeAttestationBody, encodeAttestation, encodeAttestationBody, KYC_TOPIC, type Attestation }
  from './lib/kyc';
import { checkSignature } from './lib/cose';
import { parseRecipient, recipientAccountId } from './lib/ids';
import {
  ACTION_POWER, actionJson, encodeBody, encodeCommand, ISSUER_TOPIC, newCommandId, ROLE_POWER, type IssuerAction
} from './lib/issuer';
import { newRequest, signaturesToSubmit, type Progress, type SigningRequest } from './lib/signing';

const MIN_FORCED_TRANSFER_THRESHOLD = 2;
const MAX_U64 = (1n << 64n) - 1n;

/** The chain's TTL bound for issuer commands: its own (ADR-066 r14) when the node reports it, else the intents'. */
export function issuerTtlMs(info: Pick<Info, 'maxIntentTtlMs' | 'issuerMaxTtlMs'>): number {
  return info.issuerMaxTtlMs ?? info.maxIntentTtlMs;
}

/**
 * The validity a command may ask for, from the configured TTL: the longest is the TTL less a margin for clock skew
 * between this browser, the node and the block time (a tenth, at most 30 s); the shortest a minute, or the longest
 * when the TTL is shorter; the default an hour, or the longest.
 */
export function validityBounds(info: Pick<Info, 'maxIntentTtlMs' | 'issuerMaxTtlMs'>):
  { minMs: number; maxMs: number; defaultMs: number } {
  const ttl = issuerTtlMs(info);
  const maxMs = Math.max(1, ttl - Math.min(30_000, Math.floor(ttl / 10)));
  return { minMs: Math.min(60_000, maxMs), maxMs, defaultMs: Math.min(maxMs, 3_600_000) };
}

/**
 * What the ledger would certainly refuse, before anyone signs: a vault without controls, exit mode, a power that is
 * not set (ISSUER_POWER_ABSENT), and an authority below two signatures while forced transfers are enabled
 * (THRESHOLD_TOO_LOW). Null when none applies.
 */
export function composeProblem(info: Info, vault: VaultView, action: IssuerAction): string | null {
  const controls = vault.controls;
  if (!controls) return 'This vault declares no issuer controls (NO_CONTROLS).';
  if (info.exitMode?.frozen) return 'The ledger is in exit mode: no issuer command applies any more (EXIT_MODE).';
  const powers = controls.powers;
  const needed = action.type === 'SET_ROLE' ? ROLE_POWER[action.role] : ACTION_POWER[action.type];
  if (action.type === 'ROTATE_ADMIN' ? powers.length === 0 : needed !== null && !powers.includes(needed)) {
    return `The asset's ${needed ?? 'issuer'} power is not set (declared at genesis, or removed by the members): the `
      + 'ledger would refuse this command (ISSUER_POWER_ABSENT).';
  }
  if (powers.includes('FORCED_TRANSFER')) {
    if (action.type === 'ROTATE_ADMIN' && action.newAdmin.threshold < MIN_FORCED_TRANSFER_THRESHOLD) {
      return 'With forced transfers enabled, the new admin needs a threshold of at least 2 (THRESHOLD_TOO_LOW).';
    }
    if (action.type === 'SET_ROLE' && action.role === 'FORCED_TRANSFER' && action.holder
      && action.holder.threshold < MIN_FORCED_TRANSFER_THRESHOLD) {
      return 'A forced-transfer authority needs a threshold of at least 2 (THRESHOLD_TOO_LOW).';
    }
  }
  if (action.type === 'FORCED_TRANSFER' && action.from === action.to) {
    return 'The source and destination are the same account (SELF_TRANSFER).';
  }
  if (action.type === 'FORCED_TRANSFER' && action.amount === 0n) return 'The amount must be positive (BAD_AMOUNT).';
  if (action.type === 'SET_KYC_POLICY' && new Set(action.policy.verifiers).size !== action.policy.verifiers.length) {
    return 'A verifier appears once in a KYC policy.';
  }
  return null;
}

export interface ComposeInput {
  vault: VaultView;
  action: IssuerAction;
  validityMs: number;
  /** The reason text whose hash the action carries; put in the signing request only when {@code shareReason}. */
  reasonText?: string;
  shareReason?: boolean;
}

/**
 * Encodes the command here with a fresh command id and an expiry within the chain's TTL, has the node encode the same
 * JSON, and refuses to go on if the bytes differ. Returns a signing request with no signatures yet.
 */
export async function compose(api: Pick<IssuerApi, 'encode'>, info: Info, input: ComposeInput,
                              now = Date.now()): Promise<SigningRequest> {
  if (!info.domainId) throw new Error('the node does not report the chain\'s domain id, so no command can be bound to it');
  const problem = composeProblem(info, input.vault, input.action);
  if (problem) throw new Error(problem);
  const bounds = validityBounds(info);
  if (!Number.isFinite(input.validityMs) || input.validityMs < bounds.minMs || input.validityMs > bounds.maxMs) {
    throw new Error(`the validity is ${formatDuration(bounds.minMs)} to ${formatDuration(bounds.maxMs)} (the chain's `
      + 'TTL bound for issuer commands)');
  }
  const commandId = newCommandId();
  const notAfterMs = now + Math.floor(input.validityMs);
  const bytes = encodeBody({ domainId: info.domainId, vaultId: input.vault.vaultId, action: input.action, commandId,
    notAfterMs: BigInt(notAfterMs) });
  const remote = await api.encode({ vaultId: input.vault.vaultId, commandId, notAfterMs: String(notAfterMs),
    action: actionJson(input.action) });
  if (remote.bodyHex !== toHex(bytes) || remote.commandId !== commandId) {
    throw new Error('the node encodes this command differently from this console; refusing to sign');
  }
  return newRequest(info.chainId, info.intentDomain.addressNetworkId, toHex(bytes),
    input.shareReason ? input.reasonText : undefined);
}

export interface Submitted {
  messageId?: string;
  messageHex: string;
}

/**
 * Assembles the message here from the signatures that count, has the node assemble and pre-check the same
 * signatures (signature over the body, threshold of the current authority, expiry, replay), refuses if the two
 * differ, and submits it on asset-payments.issuer.
 */
export async function assembleAndSubmit(api: Pick<IssuerApi, 'assemble' | 'submit'>, request: SigningRequest,
                                        progress: Progress, now = Date.now()): Promise<Submitted> {
  if (!progress.met) throw new Error('the signatures do not meet the threshold yet');
  if (now > request.notAfterMs) throw new Error('the command has expired; compose it again');
  const signatures = signaturesToSubmit(request, progress);
  const local = encodeCommand(fromHex(request.bodyHex), signatures);
  const assembled = await api.assemble({ bodyHex: request.bodyHex,
    signatures: signatures.map(({ coseSign1Hex, coseKeyHex }) => ({ coseSign1Hex, coseKeyHex })) });
  if (assembled.topic !== ISSUER_TOPIC || assembled.bodyHex !== toHex(local)
    || assembled.commandId !== request.commandId) {
    throw new Error('the node assembled a different message than the signed command; refusing to submit');
  }
  const submitted = await api.submit(ISSUER_TOPIC, assembled.bodyHex);
  return { messageId: submitted.messageId, messageHex: assembled.bodyHex };
}

// ------------------------------------------------------------------ accounts

export interface ResolvedAccount {
  accountId: string;
  /** The address as typed, when the input was an address. */
  address?: string;
}

/** An account typed as an account id (bech32 or hex) or as an address, whose key's credential names the account. */
export function resolveAccount(text: string, networkId: number): ResolvedAccount {
  const parsed = parseRecipient(text, networkId);
  return { accountId: recipientAccountId(parsed), ...(parsed.kind === 'address' ? { address: parsed.address } : {}) };
}

export function formatDuration(ms: number): string {
  if (ms >= 3_600_000 && ms % 3_600_000 === 0) return `${ms / 3_600_000} h`;
  if (ms >= 60_000) return `${Math.floor(ms / 60_000)} min${ms % 60_000 ? ` ${Math.floor((ms % 60_000) / 1_000)} s` : ''}`;
  return `${Math.floor(ms / 1_000)} s`;
}

/** An account's state for one asset, known only once both its account and controls reads succeeded. */
export interface AccountStatus {
  registered: boolean;
  available: string;
  held: boolean;
  frozen: boolean;
  /** With KYC set: whether the account holds a valid attestation (null: no KYC policy on the asset). */
  kycVerified: boolean | null;
}

/** Null until both reads are in (the console then never derives a refusal from a missing read). */
export function accountStatus(vaultId: string, account: AccountView | undefined,
                              controls: AccountControlsView | undefined): AccountStatus | null {
  if (!account || !controls) return null;
  const asset = controls.assets.find((entry) => entry.vaultId === vaultId);
  return { registered: account.registered,
    available: account.balances.find((entry) => entry.vaultId === vaultId)?.available ?? '0',
    held: controls.held, frozen: !!asset?.frozen, kycVerified: asset?.kycVerified ?? null };
}

/**
 * What the ledger would refuse a forced transfer with, from what the node reports now, in its order
 * (AssetControls.forcedTransfer): accounts registered, the source's available balance, the destination's hold,
 * freeze and KYC (D5 condition 4), then the destination's balance overflow.
 */
export function forcedTransferProblem(amount: bigint, from: AccountStatus, to: AccountStatus): string | null {
  if (!from.registered) return 'UNKNOWN_ACCOUNT';
  if (!to.registered) return 'UNKNOWN_RECIPIENT';
  if (amount <= 0n) return 'BAD_AMOUNT';
  if (BigInt(from.available) < amount) return 'INSUFFICIENT_BALANCE';
  if (to.held) return 'RECIPIENT_HELD';
  if (to.frozen) return 'RECIPIENT_FROZEN';
  if (to.kycVerified === false) return 'RECIPIENT_KYC_REQUIRED';
  if (BigInt(to.available) + amount > MAX_U64) return 'BALANCE_OVERFLOW';
  return null;
}

// ------------------------------------------------------------------ KYC attestations (ADR-066 D6a)

/** Encodes an attestation here, has the node encode the same JSON, and refuses to go on if the bytes differ. */
export async function composeAttestation(api: Pick<IssuerApi, 'encodeAttestation'>, body: Attestation):
  Promise<Uint8Array> {
  const bytes = encodeAttestationBody(body);
  const remote = await api.encodeAttestation({ account: body.account, verifier: body.verifier,
    seq: body.seq.toString(), issuedAtMs: body.issuedAtMs.toString(), expiresAtMs: body.expiresAtMs.toString(),
    claimsHash: body.claimsHash });
  if (remote.bodyHex !== toHex(bytes)) {
    throw new Error('the node encodes this attestation differently from this console; refusing to sign');
  }
  return bytes;
}

/**
 * Checks the verifier's signature here (the payload is the body, the key is the body's verifier, the address is on
 * the chain's network), assembles the message here, has the node assemble and pre-check it (known verifier,
 * registered account, a greater seq), refuses if the two differ, and submits it on asset-payments.kyc.
 */
export async function submitAttestation(api: Pick<IssuerApi, 'assembleAttestation' | 'submit'>, bodyBytes: Uint8Array,
                                        signature: { coseSign1Hex: string; coseKeyHex: string },
                                        addressNetworkId: number): Promise<Submitted> {
  const body = decodeAttestationBody(bodyBytes);
  const check = await checkSignature(signature.coseSign1Hex, signature.coseKeyHex, bodyBytes, addressNetworkId);
  if (check.keyHash !== body.verifier) throw new Error('the attestation is not signed by its verifier\'s key');
  const local = encodeAttestation(bodyBytes, fromHex(signature.coseSign1Hex), fromHex(signature.coseKeyHex));
  const assembled = await api.assembleAttestation({ bodyHex: toHex(bodyBytes), ...signature });
  if (assembled.topic !== KYC_TOPIC || assembled.bodyHex !== toHex(local)) {
    throw new Error('the node assembled a different message than the signed attestation; refusing to submit');
  }
  const submitted = await api.submit(KYC_TOPIC, assembled.bodyHex);
  return { messageId: submitted.messageId, messageHex: assembled.bodyHex };
}
