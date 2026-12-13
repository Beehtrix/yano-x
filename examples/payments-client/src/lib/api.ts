/**
 * The payments domain API (/api/v1/plugins/org.yanoproject.x.asset-payments/chains/{chain}/payments/...) and the
 * host routes the client also needs: the ordinary message SUBMIT route, the native state proof route, and the public
 * read routes the explorer uses (tip, blocks, messages and the SSE stream), whose responses are checked in chain.ts.
 */
import { parseBlock, parseBlockPage, parseMessage, parseTip, type Block, type BlockPage, type ChainMessage,
  type Tip } from './chain';
import type { OutcomeProofView } from './outcomes';
import { proofPath, type Fact, type NativeProof } from './proof';
import type { Guidance } from './recovery';

export const BUNDLE = 'org.yanoproject.x.asset-payments';

export interface Committed {
  height: number;
  stateRoot: string;
}

export interface ProofRef {
  keyHex: string;
  valueHex: string | null;
  height: number;
  proofPath: string;
}

export interface AssetView {
  policyId: string;
  assetName: string;
  unit: string;
  ada: boolean;
}

/** ADR-065 D13: where a registry entry came from. Display data; never identity or arithmetic. */
export interface Listing {
  source: 'GENESIS' | 'GOVERNED';
  height: number;
}

export interface VaultView {
  vaultId: string;
  asset: AssetView;
  ticker: string;
  decimals: number;
  status: string;
  address: string;
  depositsEnabled: boolean;
  transfersEnabled: boolean;
  /** A display-only trust label (e.g. an issuer attestation), when a registry carries one. */
  trustLabel?: string;
  /** The registry's trust labels; ISSUER_CONTROLLED marks a CIP-113 asset (ADR-061 D14). */
  trustLabels?: string[];
  /** The registry entry's proof; absent, with the address, while a gateway vault is not ready (ADR-072 D6). */
  proof?: ProofRef;
  /** ADR-065: a dedicated vault, or a lane of the open vault. Absent on an older node (a dedicated vault). */
  kind?: 'DEDICATED' | 'LANE';
  listing?: Listing;
  /** A lane: whether its recorded top-ups reach the open vault's continuation floor (D6 gate 1). */
  funded?: boolean;
  floor?: { recordedLovelace: string; requiredLovelace: string; proof: ProofRef };
  /** A lane: whether it credits deposits now (every D6 gate holds). */
  creditable?: boolean;
  /** A lane: the ledger's codes for each unmet credit gate (DEPOSITS_PAUSED, LANE_NOT_FUNDED, ...). */
  creditBlockedBy?: string[];
  /** ADR-066 D9: a controlled asset's current issuer controls (info only; absent for an asset without controls). */
  controls?: ControlsView;
  /** ADR-072 D6: a gateway vault's readiness; absent for a vault the gateway does not gate. */
  ready?: boolean;
  /** ADR-072 D6: the readiness facts still unmet, while not ready. */
  unmet?: string[];
}

/** ADR-072 D8: the gateway section of payments/info. */
export interface GatewayView {
  /** Every gateway vault is ready (D6). */
  ready: boolean;
  /** The unmet readiness facts, by vault id. */
  unmet: Record<string, string[]>;
  /** This node offers deposits into ready vaults: its reference scripts are verified (node-local rule, I73). */
  depositsOffered: boolean;
  /** Why this node does not offer deposits, when it does not. */
  depositsNotOffered?: string;
  /** The settlement roles this node's executor runs; null when none runs. */
  roles: { owner?: boolean; exitRelayer?: boolean } | null;
  /** This node's deployment manifest (yano-x-exit-manifest/v1): its digest and the route that serves it. */
  manifest: { digest: string; path: string } | null;
}

// ------------------------------------------------------------------ ADR-066 asset controls

