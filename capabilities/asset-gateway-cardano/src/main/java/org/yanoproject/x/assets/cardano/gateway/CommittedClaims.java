package org.yanoproject.x.assets.cardano.gateway;

import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.cardano.support.settlement.AcceptBodyCheck;
import org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer;
import org.yanoproject.x.assets.cardano.support.settlement.SettleBodyCheck;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.framework.api.appchain.AppQueryException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * The consumer's committed claim state, read through its {@link SettlementQueries} (ADR-059 D9): the executor and
 * every member read claim leaves, status and the domain status leaf from finalized state, never from a request or an
 * effect payload. A query that fails reads as absent, so callers fail closed.
 */
final class CommittedClaims implements SettleBodyCheck.Committed, AcceptBodyCheck.Deposits {
    private final BiFunction<String, byte[], byte[]> query;

    /** @param query a committed-state query, answering the payload or null */
    CommittedClaims(BiFunction<String, byte[], byte[]> query) {
        this.query = query;
    }

    @Override
    public Optional<SettlementQueries.ClaimView> claim(Hash32 claimId) {
        return payload(SettlementQueries.CLAIM, claimId.bytes())
                .flatMap(bytes -> SettlementQueries.decodeClaim(claimId, bytes));
    }

    @Override
    public Optional<DomainStatusV1> domainStatus() {
        return payload(SettlementQueries.DOMAIN_STATUS, new byte[0]).flatMap(SettlementQueries::decodeDomainStatus);
    }

    /** A deposit's committed record, the {@code Accept} co-signer's evidence (D8f, D8h §1 step 4). */
    @Override
    public Optional<DepositRecordV1> deposit(Hash32 depositId) {
        return payload(SettlementQueries.DEPOSIT, depositId.bytes())
                .flatMap(bytes -> SettlementQueries.decodeDeposit(depositId, bytes));
    }

    /**
     * A deposit's committed record for the reconciliation (D15), telling a failed read from an absent record: empty
     * when the query failed or answered something that does not decode, an empty inner value when there is no record.
     */
    Optional<Optional<DepositRecordV1>> depositLookup(Hash32 depositId) {
        Optional<byte[]> answer = payload(SettlementQueries.DEPOSIT, depositId.bytes());
        if (answer.isEmpty()) return Optional.empty();
        if (answer.get().length == 0) return Optional.of(Optional.empty());
        Optional<DepositRecordV1> record = SettlementQueries.decodeDeposit(depositId, answer.get());
        return record.isEmpty() ? Optional.empty() : Optional.of(record);
    }

    /**
     * ADR-061 D14: whether a CIP-113 vault's asset is in {@code ISSUER_HOLD}; empty when unknown or unavailable, which
     * the members read as a reason to refuse a {@code Settle}.
     */
    Optional<Boolean> held(Hash32 vaultId) {
        return payload(SettlementQueries.VAULT_HOLD, vaultId.bytes()).flatMap(SettlementQueries::decodeHold);
    }

    /** ADR-061 D10 rule 6: the approved tuple whose dispatcher a vault transaction uses, from committed state. */
    Optional<org.yanoproject.x.assets.contracts.Cip113Wiring.ApprovedTuple> approvedForDispatcher(byte[] dispatcher) {
        return payload(SettlementQueries.CIP113_WIRING, dispatcher).flatMap(SettlementQueries::decodeWiring);
    }

    /** The vault's I4 counters with the committed height they were read at (D15); empty when unavailable. */
    Optional<SettlementQueries.CountersView> counters(Hash32 vaultId) {
        return payload(SettlementQueries.VAULT_COUNTERS, vaultId.bytes()).flatMap(SettlementQueries::decodeCounters);
    }

    /**
     * Every committed claim, in one walk of the dense claim index: the exit relayer reads it once per pass for every
     * vault (Fable P3-4). Empty when the walk cannot complete, so the relayer relays nothing rather than from a partial
     * view.
     */
    Optional<Index> index() {
        Optional<Long> count = payload(SettlementQueries.CLAIM_COUNT, new byte[0]).map(SettlementQueries::decodeCount);
        if (count.isEmpty()) return Optional.empty();
        List<SettlementQueries.ClaimView> claims = new ArrayList<>();
        for (long sequence = 0; sequence < count.get(); sequence++) {
            Optional<byte[]> id = payload(SettlementQueries.CLAIM_BY_SEQUENCE,
                    SettlementQueries.encodeSequence(sequence));
            if (id.isEmpty() || id.get().length != Hash32.BYTES) return Optional.empty();
            Optional<SettlementQueries.ClaimView> view = claim(Hash32.of(id.get()));
            if (view.isEmpty()) return Optional.empty();
            claims.add(view.get());
        }
        return Optional.of(new Index(claims));
    }

