package org.yanoproject.x.stdlib;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiException;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.roles.DomainActorRegistryComponent;
import org.yanoproject.x.roles.RoleAwareApprovalsComponent;
import org.yanoproject.x.roles.contracts.DirectRolePolicyV1;
import org.yanoproject.x.roles.contracts.RecordStatus;
import org.yanoproject.x.roles.contracts.RoleCommandResultV1;
import org.yanoproject.x.roles.contracts.RoleWorkflowResultCode;
import org.yanoproject.x.roles.contracts.RolePendingQueriesV1;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthenticatedMapDomainApiTest {
    private static final String CHAIN = "map-chain";
    private static final byte[] ROOT = filled(0x41);

    @Test
    void exposesBoundedMetadataAndExactEntryProofMaterial() {
        AuthenticatedMapContract.Genesis genesis = basicGenesis();
        byte[] key = "sku-1".getBytes(StandardCharsets.US_ASCII);
        AuthenticatedMapContract.Entry entry = AuthenticatedMapContract.Entry.active(
                1, new byte[0], "value".getBytes(StandardCharsets.US_ASCII), 2, 2);
        AuthenticatedMapDomainApi api = api((path, params) -> {
            if (AuthenticatedMapContract.CAPABILITIES_QUERY_PATH.equals(path)) {
                return AuthenticatedMapContract.encodeGenesis(genesis);
            }
            if (AuthenticatedMapContract.POINT_QUERY_PATH.equals(path)) {
                return AuthenticatedMapContract.encodePointResult(
                        new AuthenticatedMapContract.PointResult(42, ROOT,
                                "records", key,
                                AuthenticatedMapContract.PRESENCE_ACTIVE, entry));
            }
            throw new AssertionError(path);
        });

        String metadata = body(api.handle(request("authenticated-map-metadata",
                Map.of(), Map.of())));
        String point = body(api.handle(request("authenticated-map-entry",
                Map.of("collection", "records", "key", hex(key)), Map.of())));

        assertThat(api.routes()).extracting(route -> route.routeId()).contains(
                "authenticated-map-metadata", "authenticated-map-entry",
                "authenticated-map-direct-policy", "authenticated-map-pending-approvals",
                "get-actor", "get-proposal");
        assertThat(metadata).contains(
                "\"apiVersion\":\"authenticated-map-domain-v1\"",
                "\"profile\":\"mpf-blake2b256-v1\"",
                "\"id\":\"records\"", "\"governed\":false",
                "\"recordValue\":\""
                        + hex(AuthenticatedMapContract.genesisId(genesis)) + "\"");
        assertThat(point).contains("\"presence\":1", "\"revision\":1",
                "\"recordValue\":\"" + hex(AuthenticatedMapContract.encodeEntry(entry))
                        + "\"");
    }

    @Test
    void currentDirectPolicyCarriesPointerAndRejectsMixedRootResolution() {
        DirectRolePolicyV1 policy = new DirectRolePolicyV1(
                "issuer-write", 1, RecordStatus.ACTIVE, "issuer", 100);
        AuthenticatedMapDomainApi api = api((path, params) -> {
            if (path.endsWith("/" + RoleAwareApprovalsComponent
                    .QUERY_DIRECT_POLICY_CURRENT)) {
                return ByteBuffer.allocate(Long.BYTES).putLong(1).array();
            }
            if (path.endsWith("/" + RoleAwareApprovalsComponent.QUERY_DIRECT_POLICY)) {
                return policy.encode();
            }
            throw new AssertionError(path);
        });

        String body = body(api.handle(request("authenticated-map-direct-policy",
                Map.of("id", policy.policyId()), Map.of())));

        assertThat(body).contains("\"requiredRole\":\"issuer\"",
                "\"currentPointerProofKey\"", "\"currentPointerValue\"");

        AuthenticatedMapDomainApi mixed = apiWithResult((path, params) ->
                new AppQueryResult(CHAIN, AuthenticatedMapContract.STATE_MACHINE_ID, 42,
                        path.endsWith("-current") ? ROOT : filled(0x42),
                        path.endsWith("-current")
                                ? ByteBuffer.allocate(Long.BYTES).putLong(1).array()
                                : policy.encode()));
        assertThatThrownBy(() -> mixed.handle(request(
                "authenticated-map-direct-policy", Map.of("id", policy.policyId()), Map.of())))
                .isInstanceOfSatisfying(DomainApiException.class,
                        failure -> assertThat(failure.code())
                                .isEqualTo(DomainApiException.Code.FAILED));
    }

    @Test
    void pendingPageIsExplicitlyDerivedAndDoesNotClaimPageBytesAsLeafValue() {
        byte[] page = new RolePendingQueriesV1.ApprovalPage(List.of(
                new RolePendingQueriesV1.ApprovalEntry(
                        "proposal-a", 100, "release", "issuer-a")), "").encode();
        AuthenticatedMapDomainApi api = api((path, params) -> page);

        String body = body(api.handle(request("authenticated-map-pending-approvals",
                Map.of(), Map.of("limit", List.of("10")))));

        assertThat(body).contains(
                "\"verificationLevel\":\"DERIVED_FROM_PENDING_INDEX\"",
                "\"sourceIndexProofKey\"", "\"queryValue\":\"" + hex(page) + "\"")
                .doesNotContain("\"recordValue\"")
                .doesNotContain("\"proofKey\"");
    }

    private static AuthenticatedMapContract.Genesis basicGenesis() {
        return new AuthenticatedMapContract.Genesis(
                CHAIN, AuthenticatedMapContract.PROFILE_MPF_BLAKE2B256_V1,
                filled(1), filled(2), filled(3), filled(4), 16, 65_536,
                List.of(new AuthenticatedMapContract.CollectionDescriptor(
                        "records", AuthenticatedMapContract.AUTH_OPEN,
                        false, 64, 1024)), List.of(), List.of());
    }

    /** The outcome routes apply the same machine-identity gate as the other map routes before any lookup. */
    @Test
    void outcomeRoutesServeOnlyAChainRunningTheAuthenticatedMap() {
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        DomainQueryService otherMachine = new DomainQueryService() {
            @Override public List<String> chainIds() { return List.of(CHAIN); }
            @Override public AppQueryResult query(String chainId, String path, byte[] params) {
                return new AppQueryResult(CHAIN, "other-machine", 42, ROOT, new byte[0]);
            }
            @Override public org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup outcomeProof(
                    String chainId, String source, byte[] lookupKey, java.util.OptionalLong recordHeight,
                    java.util.OptionalInt ordinal, java.util.OptionalLong rootHeight) {
                lookups.incrementAndGet();
                return org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.of(
                        org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.Status.NOT_INDEXED);
            }
        };
        AuthenticatedMapDomainApi api = new AuthenticatedMapDomainApi(new DomainApiContext(Map.of(), otherMachine));

        assertThatThrownBy(() -> api.handle(request("authenticated-map-receipt",
                Map.of("message_id", "11".repeat(32)), Map.of())))
                .isInstanceOf(DomainApiException.class);
        assertThatThrownBy(() -> api.handle(request("authenticated-map-direct-consumption",
                Map.of("statement_digest", "12".repeat(32)), Map.of())))
                .isInstanceOf(DomainApiException.class);
        assertThat(lookups).hasValue(0);
    }

    private static AuthenticatedMapDomainApi api(Query query) {
        return apiWithResult((path, params) -> new AppQueryResult(
                CHAIN, AuthenticatedMapContract.STATE_MACHINE_ID, 42, ROOT,
                query.apply(path, params)));
    }

    /** ADR-071 D2: a role command's result is served as its component's outcome record, with the outcome proof. */
    @Test
    void commandResultIsTheComponentOutcomeRecordWithItsProof() {
        byte[] messageId = filled(0x52);
        var result = new RoleCommandResultV1(RoleCommandResultV1.KIND_POLICY_GOVERNANCE, "mutation-1",
                RoleWorkflowResultCode.ACCEPTED, 7, messageId, filled(0x53));
        var record = new OutcomeRecordV1(7, 0, RoleAwareApprovalsComponent.COMPONENT_ID, messageId, result.encode());
        List<String> asked = new java.util.ArrayList<>();
        DomainQueryService service = new DomainQueryService() {
            @Override public List<String> chainIds() { return List.of(CHAIN); }
            @Override public AppQueryResult query(String chainId, String path, byte[] params) {
                // The outcome routes first check that the chain runs the authenticated map.
                if (!AuthenticatedMapContract.CAPABILITIES_QUERY_PATH.equals(path)) throw new AssertionError(path);
                return new AppQueryResult(CHAIN, AuthenticatedMapContract.STATE_MACHINE_ID, 42, ROOT,
                        AuthenticatedMapContract.encodeGenesis(basicGenesis()));
            }
            @Override public OutcomeProofLookup outcomeProof(String chainId, String source, byte[] lookupKey,
                                                             OptionalLong recordHeight, OptionalInt ordinal,
                                                             OptionalLong rootHeight) {
                asked.add(source + "/" + hex(lookupKey));
                if (!source.equals(record.source()) || !Arrays.equals(lookupKey, messageId)) {
                    return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);
                }
                return OutcomeProofLookup.available(new OutcomeProof(record.encode(), 1, List.of(),
                        new byte[]{1}, 9, ROOT, new byte[]{2}));
            }
        };
        AuthenticatedMapDomainApi api = new AuthenticatedMapDomainApi(new DomainApiContext(Map.of(), service));

        String found = body(api.handle(request("authenticated-map-command-result",
                Map.of("component", RoleAwareApprovalsComponent.COMPONENT_ID, "message_id", hex(messageId)),
                Map.of())));
        assertThat(found).contains("\"source\":\"" + RoleAwareApprovalsComponent.COMPONENT_ID + "\"",
                "\"verificationLevel\":\"outcome-record\"", "\"recordCborHex\":\"" + hex(record.encode()) + "\"",
                "\"type\":\"command-result\"", "\"subjectId\":\"mutation-1\"", "\"appliedHeight\":7");
        var missing = api.handle(request("authenticated-map-command-result",
                Map.of("component", DomainActorRegistryComponent.COMPONENT_ID, "message_id", hex(messageId)),
                Map.of()));
        assertThat(missing.status()).isEqualTo(404);
        assertThat(asked).containsExactly(RoleAwareApprovalsComponent.COMPONENT_ID + "/" + hex(messageId),
                DomainActorRegistryComponent.COMPONENT_ID + "/" + hex(messageId));
        assertThatThrownBy(() -> api.handle(request("authenticated-map-command-result",
                Map.of("component", "other", "message_id", hex(messageId)), Map.of())))
                .isInstanceOf(DomainApiException.class);
    }

    private static AuthenticatedMapDomainApi apiWithResult(ResultQuery query) {
        DomainQueryService service = new DomainQueryService() {
            @Override public List<String> chainIds() { return List.of(CHAIN); }
            @Override public AppQueryResult query(String chainId, String path, byte[] params) {
                return query.apply(path, params);
            }
        };
        return new AuthenticatedMapDomainApi(new DomainApiContext(Map.of(), service));
    }

    private static DomainApiRequest request(
            String route, Map<String, String> path, Map<String, List<String>> query) {
        return new DomainApiRequest(route, DomainHttpMethod.GET, route,
                path, query, new byte[0]);
    }

    private static String body(org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse value) {
        assertThat(value.status()).isEqualTo(200);
        return new String(value.body(), StandardCharsets.UTF_8);
    }

    private static String hex(byte[] value) {
        return java.util.HexFormat.of().formatHex(value);
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    @FunctionalInterface private interface Query {
        byte[] apply(String path, byte[] params);
    }

    @FunctionalInterface private interface ResultQuery {
        AppQueryResult apply(String path, byte[] params);
    }
}