/** An M-of-N set of key hashes (ADR-066 D2): {@code threshold} of the {@code keys} must sign. */
export interface AuthorityView {
  threshold: number;
  keys: string[];
  /** e.g. "2-of-3". */
  mOfN: string;
}

/** One role: whether its power is still set, and its holder (null: only the admin holds it). */
export interface RoleView {
  enabled: boolean;
  holder: AuthorityView | null;
  heldByAdmin: boolean;
}

export type RoleName = 'freezer' | 'forcedTransfer' | 'pauser' | 'kycManager';

/** The issuer command that set a freeze or a pause, and its reason hash. */
export interface IssuerFlagView {
  reasonHash: string;
  commandId: string;
  height: number;
}

/** A vault's current controls (ap/controls/<vault>) and issuer pause (ap/issuer-pause/<vault>). */
export interface ControlsView {
  powers: string[];
  admin: AuthorityView;
  roles: Record<RoleName, RoleView>;
  kycPolicy: { requireSender: boolean; requireReceiver: boolean; verifiers: string[] } | null;
  /** The labels of the powers still set: ISSUER_CAN_FREEZE_ACCOUNTS, ISSUER_CAN_FORCE_TRANSFERS, ... */
  trustLabels: string[];
  issuerPaused: boolean;
  issuerPause: IssuerFlagView | null;
  issuerTopic: string;
  proof: ProofRef;
  pauseProof: ProofRef;
  /** The ledger's KYC flags now, and the L1 substandard's own KYC checks (NONE, or UNKNOWN), shown apart. */
  kyc?: { ledgerRequireSender: boolean; ledgerRequireReceiver: boolean; l1Kyc: string };
}

/** payments/vaults/{vault}/controls: the declared (genesis) and the current controls. */
export interface VaultControlsView {
  chainId: string;
  committed: Committed;
  declared: Omit<ControlsView, 'issuerPaused' | 'issuerPause' | 'issuerTopic' | 'proof' | 'pauseProof'> | null;
  controls: ControlsView | null;
}

/** One controlled asset in an account's controls view: frozen for it, paused by its issuer. */
export interface AssetControlStatus {
  vaultId: string;
  asset: AssetView;
  ticker: string;
  decimals: number;
  status: string;
  trustLabels?: string[];
  frozen: boolean;
  freeze: IssuerFlagView | null;
  issuerPaused: boolean;
  /** Whether the asset's transfers are enabled at all: the members' status and the issuer pause (K5). */
  transfersEnabled?: boolean;
  /** With KYC set: whether the account holds a valid attestation (null: no KYC policy, or not judgeable now). */
  kycVerified?: boolean | null;
  /** Null when KYC decides it and the node cannot judge it (no committed block time): unknown, never false. */
  canSend: boolean | null;
  canReceive: boolean | null;
  freezeProof: ProofRef;
}

/** payments/accounts/{account}/controls: the members' hold (every asset) and each controlled asset's flags. */
export interface AccountControlsView {
  chainId: string;
  accountId: string;
  committed: Committed;
  held: boolean;
  hold: { reasonHash: string; decisionSequence: number; height: number } | null;
  holdProof: ProofRef;
  assets: AssetControlStatus[];
}

/** ADR-066 D6a: one trusted verifier's latest attestation of the account (absent fields: none stored). */
export interface KycAttestationView {
  verifier: string;
  seq?: number;
  issuedAtMs?: number;
  /** 0 is a revocation. */
  expiresAtMs?: number;
  revoked?: boolean;
  /** Null when no committed block time is available to judge it. */
  validNow?: boolean | null;
  claimsHash?: string;
  proof: ProofRef;
}

export interface AccountKycAsset {
  vaultId: string;
  asset: AssetView;
  ticker: string;
  decimals: number;
  kycEnabled: boolean;
  requireSender: boolean;
  requireReceiver: boolean;
  /** Null: the node could not judge expiry at the committed block time (unknown, not unverified). */
  verified: boolean | null;
  canSendByKyc: boolean | null;
  canReceiveByKyc: boolean | null;
  /** The L1 substandard's own KYC checks, separate from the ledger's policy. */
  l1Kyc?: string;
  attestations: KycAttestationView[];
}

