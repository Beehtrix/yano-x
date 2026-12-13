package org.yanoproject.x.stdlib.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Admission;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.ExpiryDomain;
import org.yanoproject.x.roles.contracts.RoleWorkflowLimits;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract.MapActorAuthorizationV1;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 T9: the window id is the digest of the complete signed statement, never the caller's identifiers. Two
 * direct authorizations with the same actor and authorization id but different content are distinct ids in a
 * {@code HEIGHT} window whose expiry is the statement's {@code deadlineHeight}.
 */
class ReplayWindowStatementIdTest {
    private static final byte[] AUTHORIZATION_ID = new byte[32];

    @Test
    void statementsWithTheSameCallerIdentifiersAreDistinctIds() {
        MapActorAuthorizationV1 first = authorization(new byte[32], 100);
        byte[] otherAction = new byte[32];
        otherAction[0] = 1;
        MapActorAuthorizationV1 otherContent = authorization(otherAction, 100);
        MapActorAuthorizationV1 laterDeadline = authorization(new byte[32], 101);
        assertThat(otherContent.actorId()).isEqualTo(first.actorId());
        assertThat(otherContent.authorizationId()).isEqualTo(first.authorizationId());

        ReplayWindow window = ReplayWindow.of("map/".getBytes(StandardCharsets.US_ASCII), "direct",
                ExpiryDomain.HEIGHT, 1_000);
        Map<String, byte[]> entries = new HashMap<>();
        ReplayWindow.Store state = new ReplayWindow.Store() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return Optional.ofNullable(entries.get(HexFormat.of().formatHex(key)));
            }

            @Override
            public void put(byte[] key, byte[] value) {
                entries.put(HexFormat.of().formatHex(key), value);
            }

            @Override
            public void delete(byte[] key) {
                entries.remove(HexFormat.of().formatHex(key));
            }
        };

        ReplayWindow.BlockWork block = window.open(state, 50);
        for (MapActorAuthorizationV1 statement : List.of(first, otherContent, laterDeadline)) {
            assertThat(block.insert(statement.statementDigest(), statement.deadlineHeight()))
                    .isEqualTo(Admission.ADMITTED);
        }
        for (MapActorAuthorizationV1 statement : List.of(first, otherContent, laterDeadline)) {
            assertThat(block.insert(statement.statementDigest(), statement.deadlineHeight()))
                    .isEqualTo(Admission.REPLAYED);
        }
        block.close();
        assertThat(window.check(state, first.statementDigest(), first.deadlineHeight(), 100))
                .isEqualTo(Admission.REPLAYED);
        assertThat(window.check(state, first.statementDigest(), first.deadlineHeight(), 101))
                .isEqualTo(Admission.EXPIRED);
    }

    /**
     * ADR-071 T26 (entry gate of M4): the statement digest, the window id, covers {@code deadlineHeight}. A statement
     * re-signed with a later deadline is a distinct id, so it cannot extend or replace the consumed one: the consumed
     * id stays refused until its own deadline and then expires.
     */
    @Test
    void statementDigestCoversDeadlineHeight() {
        MapActorAuthorizationV1 consumed = authorization(new byte[32], 100);
        MapActorAuthorizationV1 resigned = authorization(new byte[32], 200);
        assertThat(resigned.statementDigest()).isNotEqualTo(consumed.statementDigest());
        assertThat(authorization(new byte[32], 100).statementDigest()).isEqualTo(consumed.statementDigest());

        ReplayWindow window = AuthenticatedMapContract.directAuthorizationWindow();
        Map<String, byte[]> entries = new HashMap<>();
        ReplayWindow.Store state = store(entries);
        ReplayWindow.BlockWork block = window.open(state, 50);
        assertThat(block.insert(consumed.statementDigest(), consumed.deadlineHeight())).isEqualTo(Admission.ADMITTED);
        block.close();

        assertThat(window.check(state, resigned.statementDigest(), resigned.deadlineHeight(), 60))
                .isEqualTo(Admission.ADMITTED);
        assertThat(window.check(state, consumed.statementDigest(), consumed.deadlineHeight(), 100))
                .isEqualTo(Admission.REPLAYED);
        assertThat(window.check(state, consumed.statementDigest(), consumed.deadlineHeight(), 101))
                .isEqualTo(Admission.EXPIRED);
    }

    /**
     * The direct window's span cap is the longest lifetime a direct authorization may have: a deadline at the cap is
     * admitted, one block past it is refused and not recorded.
     */
    @Test
    void directWindowCapsTheDeadlineAtTheLongestAuthorizationLifetime() {
        ReplayWindow window = AuthenticatedMapContract.directAuthorizationWindow();
        Map<String, byte[]> entries = new HashMap<>();
        ReplayWindow.Store state = store(entries);
        long now = 50;
        long cap = RoleWorkflowLimits.MAX_AUTHORIZATION_LIFETIME_BLOCKS;
        MapActorAuthorizationV1 atCap = authorization(new byte[32], now + cap);
        MapActorAuthorizationV1 pastCap = authorization(new byte[32], now + cap + 1);

        ReplayWindow.BlockWork block = window.open(state, now);
        assertThat(block.insert(pastCap.statementDigest(), pastCap.deadlineHeight())).isEqualTo(Admission.TOO_FAR);
        assertThat(block.insert(atCap.statementDigest(), atCap.deadlineHeight())).isEqualTo(Admission.ADMITTED);
        block.close();

        assertThat(window.check(state, pastCap.statementDigest(), pastCap.deadlineHeight(), now))
                .isEqualTo(Admission.TOO_FAR);
        assertThat(window.check(state, atCap.statementDigest(), atCap.deadlineHeight(), now))
                .isEqualTo(Admission.REPLAYED);
    }

    private static ReplayWindow.Store store(Map<String, byte[]> entries) {
        return new ReplayWindow.Store() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return Optional.ofNullable(entries.get(HexFormat.of().formatHex(key)));
            }

            @Override
            public void put(byte[] key, byte[] value) {
                entries.put(HexFormat.of().formatHex(key), value);
            }

            @Override
            public void delete(byte[] key) {
                entries.remove(HexFormat.of().formatHex(key));
            }
        };
    }

    private static MapActorAuthorizationV1 authorization(byte[] actionCommitment, long deadlineHeight) {
        return new MapActorAuthorizationV1(AUTHORIZATION_ID, "orders", new byte[32], actionCommitment, List.of(0),
                "review", 1, "actor", 1, "actor-key", new byte[32], 1, deadlineHeight,
                AuthenticatedMapAuthorizationContract.SIGNATURE_ED25519, new byte[64]);
    }
}