    /** One complete walk of the claim index. */
    record Index(List<SettlementQueries.ClaimView> claims) {
        Index {
            claims = List.copyOf(claims);
        }

        /** Every {@code RESERVED} claim of the vault, the exit relayer's candidates (D9 step 1). */
        List<ExitRelayer.Candidate> reserved(Hash32 vaultId) {
            List<ExitRelayer.Candidate> reserved = new ArrayList<>();
            for (SettlementQueries.ClaimView view : claims) {
                if (view.leaf().vaultId().equals(vaultId) && view.status().status() == ClaimStatus.RESERVED) {
                    reserved.add(new ExitRelayer.Candidate(view.leaf(), ClaimStatus.RESERVED));
                }
            }
            return reserved;
        }

        /** The confirmed inserts of one shard of a shard set: the union over {@code vaultIds} (ADR-065 D12). */
        List<Hash32> paid(Set<Hash32> vaultIds, int shard) {
            List<Hash32> paid = new ArrayList<>();
            for (SettlementQueries.ClaimView view : claims) {
                ClaimStatus status = view.status().status();
                if (SettlementBatchV1.shardOf(view.leaf().claimId()) == shard
                        && vaultIds.contains(view.leaf().vaultId())
                        && (status == ClaimStatus.PAID || status == ClaimStatus.PAID_MISMATCH)) {
                    paid.add(view.leaf().claimId());
                }
            }
            return paid;
        }

        /** The confirmed nullifier inserts of one shard, as {@link CommittedClaims#paid} reads them. */
        List<Hash32> paid(Hash32 vaultId, int shard) {
            List<Hash32> paid = new ArrayList<>();
            for (SettlementQueries.ClaimView view : claims) {
                ClaimStatus status = view.status().status();
                if (SettlementBatchV1.shardOf(view.leaf().claimId()) == shard && view.leaf().vaultId().equals(vaultId)
                        && (status == ClaimStatus.PAID || status == ClaimStatus.PAID_MISMATCH)) {
                    paid.add(view.leaf().claimId());
                }
            }
            return paid;
        }
    }

    // ------------------------------------------------------------------ ADR-065 open vault

    /**
     * The asset-payments ledger's open-vault queries (ADR-065, {@code OpenVaultQueries}). The paths are the ledger's
     * contract; this runtime decodes their small records itself so the gateway bundle carries no ledger classes
     * ({@code OpenVaultRuntimeTest} cross-checks both against the ledger's own codecs).
     */
    static final String LANES = "asset-payments/lanes";
    static final String EXIT_MODE = "asset-payments/exit-mode";