/** payments/accounts/{account}/kyc: the account's KYC per controlled asset. */
export interface AccountKycView {
  accountId: string;
  committed: Committed;
  /** Validity is judged at the committed block's time (null: unavailable, so the answers are unknown). */
  checkedAtMs?: number;
  checkedAtBlockTimeMs?: number | null;
  checkedAtHeight?: number;
  assets: AccountKycAsset[];
}

/** One applied forced transfer (ForcedTransferRecordV1). */
export interface ForcedTransferView {
  sequence: number;
  vaultId: string;
  asset?: AssetView;
  commandId: string;
  from: string;
  to: string;
  amount: string;
  reasonHash: string;
  height: number;
  proof: ProofRef;
}

export interface ForcedTransfersPage {
  committed: Committed;
  forcedTransfers: ForcedTransferView[];
  /** Set by {@link scanForcedTransfers}: whether the scan reached the first record (nothing older is unread). */
  complete?: boolean;
  /** The {@code before} of the next (older) page; 0 once the first record was scanned. */
  nextBefore: number;
  scanned: number;
}

/** payments/issuer-receipts/{vault}/{command}: written for every authenticated, unused issuer command. */
export interface IssuerReceiptView {
  vaultId: string;
  commandId: string;
  committed: Committed;
  found: boolean;
  proof: ProofRef;
  receipt?: { action: number; reasonHash?: string | null; outcome: 'ACCEPTED' | 'REJECTED'; reason: string;
    reasonText?: string | null; height: number };
}

/** ADR-065 D13: the open vault, which holds every listed lane's token and any unlisted token. */
export interface OpenVaultView {
  openVaultId: string;
  address: string;
  scriptHash: string;
  backend: string;
  maxLanes: number;
  /** Lovelace: a lane is funded once its recorded top-ups reach it. */
  continuationFloor: string;
  /** Lanes listed at genesis; every other lane was listed by governance. */
  genesisLanes: string[];
  laneCount: number;
  /** Every lane under maxLanes is taken: no further token can be listed. */
  lanesFull?: boolean;
  lanesProof: ProofRef;
  gate: { bootstrapped: boolean; anchored: boolean; anchorBootstrapHeight: number; proof: ProofRef;
    shardBootstrapTx: string | null; anchorBootstrapTx: string | null; anchorAdvanceTx: string | null };
}

/** ADR-065 D16: the ledger's recorded exit-mode freeze. */
export interface ExitModeView {
  frozen: boolean;
  txId?: string;
  frozenHeight?: number;
  height?: number;
  proof: ProofRef;
}

/** Whether the owner's CLAIM_DEPOSIT or RELEASE_DEPOSIT would apply now, with the ledger's refusal codes. */
export interface ActionState {
  possible: boolean;
  blockedBy: string[];
}

export interface DepositRecordView {
  status: string;
  slot?: number;
  reason: string;
  shape?: string;
  beneficiary?: string;
  height?: number;
  registeredQuantity?: string;
  lovelace?: string;
  creditedAmount: string;
  creditedLovelace?: string;
  vaultId?: string;
  txId?: string;
  outputIndex?: number;
}

/** One entry of the account's held index (ap/held/<AccountId>, ADR-065 D7). */
export interface HeldDeposit {
  depositId: string;
  laneId: string;
  asset: AssetView;
  listed: boolean;
  lane: (Omit<VaultView, 'address' | 'depositsEnabled' | 'transfersEnabled' | 'proof'>) | null;
  deposit: DepositRecordView | null;
  proof: ProofRef;
  claim?: ActionState;
  release?: ActionState;
  /** The node's recovery guidance for this record (DepositRecovery), at the point the verdicts hold at. */
  recovery?: Guidance;
  /** For a record read by outpoint: the scope it was read under, and the point the verdicts hold at. */
  scopeKind?: DepositScopeKind;
  committed?: Committed;
}

