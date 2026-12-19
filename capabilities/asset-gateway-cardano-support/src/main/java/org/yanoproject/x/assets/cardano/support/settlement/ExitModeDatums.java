package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.List;
import java.util.Optional;

/**
 * The one strict decoder of the exit-mode thread's {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)} datum (ADR-065
 * Q39), shared by the {@code asset-exit-mode-v1} observer, the reconciliation's thread check and the user's exits
 * ({@link UserExits#mode}).
 */
public final class ExitModeDatums {
    private ExitModeDatums() {
    }

    /** A strictly decoded {@code EXIT} datum. */
    public record Exit(Hash32 frozenRoot, long frozenHeight, long frozenAtMs) {
    }

    /** Whether {@code datum} is exactly {@code NORMAL}: {@code Constr 0 []} (the placed thread's datum). */
    public static boolean isNormal(byte[] datum) {
        if (datum == null) return false;
        PlutusData data;
        try {
            data = PlutusData.deserialize(datum);
        } catch (Exception undecodable) {
            return false;
        }
        return data instanceof ConstrPlutusData constr && constr.getAlternative() == 0
                && (constr.getData() == null || constr.getData().getPlutusDataList().isEmpty());
    }

    /**
     * {@code Constr 1} of exactly a 32-byte root and two unsigned integers below 2^63; anything else, {@code NORMAL}
     * included, is empty.
     */
    public static Optional<Exit> decodeExit(byte[] datum) {
        if (datum == null) return Optional.empty();
        PlutusData data;
        try {
            data = PlutusData.deserialize(datum);
        } catch (Exception undecodable) {
            return Optional.empty();
        }
        if (!(data instanceof ConstrPlutusData constr) || constr.getAlternative() != 1 || constr.getData() == null
                || constr.getData().getPlutusDataList().size() != 3) {
            return Optional.empty();
        }
        List<PlutusData> fields = constr.getData().getPlutusDataList();
        if (!(fields.get(0) instanceof BytesPlutusData root) || root.getValue().length != Hash32.BYTES
                || !(fields.get(1) instanceof BigIntPlutusData height) || !(fields.get(2) instanceof BigIntPlutusData at)
                || height.getValue().signum() < 0 || at.getValue().signum() < 0
                || height.getValue().bitLength() > 63 || at.getValue().bitLength() > 63) {
            return Optional.empty();
        }
        return Optional.of(new Exit(Hash32.of(root.getValue()), height.getValue().longValueExact(),
                at.getValue().longValueExact()));
    }
}
