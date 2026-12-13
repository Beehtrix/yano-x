/** Shared test fixtures: a chain info in the shape of payments/info, on the Java vectors' intent domain. */
import type { AccountControlsView, ControlsView, HeldDeposit, Info, VaultView } from '../lib/api';
import { encode } from '../lib/cbor';
import { DEPOSIT_REASONS, depositKeyHex } from '../lib/explorer';
import { fromHex, toHex } from '../lib/hex';
import type { IntentDomain } from '../lib/intents';

export const DOMAIN: IntentDomain = {
  networkMagic: 42, addressNetworkId: 0, chainId: 'payments-devnet-1',
  genesisId: '6c'.repeat(32), applicationId: 'asset-payments'
};

/** The vectors' first account: an enterprise payment-key address. */
export const ACCOUNT = {
  addressHex: '600d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb06',
  keyHash: '0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb06',
  accountId: '6606b7b53e71d498faa0f1fcff2116f3f10d45b232c7b5d3d821548f'
};

const proof = { keyHex: 'aa', valueHex: 'bb', height: 7, proofPath: '' };

export const ADA: VaultView = {
  vaultId: '01'.repeat(32), asset: { policyId: '', assetName: '', unit: 'lovelace', ada: true }, ticker: 'ADA',
  decimals: 6, status: 'ACTIVE', address: 'addr_test1wr3w9chzut3w9chzut3w9chzut3w9chzut3w9chzut3w9csx9ld7v',
  depositsEnabled: true, transfersEnabled: true, proof
};

export const USDM: VaultView = {
  vaultId: '02'.repeat(32),
  asset: { policyId: 'f0'.repeat(28), assetName: '5553444d', unit: 'f0'.repeat(28) + '5553444d', ada: false },
  ticker: 'USDM', decimals: 6, status: 'ACTIVE', address: 'addr_test1wr3w9chzut3w9chzut3w9chzut3w9chzut3w9chzut3w9csx9ld7v',
  depositsEnabled: true, transfersEnabled: true, proof
};

export const INFO: Info = {
  chainId: DOMAIN.chainId, committed: { height: 7, stateRoot: '3c'.repeat(32) }, intentTopic: 'asset-payments.intents',
  intentDomain: DOMAIN, maxIntentTtlMs: 600_000, withdrawalsEnabled: true, minAdaPayout: '1000000',
  payoutLovelaceCap: '5000000', minQueuedVaultLovelace: '1300000', vaults: [ADA, USDM]
};

// ------------------------------------------------------------------ ADR-065: an open vault with lanes

/** AssetPaymentsDomainApiTest's chain: its domain id, NEWT's lane id and the OpenVaultId (pinned there in Java). */
export const OPEN_DOMAIN_ID = '4b07f7930fd48186063f7df7aa946ccd2401a989b522f33bcc6385e89420de2a';
export const NEWT_LANE_ID = '8cbd52e04bd1efdfc0c1630b7e80a01bbabcc3dee8a9be94dd0ac2652f746e07';
export const OPEN_VAULT_ID = '926d0043229bce3fc7c5d8aa6feb1a209311f28d697261202481334bc6800886';
export const OPEN_ADDRESS = 'addr_test1wq8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rcl833d2';

/** NEWT, listed by governance at height 12, funded and creditable. */
export const NEWT: VaultView = {
  vaultId: NEWT_LANE_ID,
  asset: { policyId: 'e1'.repeat(28), assetName: '4e455754', unit: 'e1'.repeat(28) + '4e455754', ada: false },
  ticker: 'NEWT', decimals: 2, status: 'ACTIVE', address: OPEN_ADDRESS, depositsEnabled: true, transfersEnabled: true,
  proof, kind: 'LANE', listing: { source: 'GOVERNED', height: 12 }, funded: true, creditable: true, creditBlockedBy: [],
  floor: { recordedLovelace: '2400000', requiredLovelace: '2400000', proof }
};

