package org.yanoproject.x.assets.contracts;

import org.yanoproject.x.assets.contracts.internal.PlutusDataReader;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The inline datum of a forced-withdrawal inbox output (ADR-059 D8g R1):
 * {@code ForcedWithdrawalV1(AccountId, VaultId, amount | ALL, recipient, requesterKeyHash, postedAtMs)}, in Plutus
 * Data {@code Constr 0 [account_id: bytes .size 28, vault_id: bytes .size 32, amount, recipient: bytes .size (1..128),
 * requester_key_hash: bytes .size 28, posted_at_ms: int >= 0]}, where {@code amount} is {@code Constr 0 [int]} (an
 * exact amount, {@code 1 .. 2^64 - 1}) or {@code Constr 1 []} ({@code ALL}).
 *
 * <p>{@link #decode} accepts exactly what the inbox script's well-formedness check ({@code GatewayTx.forcedPostedAtMs})
 * accepts, read from any CBOR serialization of the Data, with one addition: a {@code postedAtMs} above
 * {@code Long.MAX_VALUE} is refused (the script requires it to equal the validity upper bound, a POSIX time).
 * Under ADR-065 D18 the {@code VaultId} field may name a {@code DepositId}; the datum does not tell them apart.
 *
 * @param amount the exact amount, or empty for {@code ALL}
 */
public record ForcedWithdrawalDatumV1(byte[] accountId, Hash32 vaultId, Optional<BigInteger> amount,
                                      byte[] recipient, byte[] requesterKeyHash, long postedAtMs) {
    public static final int ACCOUNT_BYTES = 28;
    public static final int KEY_HASH_BYTES = 28;
    public static final int MAX_RECIPIENT_BYTES = 128;

    public ForcedWithdrawalDatumV1 {
        Objects.requireNonNull(vaultId, "vault id");
        Objects.requireNonNull(amount, "amount");
        accountId = Objects.requireNonNull(accountId, "account id").clone();
        recipient = Objects.requireNonNull(recipient, "recipient").clone();
        requesterKeyHash = Objects.requireNonNull(requesterKeyHash, "requester key hash").clone();
        if (accountId.length != ACCOUNT_BYTES || requesterKeyHash.length != KEY_HASH_BYTES
                || recipient.length < 1 || recipient.length > MAX_RECIPIENT_BYTES || postedAtMs < 0) {
            throw new IllegalArgumentException("forced-withdrawal datum field out of range");
        }
        if (amount.isPresent() && (amount.get().signum() <= 0 || amount.get().compareTo(Quantities.MAX_U64) > 0)) {
            throw new IllegalArgumentException("an exact forced amount is 1 .. 2^64 - 1");
        }
    }

    @Override
    public byte[] accountId() {
        return accountId.clone();
    }

    @Override
    public byte[] recipient() {
        return recipient.clone();
    }

    @Override
    public byte[] requesterKeyHash() {
        return requesterKeyHash.clone();
    }

    /** Whether the request names {@code ALL} rather than an exact amount. */
    public boolean all() {
        return amount.isEmpty();
    }

    /** The well-formed datum these bytes encode, or empty for anything the inbox script would refuse. */
    public static Optional<ForcedWithdrawalDatumV1> decode(byte[] datum) {
        if (!(PlutusDataReader.read(datum) instanceof PlutusDataReader.Constr constr) || constr.index() != 0
                || constr.fields().size() != 6) {
            return Optional.empty();
        }
        List<Object> fields = constr.fields();
        if (!(fields.get(0) instanceof byte[] account) || !(fields.get(1) instanceof byte[] vault)
                || !(fields.get(2) instanceof PlutusDataReader.Constr amount)
                || !(fields.get(3) instanceof byte[] recipient) || !(fields.get(4) instanceof byte[] requester)
                || !(fields.get(5) instanceof BigInteger posted)) {
            return Optional.empty();
        }
        Optional<BigInteger> exact;
        if (amount.index() == 1 && amount.fields().isEmpty()) {
            exact = Optional.empty();
        } else if (amount.index() == 0 && amount.fields().size() == 1
                && amount.fields().getFirst() instanceof BigInteger value
                && value.signum() > 0 && value.compareTo(Quantities.MAX_U64) <= 0) {
            exact = Optional.of(value);
        } else {
            return Optional.empty();
        }
        if (account.length != ACCOUNT_BYTES || vault.length != Hash32.BYTES || recipient.length < 1
                || recipient.length > MAX_RECIPIENT_BYTES || requester.length != KEY_HASH_BYTES
                || posted.signum() < 0 || posted.bitLength() > 63) {
            return Optional.empty();
        }
        return Optional.of(new ForcedWithdrawalDatumV1(account, Hash32.of(vault), exact, recipient, requester,
                posted.longValueExact()));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ForcedWithdrawalDatumV1 that && Arrays.equals(accountId, that.accountId)
                && vaultId.equals(that.vaultId) && amount.equals(that.amount)
                && Arrays.equals(recipient, that.recipient) && Arrays.equals(requesterKeyHash, that.requesterKeyHash)
                && postedAtMs == that.postedAtMs;
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(accountId), vaultId, amount, Arrays.hashCode(recipient),
                Arrays.hashCode(requesterKeyHash), postedAtMs);
    }
}
