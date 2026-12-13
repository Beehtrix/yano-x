package org.yanoproject.x.framework.rest;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRootV1;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR-059 D14 (R13, R28): the outcome-proof route's statuses. */
class AppChainOutcomeResourceTest {

    @Test
    void mapsEveryLookupStatus() {
        AppChainGateway gateway = gateway();
        var resource = new AppChainResource.ChainScopedResource(gateway);
        when(gateway.outcomeProof(eq("payments"), any(), eq(OptionalLong.empty()), eq(OptionalInt.empty()),
                anyLong())).thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED));
        assertThat(code(resource.outcomeProof("payments", "01", null, false, null, null))).isEqualTo(404);

        when(gateway.outcomeProof(eq("payments"), any(), eq(OptionalLong.of(3)), eq(OptionalInt.of(0)),
                anyLong())).thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.PRUNED));
        Response pruned = resource.outcomeProof("payments", "01", null, false, 3L, 0);
        assertThat(code(pruned)).isEqualTo(410);
        assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("PRUNED");

        when(gateway.outcomeProof(eq("late"), any(), any(), any(), anyLong()))
                .thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_IN_ROOT));
        assertThat(code(resource.outcomeProof("late", "01", 5L, false, null, null))).isEqualTo(409);

        when(gateway.outcomeProof(eq("broken"), any(), any(), any(), anyLong()))
                .thenThrow(new IllegalStateException("leaf without rows"));
        Response integrity = resource.outcomeProof("broken", "01", null, false, null, null);
        assertThat(code(integrity)).isEqualTo(500);
        assertThat(((Map<?, ?>) integrity.getEntity()).get("code")).isEqualTo("INTEGRITY");
    }

    @Test
    void refusesInvalidRequestsAndMapsTheStoresRootStatuses() {
        AppChainGateway gateway = gateway();
        var resource = new AppChainResource.ChainScopedResource(gateway);
        assertThat(code(resource.outcomeProof("payments", "zz", null, false, null, null))).isEqualTo(400);
        assertThat(code(resource.outcomeProof("payments", "", null, false, null, null))).isEqualTo(400);
        assertThat(code(resource.outcomeProof("payments", "01", null, false, 3L, null))).isEqualTo(400);
        assertThat(code(resource.outcomeProof("payments", "01", 5L, true, null, null))).isEqualTo(400);
        when(gateway.outcomeProof(eq("payments"), any(), any(), any(), eq(99L)))
                .thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.NO_ROOT));
        assertThat(code(resource.outcomeProof("payments", "01", 99L, false, null, null))).isEqualTo(400);
        when(gateway.outcomeProof(eq("payments"), any(), any(), any(), eq(5L)))
                .thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.STATE_PRUNED));
        Response pruned = resource.outcomeProof("payments", "01", 5L, false, null, null);
        assertThat(code(pruned)).isEqualTo(410);
        assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("STATE_PRUNED");
        assertThat(code(resource.outcomeProof("payments", "01", null, true, null, null))).isEqualTo(404);
    }

    @Test
    void returnsTheProofWithItsAnchorReference() {
        AppChainGateway gateway = gateway();
        var resource = new AppChainResource.ChainScopedResource(gateway);
        when(gateway.latestAnchorCommitment()).thenReturn(Optional.of(new AppAnchorCommitment("chain", "script", 7,
                new byte[32], new byte[32], "aa".repeat(32), 100)));
        OutcomeRecordV1 record = new OutcomeRecordV1(4, 0, "payments", new byte[]{1}, new byte[]{2});
        byte[] root = OutcomeKeys.outcomesRoot(List.of(record.hash()));
        OutcomeProof proof = new OutcomeProof(record.encode(), 1, List.of(),
                new OutcomeRootV1(root, 1, 9).encode(), OutcomeKeys.rootKey(4), 7, new byte[32], new byte[]{1});
        when(gateway.outcomeProof(eq("payments"), any(), any(), any(), eq(7L)))
                .thenReturn(OutcomeProofLookup.available(proof));
        Response response = resource.outcomeProof("payments", "01", null, true, null, null);
        assertThat(code(response)).isEqualTo(200);
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertThat(body.get("height")).isEqualTo(4L);
        assertThat(body.get("stateHeight")).isEqualTo(7L);
        assertThat(((Map<?, ?>) body.get("anchor")).get("anchoredHeight")).isEqualTo(7L);
    }

    private static AppChainGateway gateway() {
        AppChainGateway gateway = mock(AppChainGateway.class);
        when(gateway.chainId()).thenReturn("chain");
        when(gateway.tipHeight()).thenReturn(10L);
        when(gateway.oldestProvableHeight()).thenReturn(0L);
        when(gateway.latestAnchorCommitment()).thenReturn(Optional.empty());
        when(gateway.stateCommitmentIdentity()).thenReturn(Optional.empty());
        return gateway;
    }

    private static int code(Response response) {
        return response.getStatus();
    }
}
