package org.yanoproject.x.assets.contracts;

import org.yanoproject.x.assets.contracts.internal.PlutusDataReader;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * ADR-065 D4: the accepted custody datum of one lane of the open vault, {@code LaneContinuationV1 = Constr 4
 * [laneId: bytes(32), claimIds: list<bytes(32)>]}, at most {@value VaultOutputShape#MAX_CONTINUATION_CLAIMS} ids. The
 * lane is bound by this datum, not inferred from the value, so a lovelace-only continuation still belongs to exactly
 * one lane. {@code Settle}, {@code Exit}, {@code BalanceExit}, {@code Accept} and {@code Consolidate} create it; the
 * ids are the claims (or the escape nullifier) the transaction paid, in order.
 *
 * <pre>
 * lane_continuation_v1 = #6.125([lane_id: bytes .size 32, [0*64 bytes .size 32]])
 * </pre>
 */
public record LaneContinuationV1(Hash32 laneId, List<Hash32> claimIds) {
    public LaneContinuationV1 {
        Objects.requireNonNull(laneId, "lane id");
        claimIds = List.copyOf(claimIds);
        if (claimIds.size() > VaultOutputShape.MAX_CONTINUATION_CLAIMS) {
            throw new IllegalArgumentException("a lane continuation lists at most 64 ids");
        }
    }

    /** {@code d8 7d 82 58 20 <lane id> 8n (58 20 <id>)*}, definite form, shortest heads. */
    public byte[] encode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xd8);
        out.write(121 + VaultOutputShape.LANE_CONTINUATION_CONSTRUCTOR);
        out.write(0x82);
        writeHash(out, laneId);
        int count = claimIds.size();
        if (count < 24) {
            out.write(0x80 | count);
        } else {
            out.write(0x98);
            out.write(count);
        }
        claimIds.forEach(id -> writeHash(out, id));
        return out.toByteArray();
    }

    /** Reads the datum from any Plutus Data serialization of it; empty for anything else. */
    public static Optional<LaneContinuationV1> decode(byte[] inlineDatum) {
        if (!(PlutusDataReader.read(inlineDatum) instanceof PlutusDataReader.Constr constr)
                || constr.index() != VaultOutputShape.LANE_CONTINUATION_CONSTRUCTOR || constr.fields().size() != 2
                || !(constr.fields().get(0) instanceof byte[] lane) || lane.length != Hash32.BYTES
                || !(constr.fields().get(1) instanceof List<?> ids)
                || ids.size() > VaultOutputShape.MAX_CONTINUATION_CLAIMS) {
            return Optional.empty();
        }
        List<Hash32> out = new ArrayList<>(ids.size());
        for (Object id : ids) {
            if (!(id instanceof byte[] bytes) || bytes.length != Hash32.BYTES) return Optional.empty();
            out.add(Hash32.of(bytes));
        }
        return Optional.of(new LaneContinuationV1(Hash32.of(lane), out));
    }

    static void writeHash(ByteArrayOutputStream out, Hash32 hash) {
        out.write(0x58);
        out.write(0x20);
        out.writeBytes(hash.bytes());
    }
}
