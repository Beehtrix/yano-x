package org.yanoproject.x.distribution;

import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.AppChainGateways;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/** ADR-059 D14: the outcome-proof route's query parameters bind through real HTTP. */
@QuarkusTest
@TestProfile(AppChainOutcomeRouteHttpTest.OpenProfile.class)
class AppChainOutcomeRouteHttpTest {
    private final List<String> calls = new ArrayList<>();

    public static class OpenProfile extends NoAutoStartTestProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("yano.app-chain.api.auth.enabled", "false");
            return overrides;
        }
    }

    @BeforeEach
    void installGateway() {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "chainId" -> "c1";
            case "tipHeight" -> 10L;
            case "oldestProvableHeight" -> 0L;
            case "stateCommitmentIdentity" -> Optional.empty();
            case "latestAnchorCommitment" -> Optional.of(new AppAnchorCommitment("c1", "script", 6,
                    new byte[32], new byte[32], "ab".repeat(32), 99));
            case "outcomeProof" -> {
                OptionalLong height = (OptionalLong) args[2];
                OptionalInt ordinal = (OptionalInt) args[3];
                calls.add(args[0] + "|" + java.util.HexFormat.of().formatHex((byte[]) args[1]) + "|"
                        + (height.isPresent() ? height.getAsLong() : "-") + "|"
                        + (ordinal.isPresent() ? ordinal.getAsInt() : "-") + "|" + args[4]);
                yield OutcomeProofLookup.of(height.isPresent()
                        ? OutcomeProofLookup.Status.STATE_PRUNED : OutcomeProofLookup.Status.NOT_INDEXED);
            }
            default -> {
                if (method.isDefault()) {
                    yield InvocationHandler.invokeDefault(proxy, method, args);
                }
                throw new UnsupportedOperationException(method.getName());
            }
        };
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{AppChainGateway.class}, handler);
        QuarkusMock.installMockForType(new AppChainGateways() {
            @Override
            public Optional<AppChainGateway> byId(String chainId) {
                return "c1".equals(chainId) ? Optional.of(gateway) : Optional.empty();
            }

            @Override
            public Collection<AppChainGateway> all() {
                return List.of(gateway);
            }
        }, AppChainGateways.class);
    }

    @Test
    void rootHeightRecordHeightAndOrdinalReachTheStore() {
        given().when().get("/api/v1/app-chain/chains/c1/outcomes/payments/0102/proof"
                        + "?rootHeight=5&recordHeight=3&ordinal=0")
                .then().statusCode(410).body("code", equalTo("STATE_PRUNED"));
        given().when().get("/api/v1/app-chain/chains/c1/outcomes/payments/0102/proof?anchored=true")
                .then().statusCode(404).body("code", equalTo("NOT_INDEXED"));
        given().when().get("/api/v1/app-chain/chains/c1/outcomes/payments/0102/proof")
                .then().statusCode(404);
        assertThat(calls).containsExactly("payments|0102|3|0|5", "payments|0102|-|-|6", "payments|0102|-|-|10");
    }
}
