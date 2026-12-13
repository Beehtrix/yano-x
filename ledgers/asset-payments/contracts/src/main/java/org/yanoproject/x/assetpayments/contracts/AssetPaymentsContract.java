package org.yanoproject.x.assetpayments.contracts;

import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Identity, topics, actions and state layout of the {@code asset-payments} ledger (ADR-059 D14).
 *
 * <p>Every key lives under {@link #PREFIX}. The balance leaves and per-vault counters are
 * {@code AssetAccounts}' ({@code ap/x/…}, {@code ap/c/…}), the deposit records are
 * {@code DepositAdmission}'s ({@code ap/deposit/<DepositId>}), and the claim leaves, claim status,
 * payout records, escape redemptions and the domain status leaf are {@code PayoutConfirmation}'s
 * ({@code ap/claim/…}, {@code ap/claim-status/…}, {@code ap/payout/…}, {@code ap/escape/…},
 * {@code ap/domain-status}); the rest are this ledger's:
 *
 * <pre>
 * ap/domain                      DomainRecordV1      genesis domain and settings digest
 * ap/registry/&lt;VaultId&gt;          RegistryEntryV1     asset registry, one vault per asset; genesis set,
 *                                                    status changed only by governance (PaymentsGovernanceV1)
 * ap/account/&lt;AccountId&gt;         AccountRecordV1     owner credential and active grant ids
 * ap/grant/&lt;GrantId&gt;             SessionGrantV1      registered, unrevoked grants
 * ap/usage/&lt;GrantId&gt;&lt;VaultId&gt;    u64                 cumulative session spend
 * ap/rw/intents/m/&lt;IntentId&gt;     [not_after_ms]      ADR-071 D6: the intent's replay-window marker, swept after
 *                                                    expiry ({@link #intentWindow})
 * ap/rw/intents/b/&lt;u64 be&gt;       [max_not_after_ms, [* IntentId]]   one bucket per block that recorded intents
 * ap/rw/intents/meta             [head_seq, head_offset, tail_seq]
 * ap/receipt/&lt;IntentId&gt;          (none)              ADR-059 r28: never written; a receipt is an outcome record
 *                                                    (framework addition 15), keyed by its IntentId
 * ap/claim-seq                   [next]              the next claim sequence (M4)
 * ap/claim-index/&lt;u64 be&gt;        claim_id            dense index of every reserved claim, from 0
 * ap/settle-queue/&lt;VaultId&gt;&lt;shard&gt;&lt;u64 be&gt;   [claim_id, queued_at_ms]   unbatched RESERVED claims
 * ap/settle-queue-meta/&lt;VaultId&gt;&lt;shard&gt;      [head, tail]
 * ap/settle-batch-seq            [next]              the next settlement batch sequence
 * ap/settle-batch/&lt;u64 be&gt;       SettlementBatchV1   an open asset.settlement.batch effect
 * ap/gov-seq                     [next]              governance commands decided so far (PaymentsGovernanceV1)
 * ap/gov-proposals               [* Proposal]        open governance proposals, at most one per proposing member
 * ap/gov-history/&lt;u64 be&gt;       DecisionV1          one write-once record per decided governance command
 * ap/wind-down/&lt;VaultId&gt;         [height, block_ms]  when the vault last entered WIND_DOWN; present only while
 *                                                    it is in WIND_DOWN (RETIRED waits out the window from here)
 * ap/exit-mode                   ExitModeV1          ADR-065 D16: the finalized asset-exit-mode-v1 freeze; written
 *                                                    once, on any chain that configures that observer
 * ap/forced/&lt;RequestId&gt;         ForcedRecordV1      ADR-059 D8g R3: the one record of a finalized forced
 *                                                    withdrawal (RESERVED, REJECTED or, ADR-065 D18, RELEASED), deleted
 *                                                    when its token's burn is observed (R4); written only on a chain
 *                                                    that configures an asset-forced-withdrawal-v1 observer
 * </pre>
 *
 * <p><b>Open vault (ADR-065)</b>. Only a chain whose genesis configures an open vault writes these (I55):
 * <pre>
 * ap/lanes                       [* lane_id]         listed lane ids in listing order, at most open-vault.max-lanes
 * ap/lane-floor/&lt;LaneId&gt;        u64                 lovelace of the lane's finalized lovelace-only LaneTopUpV1
 *                                                    outputs (D6 funded gate); listed or not
 * ap/held/&lt;AccountId&gt;           HeldIndexV1         the account's held (PENDING_LISTING) deposits, at most 32
 * ap/active-queues               ActiveQueuesV1      lanes with a non-empty settlement queue and the flush cursor
 * ap/open-vault-gate             OpenVaultGateV1     the open vault's shard bootstrap and the 059-D8b anchor gate
 * </pre>
 *
 * <p><b>Asset controls (ADR-066)</b>. Only a chain whose genesis declares {@code AssetControlsV1} on a vault, or whose
 * members decide an {@code ACCOUNT_HOLD}, writes these:
 * <pre>
 * ap/controls/&lt;VaultId&gt;                   AssetControlsV1   current admin, roles, powers and KYC policy (genesis)
 * ap/frozen/&lt;VaultId&gt;/&lt;AccountId&gt;        IssuerFlagV1      D4: the account is frozen for the vault's asset
 * ap/issuer-pause/&lt;VaultId&gt;               IssuerFlagV1      D5a: the issuer paused the asset's transfers
 * ap/account-hold/&lt;AccountId&gt;             AccountHoldV1     D6: members hold the account for every asset
 * ap/issuer-used/&lt;VaultId&gt;&lt;CommandId&gt;     [not_after_ms]    D3: single-use marker, pruned after expiry
 * ap/issuer-used-queue/&lt;u64 be&gt;            QueuedCommand
 * ap/issuer-used-queue-meta                  [head, tail]
 * ap/issuer-receipt/&lt;VaultId&gt;&lt;CommandId&gt;  IssuerReceiptV1   D3: write-once, kept
 * ap/forced-transfer-seq                     [next]            D5: the next forced-transfer sequence
 * ap/forced-transfer/&lt;u64 be&gt;              ForcedTransferRecordV1
 * ap/kyc/&lt;AccountId&gt;/&lt;verifier&gt;          KycAttestationV1.EntryV1   D6a: the pair's latest attestation or
 *                                                                revocation, by the verifier's seq
 * ap/kyc-verifier/&lt;verifier&gt;               [height]          D6a: a known verifier, first listed by a policy at
 *                                                                this height; never deleted
 * ap/kyc-verifier-seq                        [next]            the next known-verifier index
 * ap/kyc-verifier-index/&lt;u64 be&gt;           verifier(28)      dense index of the known verifiers, from 0
 * ap/frozen-seq/&lt;VaultId&gt;                  [next]            the vault's next frozen-account index
 * ap/frozen-index/&lt;VaultId&gt;/&lt;u64 be&gt;      account(28)       every account the vault ever froze, once each
 * ap/frozen-indexed/&lt;VaultId&gt;/&lt;AccountId&gt; [sequence]        the account's index position; never deleted
 * ap/issuer-receipt-seq/&lt;VaultId&gt;          [next]            the vault's next issuer-receipt index
 * ap/issuer-receipt-index/&lt;VaultId&gt;/&lt;u64 be&gt; command_id(32) the vault's issuer receipts in decision order
 * </pre>
 *
 * <p>Intents are single-use through the replay window ({@link #intentWindow}, ADR-071 D6): the replay id is the
 * intent's {@code IntentId}, a tagged hash of the whole signed envelope, which covers {@code notAfterMs}; a marker is
 * swept once its bucket's latest {@code notAfterMs} is before the block's timestamp, so every later block refuses the
 * intent as expired. Every recorded intent expires within {@code max-intent-ttl-ms} of its block, the window's
 * {@code maxSpan}, so a marker lives at most that long plus the sweep's backlog. Expired session grants are dropped
 * from an account (with their usage counters) when the owner authorizes a new session, so they never hold
 * one of the {@link #MAX_GRANTS_PER_ACCOUNT} slots.
 */
public final class AssetPaymentsContract {
    public static final String STATE_MACHINE_ID = "asset-payments";
    /** User intents arrive as the body of an ordinary member-signed message on this topic (D13). */
    public static final String INTENT_TOPIC = "asset-payments.intents";

    public static final String TRANSFER = "TRANSFER";
    /** Owner only (D14): checks feasibility, reserves and writes the claim (D7). */
    public static final String REQUEST_WITHDRAWAL = "REQUEST_WITHDRAWAL";
    /** ADR-065 D8: owner only; credits a held open-vault deposit once its lane is creditable. */
    public static final String CLAIM_DEPOSIT = "CLAIM_DEPOSIT";
    /** ADR-065 D9: owner only; releases an uncredited open-vault deposit for a {@code RefundReleased}. */
    public static final String RELEASE_DEPOSIT = "RELEASE_DEPOSIT";
    /** ADR-065: the actions a chain with an open vault executes in addition to {@link #ACTIONS}. */
    public static final Set<String> OPEN_VAULT_ACTIONS = Set.of(CLAIM_DEPOSIT, RELEASE_DEPOSIT);
    /** The user actions this ledger executes; governed commands ride {@link PaymentsGovernanceV1#TOPIC} instead. */
    public static final Set<String> ACTIONS = Set.of("REGISTER_ACCOUNT", "AUTHORIZE_SESSION",
            "REVOKE_SESSION", "ROTATE_OWNER", TRANSFER, REQUEST_WITHDRAWAL);
    /** The only action a session grant may carry: a session never withdraws (I11). */
    public static final Set<String> SESSION_ACTIONS = Set.of(TRANSFER);

    public static final int MAX_VAULTS = org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1
            .MAX_DEDICATED_VAULTS;
    /** ADR-065 D6: the open vault's shard-bootstrap event ordinal, past every dedicated vault's (0 .. MAX_VAULTS - 1). */
    public static final int OPEN_VAULT_BOOTSTRAP_ORDINAL = MAX_VAULTS;
    /** ADR-065 D6: {@code open-vault.max-lanes} defaults to 64 and is at most 256. */
    public static final int DEFAULT_MAX_LANES = 64;
    public static final int MAX_LANES = 256;
    /** ADR-065 D7: the bound of one account's held index. */
    public static final int MAX_HELD = 32;
    public static final int MAX_GRANTS_PER_ACCOUNT = 16;
    /** ADR-071 D6: the intents' replay window, under {@link #PREFIX}. */
    public static final String INTENT_WINDOW_ID = "intents";

    /**
     * The floor of the per-block sweep of expired issuer-command markers (ADR-066 D3). The budget is
     * {@code max(MAX_PRUNE_PER_BLOCK, 2 x the block's total message count)} ({@link #pruneBudget}).
     */
    public static final int MAX_PRUNE_PER_BLOCK = 64;

    /**
     * ADR-059 D14 (r28): how many expired ADR-066 issuer-command markers one block may delete:
     * {@code max(64, 2 x the block's total message count)}. Each block can then remove at least twice the
     * markers it writes, so at the supported rate the expired backlog does not grow; a burst above it only delays
     * removals, which never weakens replay safety.
     */
    public static int pruneBudget(int blockMessages) {
        if (blockMessages < 0) throw new IllegalArgumentException("message count must not be negative");
        return (int) Math.min(Integer.MAX_VALUE, Math.max(MAX_PRUNE_PER_BLOCK, 2L * blockMessages));
    }

    /**
     * ADR-059 D8g §7 (r28), framework addition 13: the local key prefixes published in full in {@code published} mode;
     * every other entry is redacted to its path and value hash. They are exactly what an exit needs without operators:
     * <ul>
     *   <li>what the exit scripts prove: claims ({@code claim/}) and claim statuses ({@code claim-status/}), deposit
     *       records ({@code deposit/}), exit leaves ({@code x/}), forced records ({@code forced/}) and the status leaf
     *       ({@code domain-status});</li>
     *   <li>what exit discovery reads: accounts ({@code account/}), the registry ({@code registry/}), the lanes
     *       ({@code lanes}), the claim sequence ({@code claim-seq}) and index ({@code claim-index/}), held deposits
     *       ({@code held/}), and the domain ({@code domain}) and exit-mode ({@code exit-mode}) records.</li>
     * </ul>
     * Disclosed entries are public. In a composite, the same local prefixes apply under the component's id.
     */
    public static final java.util.List<String> PUBLIC_STATE_PREFIXES = java.util.List.of(
            "ap/claim/", "ap/claim-status/", "ap/deposit/", "ap/x/", "ap/forced/", "ap/domain-status",
            "ap/account/", "ap/registry/", "ap/lanes", "ap/claim-seq", "ap/claim-index/", "ap/held/",
            "ap/domain", "ap/exit-mode");

    public static final byte[] PREFIX = ascii("ap/");

    private AssetPaymentsContract() {
    }

    public static byte[] domainKey() {
        return concat(PREFIX, ascii("domain"));
    }

    public static byte[] registryKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("registry/"), vaultId.bytes());
    }

    public static byte[] accountKey(byte[] accountId) {
        return concat(PREFIX, ascii("account/"), requireAccount(accountId));
    }

    public static byte[] grantKey(Hash32 grantId) {
        return concat(PREFIX, ascii("grant/"), grantId.bytes());
    }

    public static byte[] usageKey(Hash32 grantId, Hash32 vaultId) {
        return concat(PREFIX, ascii("usage/"), grantId.bytes(), vaultId.bytes());
    }

    /**
     * ADR-071 D6: the intents' replay window, {@code TIME_MS} against the block timestamp, keyed by {@code IntentId}
     * with {@code notAfterMs} as the expiry. Its {@code maxSpan} is {@code max-intent-ttl-ms}, the same bound the
     * wallet authorizer applies, so the window's {@code TOO_FAR} is the intent-TTL refusal.
     *
     * <p>{@link ReplayWindow} is the framework library ({@code framework:api}), a {@code compileOnly} dependency of
     * this module: the node provides it at run time, and a caller outside a node needs it on its own classpath.
     */
    public static ReplayWindow intentWindow(long maxIntentTtlMs) {
        return ReplayWindow.of(PREFIX, INTENT_WINDOW_ID, ReplayWindow.ExpiryDomain.TIME_MS, maxIntentTtlMs);
    }

    /**
     * The intent's replay-window marker ({@code rw/intents/m/<IntentId>}); its key does not depend on the span. Like
     * {@link #intentWindow}, it needs {@code framework:api} on the classpath ({@code compileOnly} here).
     */
    public static byte[] intentMarkerKey(Hash32 intentId) {
        return intentWindow(1).markerKey(intentId.bytes());
    }

    /** The domain status leaf (D8a): the vault script's pinned status key, written ACTIVE at genesis. */
    public static byte[] domainStatusKey() {
        return concat(PREFIX, ascii("domain-status"));
    }

    /**
     * ADR-059 r28: the retired {@code receipt/<IntentId>} state key. The ledger never writes it: a receipt is an
     * outcome record. It stays named only so tools and tests can assert that no such leaf exists.
     */
    public static byte[] receiptKey(Hash32 intentId) {
        return concat(PREFIX, ascii("receipt/"), intentId.bytes());
    }

    /**
     * The claim an accepted {@code REQUEST_WITHDRAWAL} reserved: {@code intent-claim/<IntentId> -> ClaimId}. A
     * {@code ClaimId} binds a dense claim sequence, not the intent, so this is the only exact link from a receipt to
     * its claim when one account withdraws more than once in a block.
     */
    public static byte[] intentClaimKey(Hash32 intentId) {
        return concat(PREFIX, ascii("intent-claim/"), intentId.bytes());
    }

    public static byte[] claimSequenceKey() {
        return concat(PREFIX, ascii("claim-seq"));
    }

    public static byte[] claimIndexKey(long sequence) {
        return concat(PREFIX, ascii("claim-index/"), u64(sequence));
    }

    public static byte[] settleQueueKey(Hash32 vaultId, int shard, long sequence) {
        return concat(PREFIX, ascii("settle-queue/"), vaultId.bytes(), new byte[] {(byte) shard}, u64(sequence));
    }

    public static byte[] settleQueueMetaKey(Hash32 vaultId, int shard) {
        return concat(PREFIX, ascii("settle-queue-meta/"), vaultId.bytes(), new byte[] {(byte) shard});
    }

    public static byte[] settleBatchSequenceKey() {
        return concat(PREFIX, ascii("settle-batch-seq"));
    }

    public static byte[] settleBatchKey(long sequence) {
        return concat(PREFIX, ascii("settle-batch/"), u64(sequence));
    }

    public static byte[] governanceSequenceKey() {
        return concat(PREFIX, ascii("gov-seq"));
    }

    public static byte[] governanceProposalsKey() {
        return concat(PREFIX, ascii("gov-proposals"));
    }

    public static byte[] governanceHistoryKey(long sequence) {
        return concat(PREFIX, ascii("gov-history/"), u64(sequence));
    }

    /** When the vault entered {@code WIND_DOWN}: the deciding block's height and timestamp (D14 retirement). */
    public static byte[] windDownKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("wind-down/"), vaultId.bytes());
    }

    /** ADR-065 D16: the recorded exit-mode freeze. */
    public static byte[] exitModeKey() {
        return concat(PREFIX, ascii("exit-mode"));
    }

    /**
     * ADR-059 D8g R3: the forced-request record's key prefix, {@code ap/forced/}: the inbox and exit-mode scripts'
     * {@code forcedKeyPrefix} parameter for a standalone ledger.
     */
    public static byte[] forcedKeyPrefix() {
        return concat(PREFIX, ascii("forced/"));
    }

    /** ADR-059 D8g R3: {@code ap/forced/<RequestId>}. */
    public static byte[] forcedKey(Hash32 requestId) {
        return concat(forcedKeyPrefix(), requestId.bytes());
    }

    /** ADR-065 D6: the ordered list of listed lane ids. */
    public static byte[] lanesKey() {
        return concat(PREFIX, ascii("lanes"));
    }

    /** ADR-065 D6: the lovelace of a lane's finalized lovelace-only top-ups. */
    public static byte[] laneFloorKey(Hash32 laneId) {
        return concat(PREFIX, ascii("lane-floor/"), laneId.bytes());
    }

    /** ADR-065 D7: an account's held index. */
    public static byte[] heldKey(byte[] accountId) {
        return concat(PREFIX, ascii("held/"), requireAccount(accountId));
    }

    /** ADR-065 D6: the lanes with a non-empty settlement queue, and the round-robin cursor. */
    public static byte[] activeQueuesKey() {
        return concat(PREFIX, ascii("active-queues"));
    }

    /**
     * ADR-065 D6: the committed anchor gate (on every chain, a gateway readiness gate) and the open vault's shard
     * bootstrap.
     */
    public static byte[] openVaultGateKey() {
        return concat(PREFIX, ascii("open-vault-gate"));
    }

    /** Gateway readiness gates: the verified placement of the exit-mode thread, {@link PaymentsRecords.ReadyFactV1}. */
    public static byte[] readyThreadKey() {
        return concat(PREFIX, ascii("ready/thread"));
    }

    /** Gateway readiness gates: a dedicated vault's verified shard bootstrap, {@link PaymentsRecords.ReadyFactV1}. */
    public static byte[] readyShardsKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("ready/shards/"), vaultId.bytes());
    }

    // ------------------------------------------------------------------ ADR-066 asset controls

    /**
     * ADR-066 D1: the CIP-113 substandards with a working Yano X adapter (deposits, settlement payouts and holder
     * {@code Exit}s), the only ones whose vaults may declare issuer controls. Today that is the Yano X test
     * substandard ({@code Cip113L1.TEST_SUBSTANDARD}).
     */
    public static final Set<String> CONTROLLABLE_SUBSTANDARDS = Set.of("yano-x-test");

    public static byte[] controlsKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("controls/"), vaultId.bytes());
    }

    public static byte[] frozenKey(Hash32 vaultId, byte[] accountId) {
        return concat(PREFIX, ascii("frozen/"), vaultId.bytes(), ascii("/"), requireAccount(accountId));
    }

    public static byte[] issuerPauseKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("issuer-pause/"), vaultId.bytes());
    }

    public static byte[] accountHoldKey(byte[] accountId) {
        return concat(PREFIX, ascii("account-hold/"), requireAccount(accountId));
    }

    public static byte[] issuerUsedKey(Hash32 vaultId, Hash32 commandId) {
        return concat(PREFIX, ascii("issuer-used/"), vaultId.bytes(), commandId.bytes());
    }

    public static byte[] issuerUsedQueueKey(long sequence) {
        return concat(PREFIX, ascii("issuer-used-queue/"), u64(sequence));
    }

    public static byte[] issuerUsedQueueMetaKey() {
        return concat(PREFIX, ascii("issuer-used-queue-meta"));
    }

    public static byte[] issuerReceiptKey(Hash32 vaultId, Hash32 commandId) {
        return concat(PREFIX, ascii("issuer-receipt/"), vaultId.bytes(), commandId.bytes());
    }

    public static byte[] kycKey(byte[] accountId, byte[] verifier) {
        return concat(PREFIX, ascii("kyc/"), requireAccount(accountId), ascii("/"), requireKey(verifier));
    }

    public static byte[] kycVerifierKey(byte[] verifier) {
        return concat(PREFIX, ascii("kyc-verifier/"), requireKey(verifier));
    }

    public static byte[] kycVerifierSequenceKey() {
        return concat(PREFIX, ascii("kyc-verifier-seq"));
    }

    public static byte[] kycVerifierIndexKey(long sequence) {
        return concat(PREFIX, ascii("kyc-verifier-index/"), u64(sequence));
    }

    static byte[] requireKey(byte[] keyHash) {
        if (keyHash == null || keyHash.length != 28) throw new IllegalArgumentException("a key hash is 28 bytes");
        return keyHash;
    }

    public static byte[] frozenSequenceKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("frozen-seq/"), vaultId.bytes());
    }

    public static byte[] frozenIndexKey(Hash32 vaultId, long sequence) {
        return concat(PREFIX, ascii("frozen-index/"), vaultId.bytes(), ascii("/"), u64(sequence));
    }

    public static byte[] frozenIndexedKey(Hash32 vaultId, byte[] accountId) {
        return concat(PREFIX, ascii("frozen-indexed/"), vaultId.bytes(), ascii("/"), requireAccount(accountId));
    }

    public static byte[] issuerReceiptSequenceKey(Hash32 vaultId) {
        return concat(PREFIX, ascii("issuer-receipt-seq/"), vaultId.bytes());
    }

    public static byte[] issuerReceiptIndexKey(Hash32 vaultId, long sequence) {
        return concat(PREFIX, ascii("issuer-receipt-index/"), vaultId.bytes(), ascii("/"), u64(sequence));
    }

    public static byte[] forcedTransferSequenceKey() {
        return concat(PREFIX, ascii("forced-transfer-seq"));
    }

    public static byte[] forcedTransferKey(long sequence) {
        return concat(PREFIX, ascii("forced-transfer/"), u64(sequence));
    }

    /**
     * Whether a reserved claim joins a settlement queue (ADR-059 D7, D11; ADR-066 D4), the one rule the ledger and
     * the domain API share. An ADA claim and a credit-only token claim queue when they pay at least
     * {@code min-ada-payout}; below it they are the forced {@code ALL}s of ADR-066 D4, paid by {@code Exit} only. A
     * token claim queues when its {@code vaultLovelace} reaches {@code settlement.min-queued-vault-lovelace}; below it
     * a co-signed batch would need a fee-wallet supplement, so {@code Exit} pays it.
     */
    public static boolean queuedForSettlement(org.yanoproject.x.assets.contracts.AssetId asset,
                                              java.math.BigInteger amount, java.math.BigInteger vaultLovelace,
                                              long minAdaPayout, long minQueuedVaultLovelace) {
        if (asset.isAda()) return amount.compareTo(java.math.BigInteger.valueOf(minAdaPayout)) >= 0;
        if (amount.signum() == 0) return vaultLovelace.compareTo(java.math.BigInteger.valueOf(minAdaPayout)) >= 0;
        return vaultLovelace.compareTo(java.math.BigInteger.valueOf(minQueuedVaultLovelace)) >= 0;
    }

    static byte[] u64(long value) {
        byte[] index = new byte[8];
        for (int i = 0; i < 8; i++) index[i] = (byte) (value >>> (56 - 8 * i));
        return index;
    }

    static byte[] requireAccount(byte[] accountId) {
        if (accountId == null || accountId.length != 28) throw new IllegalArgumentException("account id must be 28 bytes");
        return accountId;
    }

    static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }
}