export type DepositScopeKind = 'DEDICATED' | 'LANE' | 'OPEN_VAULT' | 'UNLISTED_LANE';

export interface HeldIndex {
  /** The committed point the index, its records and verdicts were read at (one snapshot). */
  committed?: Committed;
  entries: HeldDeposit[];
  count: number;
  max: number;
  full: boolean;
  proof: ProofRef;
}

/** The deposit route: one record by outpoint, with what its owner could do now (ADR-065). */
export interface DepositLookup {
  found: boolean;
  depositId?: string;
  deposit?: DepositRecordView;
  committed?: Committed;
  proof?: ProofRef;
  scope?: { vaultId: string; kind: DepositScopeKind };
  claim?: ActionState;
  release?: ActionState;
  /** What the record's owner can do now (DepositRecovery), at this answer's committed point. */
  recovery?: Guidance;
}

/** Deposit instructions for any asset (ADR-065 D13). */
export interface AssetInstructions {
  vaultId: string;
  vaultAddress: string;
  resolution: 'DEDICATED' | 'LANE' | 'UNLISTED';
  /**
   * What the ledger would record now: CREDITED_IF_FITS (instructions, no amount yet), CREDITED (the builder, exact
   * amounts), or HELD and claimable later. A deposit that is never credited is refused (NEVER_CREDITED).
   */
  outcome: 'CREDITED' | 'CREDITED_IF_FITS' | 'HELD';
  /** True when the deposit would be held. */
  held: boolean;
  /** The committed point the verdict was read at. */
  committed?: Committed;
  warnings: string[];
  datumHex: string;
}

export interface Info {
  chainId: string;
  committed: Committed;
  intentTopic: string;
  intentDomain: { networkMagic: number; addressNetworkId: number; chainId: string; genesisId: string;
    applicationId: string };
  maxIntentTtlMs: number;
  /** The observer ids whose ~l1/<id> topics carry deposit and payout observations. */
  depositObserverId?: string;
  payoutObserverId?: string;
  withdrawalsEnabled: boolean;
  minAdaPayout: string;
  payoutLovelaceCap: string;
  /**
   * The min-ADA a token withdrawal must carry to join a settlement batch (ADR-059 D11). Below it the claim is
   * EXIT_ONLY: the operator never settles it and only Exit pays it. Absent on an older node.
   */
  minQueuedVaultLovelace?: string;
  vaults: VaultView[];
  /** The gateway domain id, the first input of every lane and vault id (absent on an older node). */
  domainId?: string;
  /** ADR-065: the open vault, or null/absent when the chain shows none. */
  openVault?: OpenVaultView | null;
  exitMode?: ExitModeView;
  /** ADR-066 D8: the payments component id on a composite chain (the receipts' outcome source). */
  componentId?: string;
  /** D18: the trust label and data-availability field (absent on an older node). */
  trust?: TrustView;
  /** ADR-072 D8: the gateway's readiness, this node's deposit offer and its deployment manifest. */
  gateway?: GatewayView;
}

export interface Balance extends Omit<VaultView, 'address' | 'depositsEnabled' | 'transfersEnabled' | 'proof'> {
  proof: ProofRef;
  available: string;
  minAdaCredit: string;
  reserved: string;
  reservedMinAda: string;
}

export interface AccountView {
  accountId: string;
  committed: Committed;
  registered: boolean;
  owner?: { credentialKind: string; keyHash: string };
  balances: Balance[];
  proof: ProofRef;
  /** Whether the reserved totals covered every claim (the API scans a bounded number of pages). */
  reservedFrom?: { committedHeight: number; complete: boolean; claimsScanned: number };
  /** ADR-065: the held index; absent on an older node. */
  held?: HeldIndex;
}

