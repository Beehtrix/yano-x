package org.yanoproject.x.assetpayments.contracts;

/**
 * ADR-065: the committed, read-only queries of the {@code asset-payments} ledger's open-vault state, in the style of
 * {@code SettlementQueries}. Each returns the exact stored record bytes, or an empty payload when the key is absent,
 * so a caller can verify them against the committed root with a state proof of the same key.
 *
 * <pre>
 * asset-payments/lanes            h''              -> ap/lanes               (PaymentsRecords.decodeLanes)
 * asset-payments/held             account_id(28)   -> ap/held/&lt;AccountId&gt;    (PaymentsRecords.decodeHeld)
 * asset-payments/lane-floor       lane_id(32)      -> ap/lane-floor/&lt;LaneId&gt; ([u64], PaymentsRecords.decodeAmount)
 * asset-payments/open-vault-gate  h''              -> ap/open-vault-gate     (PaymentsRecords.OpenVaultGateV1)
 * asset-payments/exit-mode        h''              -> ap/exit-mode           (PaymentsRecords.ExitModeV1); present
 *                                                     exactly when the ledger has recorded the exit-mode freeze
 * </pre>
 */
public final class OpenVaultQueries {
    public static final String LANES = "asset-payments/lanes";
    public static final String HELD = "asset-payments/held";
    public static final String LANE_FLOOR = "asset-payments/lane-floor";
    public static final String OPEN_VAULT_GATE = "asset-payments/open-vault-gate";
    public static final String EXIT_MODE = "asset-payments/exit-mode";

    private OpenVaultQueries() {
    }
}
