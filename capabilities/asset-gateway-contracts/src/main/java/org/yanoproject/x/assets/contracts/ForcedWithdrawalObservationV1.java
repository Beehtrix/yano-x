package org.yanoproject.x.assets.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The claim of one {@code asset-forced-withdrawal-v1} observation (ADR-059 D8g R1, R4): a bounded summary of one
 * event of the domain's pinned forced-withdrawal inbox in a phase-2-valid L1 transaction.
 *
 * <ul>
 *   <li>{@link Kind#REQUEST}: an output at the exact inbox address carrying the request token {@code requestId} of the
 *       inbox policy. {@code request} is the decoded {@link ForcedWithdrawalDatumV1}, or empty when the output's
 *       datum is not a well-formed one (or the output does not carry exactly that one token): the consumer then
 *       records {@code REJECTED(MALFORMED)}, never nothing. {@code eventOrdinal} is the output's index.</li>
 *   <li>{@link Kind#BURN}: the transaction burns request token {@code requestId} (R2), so the consumer prunes its
 *       record (R4). {@code eventOrdinal} is the transaction's output count plus the token's position among the
 *       burned names in ascending byte order, so it never collides with an output's.</li>
 * </ul>
 *
 * <p>{@code domainId} is the observer's pinned {@code GatewayDomain}; the consumer records a request of another
 * domain as {@code REJECTED(WRONG_DOMAIN)}.
 *
 * <p>Claim schema {@value #CLAIM_SCHEMA}. Wire form: {@code [1, kind, domain_id, tx_id, event_ordinal, slot,
 * block_hash, request_id, request]} with {@code kind} 0 (request) or 1 (burn) and {@code request} either {@code []}
 * or {@code [account_id, vault_id, amount, recipient, requester_key_hash, posted_at_ms]}, {@code amount} 0 meaning
 * {@code ALL} (an exact amount is at least 1).
 */
public record ForcedWithdrawalObservationV1(Kind kind, Hash32 domainId, Hash32 txId, long eventOrdinal, long slot,
                                            Hash32 blockHash, Hash32 requestId,
                                            Optional<ForcedWithdrawalDatumV1> request) {
    public static final int VERSION = 1;
    public static final String CLAIM_SCHEMA = "asset-forced-withdrawal-claim-v1";

    /** What the observation reports. */
    public enum Kind {
        REQUEST(0), BURN(1);

        private final int code;

        Kind(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        static Kind of(long code) {
            for (Kind kind : values()) {
                if (kind.code == code) return kind;
            }
            throw AssetCbor.malformed("forced-withdrawal observation kind");
        }
    }

    public ForcedWithdrawalObservationV1 {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(domainId, "domain id");
        Objects.requireNonNull(txId, "tx id");
        Objects.requireNonNull(blockHash, "block hash");
        Objects.requireNonNull(requestId, "request id");
        Objects.requireNonNull(request, "request");
        if (eventOrdinal < 0 || eventOrdinal > PayoutClaimV1.MAX_INDEX || slot < 0) {
            throw new IllegalArgumentException("forced-withdrawal observation positions are non-negative");
        }
        if (kind == Kind.BURN && request.isPresent()) {
            throw new IllegalArgumentException("a burn carries no request");
        }
    }

    public static ForcedWithdrawalObservationV1 request(Hash32 domainId, Hash32 txId, long outputIndex, long slot,
                                                        Hash32 blockHash, Hash32 requestId,
                                                        Optional<ForcedWithdrawalDatumV1> request) {
        return new ForcedWithdrawalObservationV1(Kind.REQUEST, domainId, txId, outputIndex, slot, blockHash,
                requestId, request);
    }

    public static ForcedWithdrawalObservationV1 burn(Hash32 domainId, Hash32 txId, long eventOrdinal, long slot,
                                                     Hash32 blockHash, Hash32 requestId) {
        return new ForcedWithdrawalObservationV1(Kind.BURN, domainId, txId, eventOrdinal, slot, blockHash, requestId,
                Optional.empty());
    }

    public byte[] encode() {
        Array array = new Array();
        array.add(AssetCbor.uint(VERSION));
        array.add(AssetCbor.uint(kind.code()));
        array.add(AssetCbor.bstr(domainId.bytes()));
        array.add(AssetCbor.bstr(txId.bytes()));
        array.add(AssetCbor.uint(eventOrdinal));
        array.add(AssetCbor.uint(slot));
        array.add(AssetCbor.bstr(blockHash.bytes()));
        array.add(AssetCbor.bstr(requestId.bytes()));
        Array fields = new Array();
        request.ifPresent(datum -> {
            fields.add(AssetCbor.bstr(datum.accountId()));
            fields.add(AssetCbor.bstr(datum.vaultId().bytes()));
            fields.add(AssetCbor.uint(datum.amount().orElse(BigInteger.ZERO)));
            fields.add(AssetCbor.bstr(datum.recipient()));
            fields.add(AssetCbor.bstr(datum.requesterKeyHash()));
            fields.add(AssetCbor.uint(datum.postedAtMs()));
        });
        array.add(fields);
        return AssetCbor.encode(array);
    }

    public static ForcedWithdrawalObservationV1 decode(byte[] cbor) {
        List<DataItem> items = AssetCbor.decodeArray(cbor, 9).getDataItems();
        if (AssetCbor.uintLong(items.get(0)) != VERSION) throw AssetCbor.malformed("forced-withdrawal claim version");
        try {
            Kind kind = Kind.of(AssetCbor.uintLong(items.get(1)));
            List<DataItem> fields = AssetCbor.array(items.get(8), 0, 6).getDataItems();
            Optional<ForcedWithdrawalDatumV1> request = Optional.empty();
            if (fields.size() == 6) {
                BigInteger amount = AssetCbor.uint(fields.get(2), Quantities.MAX_U64);
                request = Optional.of(new ForcedWithdrawalDatumV1(
                        AssetCbor.bytes(fields.get(0), ForcedWithdrawalDatumV1.ACCOUNT_BYTES,
                                ForcedWithdrawalDatumV1.ACCOUNT_BYTES),
                        Hash32.of(AssetCbor.bytes(fields.get(1), 32, 32)),
                        amount.signum() == 0 ? Optional.empty() : Optional.of(amount),
                        AssetCbor.bytes(fields.get(3), 1, ForcedWithdrawalDatumV1.MAX_RECIPIENT_BYTES),
                        AssetCbor.bytes(fields.get(4), ForcedWithdrawalDatumV1.KEY_HASH_BYTES,
                                ForcedWithdrawalDatumV1.KEY_HASH_BYTES),
                        AssetCbor.uintLong(fields.get(5))));
            } else if (!fields.isEmpty()) {
                throw AssetCbor.malformed("forced-withdrawal request fields");
            }
            return new ForcedWithdrawalObservationV1(kind, Hash32.of(AssetCbor.bytes(items.get(2), 32, 32)),
                    Hash32.of(AssetCbor.bytes(items.get(3), 32, 32)), AssetCbor.uintLong(items.get(4)),
                    AssetCbor.uintLong(items.get(5)), Hash32.of(AssetCbor.bytes(items.get(6), 32, 32)),
                    Hash32.of(AssetCbor.bytes(items.get(7), 32, 32)), request);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ForcedWithdrawalObservationV1 that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(encode());
    }
}