export interface GrantView {
  grantId: string;
  sessionKey: string;
  actions: string[];
  notAfterMs: number;
  limits: { vaultId: string; perPayment: string; cumulative: string; used: string; remaining: string }[];
  recipients: string[];
  proof: ProofRef;
}

export interface WithdrawalView {
  claimId: string;
  sequence: number | null;
  vaultId: string;
  asset?: AssetView;
  amount: string;
  vaultLovelace: string;
  recipientHex: string;
  recipientAddress: string | null;
  reservedHeight: number;
  status: string;
  lifecycle: string;
  l1TxId: string | null;
  proofs: ProofRef[];
}

/**
 * payments/receipts/{intentId} (ADR-059 D14, r28): the one entry point for receipts. Found: the receipt view, the
 * outcome proof and the root it is proved under (the latest L1-anchored one, else the committed one). Missing:
 * {@code status=NOT_INDEXED}, which is not an authenticated absence, and whether the intent's single-use marker is
 * in state. Every field is node data until {@code checkReceipt} verifies the proof.
 */
export interface ReceiptView {
  chainId?: string;
  intentId: string;
  /** The outcome source the node used; the client checks it against this chain's own. */
  source?: string;
  status?: 'AVAILABLE' | 'NOT_INDEXED' | string;
  found: boolean;
  proofPath?: string;
  committed: Committed;
  /**
   * NOT_INDEXED only: whether the intent's single-use marker (its replay-window marker, ADR-071 D6) is in state at
   * {@code committed}. The marker is swept once a block's time is past the intent's notAfterMs.
   */
  used?: boolean;
  message?: string;
  root?: { kind: 'anchored' | 'committed'; label: string; height: number; stateRoot: string;
    anchor?: { anchoredHeight: number; transactionHash: string; l1Slot: number; stateRoot: string } };
  receipt?: { accountId: string; action: string; asset?: AssetView | null; amount: string; outcome: string;
    reason: string; height: number };
  proof?: OutcomeProofView & { height: number; ordinal: number };
  withdrawals?: WithdrawalView[];
}

/** app-chain/chains/{id}/anchor/commitment: the latest anchor the node observed and confirmed on L1. */
export interface AnchorCommitment {
  chainId: string;
  mode: string;
  anchoredHeight: number;
  stateRoot: string;
  blockHash: string;
  transactionHash: string;
  l1Slot: number;
}

/** D18 (ADR-059 D8g §9, r28): the trust label and its data-availability field. */
export interface TrustView {
  label: string;
  dataAvailability?: {
    mode: string;
    /** PUBLISHED, MEMBER_RETENTION or OPERATORS_ONLY. */
    label: string;
    meaning: string;
    notices: string[];
    checkpointIntervalBlocks?: number;
  };
}

export interface AddressView {
  addressHex: string;
  credentialKind: string;
  keyHash: string;
  addressNetworkId: number;
  networkMatches: boolean;
  accountId: string;
}

export class ApiError extends Error {
  /** The error's JSON body, when it had one (e.g. a deposit miss names its scope and deposit id). */
  constructor(readonly status: number, readonly code: string, message: string,
              readonly body: Record<string, unknown> = {}) {
    super(message);
  }
}

/** The page's own URL, which a relative node URL resolves against (none in unit tests). */
function pageUrl(): string {
  return globalThis.location?.href ?? 'http://localhost/';
}

/** Request headers; the API key goes only to {@code nodeOrigin}, the configured node. */
export function requestHeaders(url: string, nodeOrigin: string, apiKey: string, json: boolean): Record<string, string> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (json) headers['Content-Type'] = 'application/json';
  if (apiKey && new URL(url, pageUrl()).origin === nodeOrigin) headers['X-API-Key'] = apiKey;
  return headers;
}

export class PaymentsApi {
  private readonly nodeOrigin: string;