export const OPEN_INFO: Info = {
  ...INFO, domainId: OPEN_DOMAIN_ID,
  vaults: [{ ...ADA, kind: 'DEDICATED', listing: { source: 'GENESIS', height: 0 } },
    { ...USDM, kind: 'DEDICATED', listing: { source: 'GENESIS', height: 0 } }, NEWT],
  openVault: { openVaultId: OPEN_VAULT_ID, address: OPEN_ADDRESS, scriptHash: '0f'.repeat(28), backend: 'aiken',
    maxLanes: 64, continuationFloor: '2400000', genesisLanes: [], laneCount: 1, lanesProof: proof,
    gate: { bootstrapped: true, anchored: true, anchorBootstrapHeight: 5, proof, shardBootstrapTx: null,
      anchorBootstrapTx: null, anchorAdvanceTx: null } },
  exitMode: { frozen: false, proof }
};

const STATUS_CODES: Record<string, number> = { CREDITED: 0, UNCREDITED: 1, UNATTRIBUTED: 2, OPERATIONAL: 3 };

/**
 * A deposit record as the domain API returns it, with its proof whose value is the record's own CBOR
 * (DepositRecordV1), so the client's verification (decode the proven value, bind it to the request) passes.
 */
export function provenRecord(id: string, vaultId: string, outputIndex: number, status: string, reason: string,
                             quantity: string, height = 9) {
  const json = { status, reason, shape: 'DEPOSIT', slot: 1000, beneficiary: ACCOUNT.accountId, height,
    registeredQuantity: quantity, lovelace: '1500000', creditedAmount: status === 'CREDITED' ? quantity : '0',
    creditedLovelace: status === 'CREDITED' ? '1500000' : '0', vaultId, txId: 'c1'.repeat(32), outputIndex };
  const value = encode([1, fromHex(id), fromHex(vaultId), fromHex(json.txId), outputIndex, 1000, height, 0,
    STATUS_CODES[status], DEPOSIT_REASONS.indexOf(reason as typeof DEPOSIT_REASONS[number]),
    fromHex(ACCOUNT.accountId), BigInt(quantity), 1_500_000n, 0, fromHex('00'.repeat(32)),
    BigInt(json.creditedAmount), BigInt(json.creditedLovelace)]);
  return { json, proof: { keyHex: depositKeyHex(id), valueHex: toHex(value), height: 7, proofPath: '' } };
}

const UNLISTED_LANE_ID = '4a1c122b558a90e06aa3d27425021c945f3f59cb5f643c6f9ed7528d709e9ed1';
const NEWT_HELD_ID = '28dead2decba739cde9236004855df5f7672bec71d82f2e998985d65dc53e851';
const UNLISTED_HELD_ID = '111dfa6f87dad3265dfb12efb900bd635db5178f7f448594d3680e42a4d11e8f';
const newtRecord = provenRecord(NEWT_HELD_ID, NEWT_LANE_ID, 0, 'UNCREDITED', 'PENDING_LISTING', '1250');
const unlistedRecord = provenRecord(UNLISTED_HELD_ID, UNLISTED_LANE_ID, 1, 'UNCREDITED', 'PENDING_LISTING', '25');

/**
 * A held NEWT deposit that is claimable now, and an unlisted token's held deposit that is only releasable, each with
 * the node's guidance at the info's committed point. Their ids are depositId(lane, c1..c1, 0) and
 * depositId(lane, c1..c1, 1), computed with Python hashlib (the first also pinned by AssetPaymentsDomainApiTest).
 */
export const HELD_NEWT: HeldDeposit = {
  depositId: NEWT_HELD_ID, laneId: NEWT_LANE_ID, asset: NEWT.asset, listed: true,
  lane: { vaultId: NEWT.vaultId, asset: NEWT.asset, ticker: 'NEWT', decimals: 2, status: 'ACTIVE', kind: 'LANE',
    listing: { source: 'GOVERNED', height: 12 }, funded: true, creditable: true, creditBlockedBy: [] },
  deposit: newtRecord.json, proof: newtRecord.proof,
  claim: { possible: true, blockedBy: [] }, release: { possible: true, blockedBy: [] },
  recovery: { mode: 'NORMAL', options: [{ action: 'CLAIM_DEPOSIT', when: 'NOW' }, { action: 'RELEASE_DEPOSIT',
    when: 'NOW' }], refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null, note: null },
  committed: { height: 7, stateRoot: '3c'.repeat(32) }
};