    /**
     * ADR-065 D6, D12: the listed lane ids in listing order ({@code ap/lanes}, {@code [* lane_id]}); an empty list when
     * none is listed (an absent key), empty when the read fails or does not decode.
     */
    Optional<List<Hash32>> lanes() {
        Optional<byte[]> answer = payload(LANES, new byte[0]);
        if (answer.isEmpty()) return Optional.empty();
        if (answer.get().length == 0) return Optional.of(List.of());
        try {
            List<Hash32> lanes = new ArrayList<>();
            for (DataItem item : AssetCbor
                    .array(AssetCbor.decodeArray(answer.get(),
                            arities(MAX_LANES)), 0, MAX_LANES).getDataItems()) {
                lanes.add(Hash32.of(AssetCbor.bytes(item, 32, 32)));
            }
            return Optional.of(List.copyOf(lanes));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /** The bound of {@code ap/lanes} (ADR-065 D6: {@code open-vault.max-lanes} is at most 256). */
    static final int MAX_LANES = 256;

    private static int[] arities(int max) {
        int[] out = new int[max + 1];
        for (int i = 0; i <= max; i++) out[i] = i;
        return out;
    }

    /**
     * ADR-065 D12: a registry entry's asset and script hash, read from its leading fields
     * ({@code [1, vault_id, [policy, name], script_hash, ...]}); empty when absent, unreadable, or not this id's.
     */
    Optional<RegistryAsset> registry(Hash32 vaultId) {
        Optional<byte[]> answer = payload(SettlementQueries.REGISTRY, vaultId.bytes());
        if (answer.isEmpty() || answer.get().length == 0) return Optional.empty();
        try {
            List<DataItem> items = AssetCbor
                    .decodeArray(answer.get(), 10, 11).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) {
                return Optional.empty();
            }
            Hash32 id = Hash32.of(AssetCbor.bytes(items.get(1), 32, 32));
            List<DataItem> pair = AssetCbor
                    .array(items.get(2), 2, 2).getDataItems();
            AssetId asset = AssetId.of(
                    AssetCbor.bytes(pair.get(0), 0, 28),
                    AssetCbor.bytes(pair.get(1), 0, 32));
            byte[] scriptHash = AssetCbor.bytes(items.get(3), 28, 28);
            if (!id.equals(vaultId)) return Optional.empty();
            return Optional.of(new RegistryAsset(id, asset, scriptHash));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /**
     * ADR-066 D2: the issuer powers a CIP-113 vault's registry entry declares at genesis, its twelfth element
     * {@code AssetControlsV1 = [admin, powers, roles, kyc]}; empty when the entry declares none, is absent or
     * unreadable. Read for the node-local listing doctor only.
     */
    java.util.OptionalInt declaredControlPowers(Hash32 vaultId) {
        Optional<byte[]> answer = payload(SettlementQueries.REGISTRY, vaultId.bytes());
        if (answer.isEmpty() || answer.get().length == 0) return java.util.OptionalInt.empty();
        try {
            List<DataItem> items = AssetCbor.decodeArray(answer.get(), 10, 11, 12).getDataItems();
            if (items.size() != 12 || AssetCbor.uintLong(items.get(0)) != 1
                    || !Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)).equals(vaultId)) {
                return java.util.OptionalInt.empty();
            }
            long powers = AssetCbor.uintLong(AssetCbor.array(items.get(11), 4, 4).getDataItems().get(1));
            return powers > 15 ? java.util.OptionalInt.empty() : java.util.OptionalInt.of((int) powers);
        } catch (RuntimeException malformed) {
            return java.util.OptionalInt.empty();
        }
    }

    /** The leading fields of a registry entry the runtime reads. */
    record RegistryAsset(Hash32 vaultId, AssetId asset, byte[] scriptHash) {
    }

    static final String OPEN_VAULT_GATE = "asset-payments/open-vault-gate";

    /**
     * ADR-065 D6 gates 2 and 3: which of the open vault's shard bootstrap and anchor bootstrap the ledger has recorded
     * ({@code ap/open-vault-gate}, {@code [1, shard_bootstrap_tx, anchor_bootstrap_tx, height, anchor_advance_tx]},
     * each transaction empty until recorded); empty when the read fails or does not decode.
     */
    Optional<Gate> openVaultGate() {
        Optional<byte[]> answer = payload(OPEN_VAULT_GATE, new byte[0]);
        if (answer.isEmpty()) return Optional.empty();
        if (answer.get().length == 0) return Optional.of(new Gate(false, false));
        try {
            List<DataItem> items = AssetCbor.decodeArray(answer.get(), 5).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) return Optional.empty();
            return Optional.of(new Gate(AssetCbor.bytes(items.get(1), 0, 32).length == 32,
                    AssetCbor.bytes(items.get(2), 0, 32).length == 32));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /**
     * The frozen app height of the recorded exit-mode freeze ({@code ap/exit-mode}, {@code [1, tx_id, frozen_root,
     * frozen_height, frozen_at_ms, height]}); empty when none is recorded or the read fails.
     */
    java.util.OptionalLong exitModeFrozenHeight() {
        Optional<byte[]> answer = payload(EXIT_MODE, new byte[0]);
        if (answer.isEmpty() || answer.get().length == 0) return java.util.OptionalLong.empty();
        try {
            return java.util.OptionalLong.of(AssetCbor.uintLong(AssetCbor.decodeArray(answer.get(), 6)
                    .getDataItems().get(3)));
        } catch (RuntimeException malformed) {
            return java.util.OptionalLong.empty();
        }
    }

    /** The recorded open-vault bootstraps. */
    record Gate(boolean shardBootstrap, boolean anchorBootstrap) {
    }

    /**
     * ADR-065 D16: whether the ledger has recorded the exit-mode freeze ({@code ap/exit-mode} is present). A failed
     * read is empty, which callers treat as a reason to wait.
     */
    Optional<Boolean> exitModeRecorded() {
        return payload(EXIT_MODE, new byte[0]).map(bytes -> bytes.length > 0);
    }

    static final String AFTER_QUEUE = "asset-payments/after-queue";

    /**
     * ADR-066 D8 (Codex N18): the payments ledger's after-commit events dropped so far and the last dropped id, from
     * its committed queue header; {@code [0, -1]} when it never queued one, empty when the read failed.
     */
    Optional<long[]> afterQueueDrops() {
        return payload(AFTER_QUEUE, new byte[0]).map(bytes -> {
            if (bytes.length == 0) return new long[] {0, -1};
            var fields = org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.decode(bytes);
            return new long[] {(Long) fields.get("overflow"), (Long) fields.get("lastDroppedId")};
        });
    }

    /** The exit-mode flag as one committed query answers it, the failure kept apart (ADR-065 Q47). */
    enum ExitModeFlag {
        RECORDED, NOT_RECORDED,
        /** The consumer confirmed it does not serve the query ({@code UNSUPPORTED}). */
        UNSERVED,
        /** Busy, timed out, unavailable, failed or unanswered: unknown. */
        UNKNOWN
    }

    /**
     * ADR-065 Q47: the exit-mode flag with the query's failure code kept: only a confirmed {@code UNSUPPORTED} answer
     * is {@link ExitModeFlag#UNSERVED}; {@code BUSY}, {@code TIMEOUT} and every other failure are
     * {@link ExitModeFlag#UNKNOWN}.
     */
    ExitModeFlag exitModeFlag() {
        try {
            byte[] answer = query.apply(EXIT_MODE, new byte[0]);
            if (answer == null) return ExitModeFlag.UNKNOWN;
            return answer.length > 0 ? ExitModeFlag.RECORDED : ExitModeFlag.NOT_RECORDED;
        } catch (AppQueryException failure) {
            return failure.code() == AppQueryException.Code.UNSUPPORTED ? ExitModeFlag.UNSERVED
                    : ExitModeFlag.UNKNOWN;
        } catch (RuntimeException failure) {
            return ExitModeFlag.UNKNOWN;
        }
    }

    /**
     * The members' rule on the flag (O18, Q47): recorded or not, or empty when it cannot be confirmed. A consumer that
     * confirms it does not serve the query is not frozen only on a domain without an open vault ({@code freezeEnabled}
     * false); on a freeze-enabled domain, and for every other failure, the flag is unknown.
     */
    Optional<Boolean> exitModeRule(boolean freezeEnabled) {
        return switch (exitModeFlag()) {
            case RECORDED -> Optional.of(true);
            case NOT_RECORDED -> Optional.of(false);
            case UNSERVED -> freezeEnabled ? Optional.empty() : Optional.of(false);
            case UNKNOWN -> Optional.empty();
        };
    }

    /**
     * The confirmed nullifier inserts of one shard of a shard set: every {@code PAID} or {@code PAID_MISMATCH} claim
     * whose vault id is in {@code vaultIds} (ADR-065 D12: an open-vault shard's mirror is the union of every lane's).
     */
    Optional<List<Hash32>> paid(Set<Hash32> vaultIds, int shard) {
        Optional<Index> index = index();
        return index.map(found -> found.paid(vaultIds, shard));
    }

    /**
     * The confirmed nullifier inserts of one shard: every {@code PAID} or {@code PAID_MISMATCH} claim of the vault
     * routing to it (D8h §6). A mismatched payout was still thread-authenticated, so its nullifier is in the shard;
     * leaving it out would make the mirror miss the live root for good. It walks the dense claim index, so it is
     * complete or empty: a gap reads as unavailable. An insert of an id this ledger never reserved (a governed or
     * escape id, or a forged claim paid through a bug) is not in the index at all; only the L1-only shard rebuild
     * (D8g §7) recovers such a shard.
     */
    Optional<List<Hash32>> paid(Hash32 vaultId, int shard) {
        Optional<Long> count = payload(SettlementQueries.CLAIM_COUNT, new byte[0]).map(SettlementQueries::decodeCount);
        if (count.isEmpty()) return Optional.empty();
        List<Hash32> paid = new ArrayList<>();
        for (long sequence = 0; sequence < count.get(); sequence++) {
            Optional<byte[]> id = payload(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(sequence));
            if (id.isEmpty() || id.get().length != Hash32.BYTES) return Optional.empty();
            Hash32 claimId = Hash32.of(id.get());
            if (SettlementBatchV1.shardOf(claimId) != shard) continue;
            Optional<SettlementQueries.ClaimView> view = claim(claimId);
            if (view.isEmpty()) return Optional.empty();
            ClaimStatus status = view.get().status().status();
            if (view.get().leaf().vaultId().equals(vaultId)
                    && (status == ClaimStatus.PAID || status == ClaimStatus.PAID_MISMATCH)) {
                paid.add(claimId);
            }
        }
        return Optional.of(paid);
    }

    /** The payments ledger's view of one forced-request record ({@code forced/<requestId>}). */
    static final String FORCED = "asset-payments/forced";

    /**
     * Whether committed state holds the {@code forced/<requestId>} record (ADR-059 R3), through the ledger's scoped
     * view (a composite component's physical key); empty when the query fails or answers something that is not the
     * view's {@code [bstr]}.
     */
    Optional<Boolean> forcedRecorded(Hash32 requestId) {
        return payload(FORCED, requestId.bytes()).flatMap(bytes -> {
            if (bytes.length < 2 || (bytes[0] & 0xff) != 0x81 || (bytes[1] & 0xe0) != 0x40) return Optional.empty();
            return Optional.of((bytes[1] & 0xff) != 0x40);
        });
    }

    private Optional<byte[]> payload(String path, byte[] request) {
        try {
            return Optional.ofNullable(query.apply(path, request));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }
}