  constructor(readonly nodeUrl: string, readonly chainId: string, private readonly apiKey = '') {
    this.nodeOrigin = new URL(nodeUrl, pageUrl()).origin;
  }

  private get base(): string {
    return `${this.nodeUrl}/plugins/${BUNDLE}/chains/${encodeURIComponent(this.chainId)}/payments/`;
  }

  private get chainBase(): string {
    return `${this.nodeUrl}/app-chain/chains/${encodeURIComponent(this.chainId)}/`;
  }

  info = () => this.get<Info>('info');
  account = (accountId: string) => this.get<AccountView>(`accounts/${accountId}`);
  sessions = (accountId: string) => this.get<{ grants: GrantView[]; committed: Committed }>(
    `accounts/${accountId}/sessions`);
  withdrawals = (accountId: string) => this.get<{ withdrawals: WithdrawalView[]; nextBefore: number | null }>(
    `accounts/${accountId}/withdrawals?limit=20`);
  receipt = (intentId: string) => this.get<ReceiptView>(`receipts/${intentId}`);
  withdrawal = (claimId: string) => this.get<{ found: boolean; withdrawal?: WithdrawalView }>(`withdrawals/${claimId}`);
  depositInstructions = (vaultId: string, addressHex: string, accountId: string) =>
    this.get<Record<string, unknown>>(`vaults/${vaultId}/deposit-instructions?address=${addressHex}`
      + `&account=${accountId}`);
  /** One deposit record by outpoint, under its vault id, lane id or OpenVaultId. */
  deposit = (vaultId: string, txId: string, index: number, unit?: string) =>
    this.get<DepositLookup>(`vaults/${vaultId}/deposits/${txId}/${index}${unit ? `?unit=${unit}` : ''}`);
  /** ADR-065 D13: where a deposit of this asset goes, and whether it would be held. */
  assetDepositInstructions = (unit: string, addressHex: string, accountId: string) =>
    this.get<AssetInstructions>(`assets/${unit}/deposit-instructions?address=${addressHex}&account=${accountId}`);
  /** The account of a raw address (hex), as the ledger derives it. */
  address = (addressHex: string) => this.get<AddressView>(`addresses/${addressHex}`);
  /** ADR-066 D9: the account's hold and, per controlled asset, whether it is frozen or paused now. */
  accountControls = (accountId: string) => this.get<AccountControlsView>(`accounts/${accountId}/controls`);
  /** ADR-066 D9: a vault's declared and current controls. */
  vaultControls = (vaultId: string) => this.get<VaultControlsView>(`vaults/${vaultId}/controls`);
  /** ADR-066 D5: forced-transfer records, newest first; of one account, or all. */
  forcedTransfers = (account?: string, before = 0, limit = 20) => this.get<ForcedTransfersPage>(
    `forced-transfers?limit=${limit}${before > 0 ? `&before=${before}` : ''}${account ? `&account=${account}` : ''}`);
  /** ADR-066 D6a: the account's KYC per controlled asset. */
  accountKyc = (accountId: string) => this.get<AccountKycView>(`accounts/${accountId}/kyc`);
  /** The node's plain words for every refusal code (preferred over the client's own table). */
  refusalCodes = () => this.get<{ refusals: Record<string, string> }>('refusal-codes');
  issuerReceipt = (vaultId: string, commandId: string) =>
    this.get<IssuerReceiptView>(`issuer-receipts/${vaultId}/${commandId}`);

  // ---------------------------------------------------------------- public chain reads (explorer)