export const HELD_UNLISTED: HeldDeposit = {
  depositId: UNLISTED_HELD_ID, laneId: UNLISTED_LANE_ID,
  asset: { policyId: 'e3'.repeat(28), assetName: '4f4e45', unit: 'e3'.repeat(28) + '4f4e45', ada: false },
  listed: false, lane: null, deposit: unlistedRecord.json, proof: unlistedRecord.proof,
  claim: { possible: false, blockedBy: ['LANE_NOT_LISTED'] }, release: { possible: true, blockedBy: [] },
  recovery: { mode: 'NORMAL', options: [{ action: 'CLAIM_DEPOSIT', when: 'ONCE_LISTED' }, { action: 'RELEASE_DEPOSIT',
    when: 'NOW' }], refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null, note: null },
  committed: { height: 7, stateRoot: '3c'.repeat(32) }
};

// ------------------------------------------------------------------ ADR-066: a controlled asset

const authority = (threshold: number, ...keys: string[]) => ({ threshold, keys, mOfN: `${threshold}-of-${keys.length}` });

/** USDM's current controls as payments/info and vaults/{id}/controls report them (AssetControlsDomainApiTest). */
export const USDM_CONTROLS: ControlsView = {
  powers: ['FREEZE', 'FORCED_TRANSFER', 'PAUSE'],
  admin: authority(2, '0d'.repeat(28), '0e'.repeat(28), '0f'.repeat(28)),
  roles: {
    freezer: { enabled: true, holder: authority(1, 'f1'.repeat(28)), heldByAdmin: false },
    forcedTransfer: { enabled: true, holder: authority(2, 'e1'.repeat(28), 'e2'.repeat(28)), heldByAdmin: false },
    pauser: { enabled: true, holder: null, heldByAdmin: true },
    kycManager: { enabled: false, holder: null, heldByAdmin: true },
  },
  kycPolicy: null,
  trustLabels: ['ISSUER_CAN_FREEZE_ACCOUNTS', 'ISSUER_CAN_FORCE_TRANSFERS', 'ISSUER_CAN_PAUSE_TRANSFERS'],
  issuerPaused: false, issuerPause: null, issuerTopic: 'asset-payments.issuer', proof, pauseProof: proof,
};

export const CONTROLLED_USDM: VaultView = {
  ...USDM, trustLabels: ['ISSUER_CONTROLLED', ...USDM_CONTROLS.trustLabels], controls: USDM_CONTROLS,
};

/** An account's controls view: the hold, and USDM's flags. */
export function accountControls(flags: { held?: boolean; frozen?: boolean; issuerPaused?: boolean } = {},
                                accountId = ACCOUNT.accountId): AccountControlsView {
  return { chainId: INFO.chainId, accountId, committed: INFO.committed, held: !!flags.held,
    hold: flags.held ? { reasonHash: '5e'.repeat(32), decisionSequence: 3, height: 6 } : null, holdProof: proof,
    assets: [{ vaultId: USDM.vaultId, asset: USDM.asset, ticker: 'USDM', decimals: 6, status: 'ACTIVE',
      frozen: !!flags.frozen, freeze: flags.frozen ? { reasonHash: '5e'.repeat(32), commandId: 'ab'.repeat(32),
        height: 5 } : null, issuerPaused: !!flags.issuerPaused,
      canSend: !flags.held && !flags.frozen && !flags.issuerPaused,
      canReceive: !flags.held && !flags.frozen && !flags.issuerPaused, freezeProof: proof }] };
}
