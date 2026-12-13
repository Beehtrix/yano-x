package org.yanoproject.x.assets.onchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-065 D2 golden vectors for {@code laneId} and {@code OpenVaultId}, and both backends computing them.
 *
 * <p>The vectors were computed outside the code under test, by a standalone Python 3 script using only
 * {@code hashlib.blake2b(data, digest_size=32)} over hand-encoded canonical CBOR:
 * {@code laneId = blake2b-256("yano-asset-gateway-vault-v1\0" ‖ 83 5820 <domain> 82 581c <policy> 44 <name> 01)} and
 * {@code OpenVaultId = blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ 81 5820 <domain>)}, for the fixture
 * domain below, USDM ({@code 7a} × 28, "USDM") and EURM ({@code 7b} × 28, "EURM").
 */
class OpenVaultIdentifierTest extends OpenVaultTestBase {
    static final String DOMAIN_HEX = "d94251a85e277f2a29264089e933105f491f07a1280a6cc428e3f68878d424e1";
    static final String LANE_USDM = "46370e56ccbbbd7f6bd12827e8b5a0c0c1fcb537515cae5777d442b0b755f888";
    static final String DEDICATED_USDM = "3c51123af3ccb147be82618588c62ccc4bc138c593205f8c524d3933644bfbb5";
    static final String LANE_EURM = "c6a36e1296fc9c2c7a73d38bf34c4b81eacc13965bf1dbcfbb05291bb56a69fe";
    static final String OPEN_VAULT_ID = "c72f2f2255823ba43e01a977729bf7bbc62362ab08f8a37c37b787fca5288b2d";

    private static Hash32 golden(String hex) {
        return Hash32.of(HexFormat.of().parseHex(hex));
    }

    @Test
    void theVectorsUseTheFixtureDomain() {
        assertThat(HexFormat.of().formatHex(DOMAIN.bytes())).isEqualTo(DOMAIN_HEX);
    }

    @Test
    void theTestIdentifiersAreTheGoldenVectors() {
        assertThat(LANE_A_ID).isEqualTo(golden(LANE_USDM));
        assertThat(LANE_B_ID).isEqualTo(golden(LANE_EURM));
        assertThat(OPEN_ID).isEqualTo(golden(OPEN_VAULT_ID));
        // I50: the lane id (ordinal 1) is not the dedicated vault id (ordinal 0) of the same asset.
        assertThat(GatewayIds.vaultId(DOMAIN, LANE_A, 0)).isEqualTo(golden(DEDICATED_USDM)).isEqualTo(TOKEN_VAULT);
        assertThat(List.of(LANE_USDM, DEDICATED_USDM, LANE_EURM, OPEN_VAULT_ID)).doesNotHaveDuplicates();
    }

    /** Both backends compute the golden lane id: custody and continuation datums carry the literal bytes. */
    @Test
    void bothBackendsComputeTheGoldenLaneId() {
        OpenPayout payout = settle();
        payout.custodyLane = golden(LANE_USDM);
        payout.continuationDatum = laneContinuation(HexFormat.of().parseHex(LANE_USDM),
                payout.claims.stream().map(ClaimFx::id).toList());
        valid(payout.tx());
        OpenPayout dedicated = settle();
        dedicated.continuationDatum = laneContinuation(HexFormat.of().parseHex(DEDICATED_USDM),
                dedicated.claims.stream().map(ClaimFx::id).toList());
        invalid(dedicated.tx());
    }

    /** Both backends compute the golden OpenVaultId: a lovelace-only deposit's record is keyed under it. */
    @Test
    void bothBackendsComputeTheGoldenOpenVaultId() {
        for (RefundKind kind : RefundKind.values()) {
            OpenRefund refund = new OpenRefund();
            refund.kind = kind;
            refund.absent = kind == RefundKind.ABSENT;
            refund.deposit = lovelace(5_000_000);
            refund.depositLane = golden(OPEN_VAULT_ID);
            valid(refund.tx());
        }
    }
}