  tip = async (): Promise<Tip> => parseTip(await this.chainGet('tip'));
  /** Block summaries, ascending; without {@code from}, the page ending at the tip. */
  blocks = async (from: number | null, limit: number): Promise<BlockPage> => parseBlockPage(await this.chainGet(
    `blocks?limit=${Math.max(1, Math.min(100, Math.floor(limit)))}${from !== null ? `&from=${Math.max(1, Math.floor(from))}` : ''}`));
  block = async (height: number): Promise<Block> => {
    if (!Number.isSafeInteger(height) || height < 0) throw new Error('not a block height');
    return parseBlock(await this.chainGet(`blocks/${height}`));
  };
  message = async (messageId: string): Promise<ChainMessage> => {
    if (!/^[0-9a-f]{64}$/.test(messageId)) throw new Error('a message id is 32 bytes of hex');
    return parseMessage(await this.chainGet(`messages/${messageId}`));
  };
  /**
   * The latest anchor this node observed and confirmed on L1 (node-reported: this client does not read L1), or null
   * when there is none yet.
   */
  anchorCommitment = async (): Promise<AnchorCommitment | null> => {
    try {
      const body = await this.chainGet('anchor/commitment') as Partial<AnchorCommitment>;
      if (!Number.isSafeInteger(body.anchoredHeight) || typeof body.stateRoot !== 'string'
        || !/^[0-9a-f]{64}$/.test(body.stateRoot)) throw new Error('the node\'s anchor commitment is malformed');
      return body as AnchorCommitment;
    } catch (error) {
      if (error instanceof ApiError && error.status === 404) return null;
      throw error;
    }
  };
  /** The native state proof envelope of {@code keyHex} at {@code height}, unverified. */
  stateProof = async (keyHex: string, height: number): Promise<Record<string, unknown>> => {
    if (!/^([0-9a-f]{2})+$/.test(keyHex) || !Number.isSafeInteger(height) || height < 0) {
      throw new Error('not a provable key');
    }
    return await this.chainGet(`state/proof/${keyHex}?height=${height}`) as Record<string, unknown>;
  };
  /** The SSE stream of finalized messages from now on (EventSource cannot send the API key header). */
  streamUrl = (): string => `${this.chainBase}stream`;
  buildDeposit = (request: Record<string, unknown>) => this.post<{
    unsignedTxCborHex: string; transactionId: string; fee: string; outputIndex: number; depositId: string;
    quantity: string; outputLovelace: string; vaultId?: string; vaultAddress?: string;
    resolution?: AssetInstructions['resolution']; outcome?: AssetInstructions['outcome']; held?: boolean;
    warnings?: string[];
  }>('deposits/build', request);
  encodeIntent = (request: Record<string, unknown>) =>
    this.post<{ envelopeHex: string; intentId: string }>('intents/encode', request);
  prepareMessage = (request: Record<string, unknown>) =>
    this.post<{ topic: string; bodyHex: string; intentId: string }>('intents/message', request);

  /** The host's ordinary SUBMIT route: the ledger's admission authorizes the intent again here. */
  async submit(topic: string, bodyHex: string): Promise<{ messageId: string }> {
    const url = `${this.nodeUrl}/app-chain/chains/${encodeURIComponent(this.chainId)}/messages`;
    const response = await fetch(url, {
      method: 'POST', headers: this.headers(url, true), body: JSON.stringify({ topic, bodyHex })
    });
    return this.json(response);
  }

  /**
   * The native state proof of a fact at the height its view was read at, fetched from a route built from the fact
   * itself, and the node's verifier run against the view's own root, key and value (not the proof's).
   */
  async proof(fact: Fact): Promise<{ proof: NativeProof & Record<string, unknown>; verification: Record<string, unknown> }> {
    const proofUrl = `${this.nodeUrl}/${proofPath(this.chainId, fact)}`;
    const proof = await this.json<NativeProof & Record<string, unknown>>(await fetch(proofUrl,
      { headers: this.headers(proofUrl, false) }));
    const present = fact.valueHex !== null;
    const verifyUrl = `${this.nodeUrl}/app-chain/chains/${encodeURIComponent(this.chainId)}/proof/verify`;
    const verification = await this.json<Record<string, unknown>>(await fetch(verifyUrl, {
      method: 'POST', headers: this.headers(verifyUrl, true), body: JSON.stringify({
        mode: present ? 'inclusion' : 'exclusion', profile: proof.profile, presence: present ? 'PRESENT' : 'ABSENT',
        expectedRootHex: fact.stateRoot, keyHex: fact.keyHex, proofWireHex: proof.proofWireHex,
        ...(present ? { valueHex: fact.valueHex } : {})
      })
    }));
    return { proof, verification };
  }

