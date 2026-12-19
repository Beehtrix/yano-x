package org.yanoproject.x.assets.contracts;

import org.yanoproject.x.assets.contracts.internal.PlutusDataReader;

import java.util.List;

/**
 * The disjoint shapes of an output at a vault address (ADR-059 D5). The shape is decided by the
 * inline datum alone, so the observer never resolves inputs.
 *
 * <p>Every vault datum is Plutus Data, classified by its <b>decoded</b> structure, which is all a
 * validator ever sees: the vault script accepts {@code VaultContinuationV1} and
 * {@code FloorTopUpV1} custody, and treats constructor 0 as deposit-shaped, whatever CBOR
 * serialization the output used. Constructors are read from any form Plutus accepts (compact tags
 * {@code 121..127} and {@code 1280..1400}, or the general {@code 102 [index, fields]}), with
 * definite or indefinite lists and byte strings:
 * <ul>
 *   <li>constructor 0: {@link #DEPOSIT} ({@link DepositDatumV1}; malformed fields still classify
 *       as a deposit, which the observer reports as {@code MALFORMED});</li>
 *   <li>constructor 1 with one field, a list of at most {@value #MAX_CONTINUATION_CLAIMS} 32-byte
 *       claim ids: {@link #CONTINUATION} ({@code VaultContinuationV1(claimIds)}, M4);</li>
 *   <li>constructor 2 with no fields: {@link #FLOOR_TOP_UP} ({@code FloorTopUpV1});</li>
 *   <li>constructor 3 with two 32-byte fields: {@link #MIGRATION_IN}
 *       ({@code MigrationInV1(sourceVaultId, claimId)}, M4b).</li>
 * </ul>
 * Anything else, including no datum, a datum hash, bytes that are not Plutus Data, and a
 * look-alike with the right constructor and the wrong fields, is {@link #OTHER}: unattributed
 * custody, never credited. One exception keeps deposit attempts visible whatever their encoding:
 * bytes the bounded reader cannot decode (too deep, too long, or with undecodable fields) whose
 * outermost value is constructor 0, in any ledger-valid form (compact {@code 121}, a non-minimal
 * tag head, or the general {@code 102 [0, ...]}), are {@link #DEPOSIT}, which the observer records
 * as malformed ({@link PlutusDataReader#outerConstructor}).
 *
 * <p>The shape is not the whole acceptance rule. The vault validator's {@code accepted} uses the same
 * shapes ({@code GatewayShapeCrossTest} feeds both the same bytes) and also requires the value to be
 * clean: lovelace alone for a {@code FloorTopUpV1}, lovelace and the vault asset for a
 * continuation, as {@link DepositAdmission} does. {@link #MIGRATION_IN} is never accepted custody
 * before M4b: the validator does not accept it and admission records it {@code UNATTRIBUTED}.
 *
 * <p><b>The open vault (ADR-065 D4)</b> uses its own classification, {@link #classifyOpen}: constructor 0 is a
 * deposit, constructor 4 {@code [laneId: bytes(32), claimIds: list<bytes(32)>]} (at most 64 ids) a
 * {@link #LANE_CONTINUATION} and constructor 5 {@code [laneId: bytes(32)]} a {@link #LANE_TOP_UP}; everything else,
 * {@code VaultContinuationV1}, {@code FloorTopUpV1} and {@code MigrationInV1} included, is {@link #OTHER}. A dedicated
 * vault's {@link #classify} never returns the two lane shapes.
 */
public enum VaultOutputShape {
    DEPOSIT(0),
    CONTINUATION(1),
    FLOOR_TOP_UP(2),
    MIGRATION_IN(3),
    OTHER(4),
    /** ADR-065 D4: {@code LaneContinuationV1(laneId, claimIds)} at the open vault. */
    LANE_CONTINUATION(5),
    /** ADR-065 D4: {@code LaneTopUpV1(laneId)} at the open vault, operational lovelace of one lane. */
    LANE_TOP_UP(6);

