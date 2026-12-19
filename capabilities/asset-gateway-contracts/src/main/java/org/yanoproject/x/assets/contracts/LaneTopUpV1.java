package org.yanoproject.x.assets.contracts;

import org.yanoproject.x.assets.contracts.internal.PlutusDataReader;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.Optional;

/**
 * ADR-065 D4: operational lovelace of one lane of the open vault, {@code LaneTopUpV1 = Constr 5 [laneId:
 * bytes(32)]}. With a lovelace-only value it is accepted custody of that lane and funds its continuation floor (D6
 * credit gate); it is never credited. With any native asset it is a look-alike: unattributed under
 * {@code laneOf(value)} and sweepable (D7, D11).
 *
 * <pre>
 * lane_top_up_v1 = #6.126([lane_id: bytes .size 32])
 * </pre>
 */
public record LaneTopUpV1(Hash32 laneId) {
    public LaneTopUpV1 {
        Objects.requireNonNull(laneId, "lane id");
    }

    /** {@code d8 7e 81 58 20 <lane id>}. */
    public byte[] encode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xd8);
        out.write(121 + VaultOutputShape.LANE_TOP_UP_CONSTRUCTOR);
        out.write(0x81);
        LaneContinuationV1.writeHash(out, laneId);
        return out.toByteArray();
    }

    /** Reads the datum from any Plutus Data serialization of it; empty for anything else. */
    public static Optional<LaneTopUpV1> decode(byte[] inlineDatum) {
        if (PlutusDataReader.read(inlineDatum) instanceof PlutusDataReader.Constr constr
                && constr.index() == VaultOutputShape.LANE_TOP_UP_CONSTRUCTOR && constr.fields().size() == 1
                && constr.fields().getFirst() instanceof byte[] lane && lane.length == Hash32.BYTES) {
            return Optional.of(new LaneTopUpV1(Hash32.of(lane)));
        }
        return Optional.empty();
    }
}