  /** Fallback L1 submission through the node's Cardano API when the wallet has no submitTx. */
  async submitTx(signedTxHex: string): Promise<string> {
    const bytes = Uint8Array.from(signedTxHex.match(/../g)!.map((pair) => parseInt(pair, 16)));
    const response = await fetch(`${this.nodeUrl}/tx/submit`, {
      method: 'POST', headers: { 'Content-Type': 'application/cbor' }, body: bytes
    });
    const text = await response.text();
    if (!response.ok) throw new ApiError(response.status, 'L1_SUBMIT', text);
    return text.replace(/"/g, '').trim();
  }

  private async chainGet(path: string): Promise<unknown> {
    const url = this.chainBase + path;
    return this.json<unknown>(await fetch(url, { headers: this.headers(url, false) }));
  }

  private async get<T>(path: string): Promise<T> {
    return this.json<T>(await fetch(this.base + path, { headers: this.headers(this.base + path, false) }));
  }

  private async post<T>(path: string, body: unknown): Promise<T> {
    return this.json<T>(await fetch(this.base + path, {
      method: 'POST', headers: this.headers(this.base + path, true), body: JSON.stringify(body)
    }));
  }

  private headers(url: string, json: boolean): Record<string, string> {
    return requestHeaders(url, this.nodeOrigin, this.apiKey, json);
  }

  private async json<T>(response: Response): Promise<T> {
    const text = await response.text();
    let body: Record<string, unknown> = {};
    try {
      body = text ? JSON.parse(text) : {};
    } catch {
      // A non-JSON body is reported as text below.
    }
    if (!response.ok) {
      const code = String(body.error ?? body.code ?? response.status);
      const message = String(body.message ?? body.error ?? body.details ?? text ?? response.statusText);
      throw new ApiError(response.status, code, message, body);
    }
    return body as T;
  }
}

/** The first hosted chain whose payments/info answers, when no chain id is configured. */
export async function discoverChain(nodeUrl: string, apiKey: string): Promise<string> {
  const url = `${nodeUrl}/app-chain/chains`;
  // A node that requires an API key requires it here too.
  const response = await fetch(url, { headers: requestHeaders(url, new URL(nodeUrl, pageUrl()).origin, apiKey,
    false) });
  if (!response.ok) throw new Error(`cannot list the node's app chains (${response.status})`);
  const chains = (await response.json()) as { chainId: string }[];
  for (const chain of chains) {
    try {
      await new PaymentsApi(nodeUrl, chain.chainId, apiKey).info();
      return chain.chainId;
    } catch {
      // Not a payments chain.
    }
  }
  throw new Error('no asset-payments chain is hosted by this node');
}

/**
 * Pages forced-transfer records (newest first) by {@code nextBefore} until {@code want} records are found or the
 * first record is reached, at most {@code maxPages} pages: a page of an account's records can be empty while older
 * ones exist, since the node scans a bounded number of records per call.
 */
export async function scanForcedTransfers(read: (before: number) => Promise<ForcedTransfersPage>, want = 20,
                                          maxPages = 8, start = 0): Promise<ForcedTransfersPage> {
  const records: ForcedTransferView[] = [];
  let before = start;
  let page: ForcedTransfersPage | undefined;
  for (let i = 0; i < maxPages; i++) {
    page = await read(before);
    records.push(...page.forcedTransfers);
    if (!page.nextBefore || records.length >= want) break;
    before = page.nextBefore;
  }
  return { ...page!, forcedTransfers: records, complete: !page!.nextBefore };
}