    /** Plutus-Data compact constructor tags: 121 + constructor index. */
    public static final int DEPOSIT_CONSTRUCTOR_TAG = 121;
    public static final int CONTINUATION_CONSTRUCTOR_TAG = 122;
    public static final int FLOOR_TOP_UP_CONSTRUCTOR_TAG = 123;
    public static final int MIGRATION_IN_CONSTRUCTOR_TAG = 124;
    /** ADR-065 D4: {@code LaneContinuationV1} is constructor 4 and {@code LaneTopUpV1} constructor 5. */
    public static final int LANE_CONTINUATION_CONSTRUCTOR = 4;
    public static final int LANE_TOP_UP_CONSTRUCTOR = 5;
    /** Bound on the claim ids one continuation datum may list. */
    public static final int MAX_CONTINUATION_CLAIMS = 64;

    private final int code;

    VaultOutputShape(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static VaultOutputShape fromCode(long code) {
        for (VaultOutputShape shape : values()) {
            if (shape.code == code) return shape;
        }
        throw new IllegalArgumentException("unknown vault output shape " + code);
    }

    /**
     * Classifies an inline datum by its decoded Plutus Data structure. {@code null} means the
     * output has no inline datum. The read is bounded ({@link PlutusDataReader}), so it is safe on
     * any public L1 content.
     */
    public static VaultOutputShape classify(byte[] inlineDatum) {
        if (!(PlutusDataReader.read(inlineDatum) instanceof PlutusDataReader.Constr constr)) {
            // Beyond the reader's bounds (or with undecodable fields), an outer constructor 0, in any encoding,
            // still marks a deposit attempt, which the observer records as malformed and never credits.
            return PlutusDataReader.outerConstructor(inlineDatum) == 0 ? DEPOSIT : OTHER;
        }
        List<Object> fields = constr.fields();
        if (constr.index() == 0) return DEPOSIT;
        if (constr.index() == 1) {
            return fields.size() == 1 && fields.getFirst() instanceof List<?> ids
                    && ids.size() <= MAX_CONTINUATION_CLAIMS && ids.stream().allMatch(VaultOutputShape::hash32)
                    ? CONTINUATION : OTHER;
        }
        if (constr.index() == 2) return fields.isEmpty() ? FLOOR_TOP_UP : OTHER;
        if (constr.index() == 3) {
            return fields.size() == 2 && hash32(fields.get(0)) && hash32(fields.get(1)) ? MIGRATION_IN : OTHER;
        }
        return OTHER;
    }

    /**
     * ADR-065 D4: classifies an inline datum of an output at the <b>open vault</b> address by its decoded Plutus Data.
     * Only the datum decides the shape; whether the output is accepted custody also depends on its value (a
     * lane-clean value for the lane its datum names), which {@link DepositAdmission} judges.
     */
    public static VaultOutputShape classifyOpen(byte[] inlineDatum) {
        if (!(PlutusDataReader.read(inlineDatum) instanceof PlutusDataReader.Constr constr)) {
            return PlutusDataReader.outerConstructor(inlineDatum) == 0 ? DEPOSIT : OTHER;
        }
        List<Object> fields = constr.fields();
        if (constr.index() == 0) return DEPOSIT;
        if (constr.index() == LANE_CONTINUATION_CONSTRUCTOR) {
            return fields.size() == 2 && hash32(fields.get(0)) && fields.get(1) instanceof List<?> ids
                    && ids.size() <= MAX_CONTINUATION_CLAIMS && ids.stream().allMatch(VaultOutputShape::hash32)
                    ? LANE_CONTINUATION : OTHER;
        }
        if (constr.index() == LANE_TOP_UP_CONSTRUCTOR) {
            return fields.size() == 1 && hash32(fields.getFirst()) ? LANE_TOP_UP : OTHER;
        }
        return OTHER;
    }

    private static boolean hash32(Object value) {
        return value instanceof byte[] bytes && bytes.length == 32;
    }

    /** The exact {@code FloorTopUpV1} datum: constructor 2 with no fields, definite form. */
    public static byte[] floorTopUpDatum() {
        return new byte[] {(byte) 0xd8, (byte) FLOOR_TOP_UP_CONSTRUCTOR_TAG, (byte) 0x80};
    }
}
