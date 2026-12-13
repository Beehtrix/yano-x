package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import org.julclang.clientlib.JulcScriptAdapter;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A_ID;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.DAY;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.HOUR;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.NOW_MS;

/**
 * The permissionless {@code EnterExitMode} (ADR-059 D8g §3): each trigger's transaction built from L1 outputs and
 * node proofs and evaluated against the applied {@code ExitModeThreadValidator}; its {@code EXIT} continuation then
 * carries the user exits of the open vault on both backends; and every trigger that does not hold is refused with
 * its reason before anything is built.
 */
class EnterExitModeTest {
    private static final byte[] HOLDER = "alice".getBytes(StandardCharsets.US_ASCII);

    // ------------------------------------------------------------------ (a) stale anchor

    @Test
    void aStaleAnchorEntersExitModeAndTheFrozenRootCarriesTheExitsOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            OpenVaultWorld world = new OpenVaultWorld(backend);
            ExitLeafV1 leaf = exitLeaf(world);
            ClaimLeafV1 reserved = world.claim(LANE_A, 6, 4);
            world.anchor(List.of(reserved), 1_001);
            world.reanchor(1_001, NOW_MS - OpenVaultWorld.HEARTBEAT);

            EnterExitMode.Built built = EnterExitMode.build(world.enterContext(NOW_MS),
                    new EnterExitMode.StaleAnchor(), world.evaluator());

            world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
            assertThat(built.transaction().getBody().getRequiredSigners()).isNullOrEmpty();
            assertThat(built.frozen()).isEqualTo(new ExitModeDatums.Exit(Hash32.of(world.state.root()), 1_001,
                    NOW_MS - OpenVaultWorld.HEARTBEAT));
            assertThat(ExitModeDatums.decodeExit(built.continuation().inlineDatum().orElseThrow()))
                    .contains(built.frozen());
            world.include(built);
            UserExits.Mode mode = UserExits.mode(world.exitMode);
            assertThat(mode.exit()).isTrue();

            // The frozen thread carries a balance exit and a claim exit, proved under the frozen root.
            StateProof.Source frozen = key -> Optional.of(world.state.proof(key));
            int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
            OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PayoutWorld.PARAMS), LANE_A,
                    HOLDER, leaf.holderKeyHash(), PayoutWorld.cat(new byte[] {0x60}, leaf.holderKeyHash()),
                    world.custody, world.shards[shard], world.mirrors[shard], frozen, 8, world.evaluator());
            world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
            PayoutTxBuilder.Context exitContext = new PayoutTxBuilder.Context(world.laneA, world.custody,
                    world.shards[6], world.exitMode, world.exitMode, List.of(world.vaultRef, world.shardRef),
                    new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS), PayoutWorld.NOW_SLOT,
                    PayoutWorld.NOW_SLOT + 600, PayoutWorld.PARAMS, 8);
            PayoutTxBuilder.Built claimExit = UserExits.exitClaim(exitContext, reserved, ClaimStatus.RESERVED, 0,
                    frozen, world.mirrors[6], NOW_MS, world.evaluator());
            world.evaluate(claimExit.transaction(), claimExit.cbor(), claimExit.resolvedInputs());
        }
    }

    /** The thread validator really runs: a continuation that freezes another height fails evaluation. */
    @Test
    void theScriptRejectsAContinuationThatFreezesAnythingElse() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        world.reanchor(1_001, NOW_MS - OpenVaultWorld.HEARTBEAT);
        EnterExitMode.Built built = EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.StaleAnchor(),
                world.evaluator());
        var tx = built.transaction();
        tx.getBody().getOutputs().getFirst().setInlineDatum(ConstrPlutusData.of(1,
                BytesPlutusData.of(world.state.root()), BigIntPlutusData.of(1_000),
                BigIntPlutusData.of(NOW_MS - OpenVaultWorld.HEARTBEAT)));
        assertThatThrownBy(() -> world.evaluate(tx, tx.serialize(), built.resolvedInputs()))
                .isInstanceOf(AssertionError.class).hasMessageContaining("phase-2 evaluation failed");
    }

    @Test
    void aFreshAnchorIsNotStale() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        world.reanchor(1_001, NOW_MS - OpenVaultWorld.HEARTBEAT + 1);
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.StaleAnchor(),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("not stale")
                .hasMessageContaining("72 h");
    }

    // ------------------------------------------------------------------ (b) censored request

    @Test
    void aCensoredForcedRequestEntersExitModeWhileTheAnchorIsFreshOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            OpenVaultWorld world = new OpenVaultWorld(backend);
            exitLeaf(world);
            ResolvedOutput request = request(world, 1, NOW_MS - OpenVaultWorld.FORCED_DEADLINE - HOUR);
            world.reanchor(1_001, NOW_MS - HOUR);

            EnterExitMode.Built built = EnterExitMode.build(world.enterContext(NOW_MS), censored(world, request),
                    world.evaluator());

            world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
            assertThat(built.transaction().getBody().getReferenceInputs())
                    .anyMatch(ref -> ref.getTransactionId().equals(request.outpoint().txIdHex()));
            world.include(built);
            int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
            OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PayoutWorld.PARAMS), LANE_A,
                    HOLDER, OpenVaultWorld.HOLDER_KEY, PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY),
                    world.custody, world.shards[shard], world.mirrors[shard], key -> Optional.of(
                            world.state.proof(key)), 8, world.evaluator());
            world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
        }
    }

    @Test
    void aProcessedOrUnexpiredRequestIsRefused() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        long posted = NOW_MS - OpenVaultWorld.FORCED_DEADLINE - HOUR;
        ResolvedOutput processed = request(world, 1, posted);
        ResolvedOutput recent = request(world, 2, NOW_MS - HOUR);
        Hash32 processedId = EnterExitMode.requestId(world.exitPins(PayoutWorld.EXIT_HASH), processed);
        world.state.put(world.exitPins(PayoutWorld.EXIT_HASH).forcedKey(processedId), new byte[] {(byte) 0x82, 0, 0});
        world.reanchor(1_001, NOW_MS - HOUR);
        EnterExitMode.Context context = world.enterContext(NOW_MS);

        // Recorded: no absence proof exists; a proof of another key is no proof of this one.
        assertThatThrownBy(() -> EnterExitMode.build(context, new EnterExitMode.CensoredRequest(processed,
                Optional.empty()), world.evaluator())).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("was processed");
        assertThatThrownBy(() -> EnterExitMode.build(context, new EnterExitMode.CensoredRequest(processed,
                Optional.of(world.state.absence(world.exitPins(PayoutWorld.EXIT_HASH).forcedKey(
                        Hash32.of(PayoutWorld.filled(32, 0x99)))))), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not of forced request");
        // Within its deadline.
        assertThatThrownBy(() -> EnterExitMode.build(context, censored(world, recent), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("within its deadline");
        // The anchor predates the deadline: the ledger had no anchored chance to record it.
        ResolvedOutput expired = request(world, 3, posted);
        world.reanchor(1_002, posted + OpenVaultWorld.FORCED_DEADLINE - 1);
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS), censored(world, expired),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("predates");
        // A look-alike at another address.
        ResolvedOutput elsewhere = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x79, 4), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(2_000_000), expired.assets(), expired.inlineDatum(), Optional.empty()));
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS), censored(world, elsewhere),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("inbox address");
    }

    // ------------------------------------------------------------------ (c) prolonged pause

    @Test
    void aProlongedPauseEntersExitModeOnBothBackends() throws Exception {
        for (OpenVaultBackend backend : OpenVaultBackend.values()) {
            for (DomainStatusV1.Status status : List.of(DomainStatusV1.Status.PAUSED, DomainStatusV1.Status.HALTED)) {
                OpenVaultWorld world = new OpenVaultWorld(backend);
                exitLeaf(world);
                world.state.put(PayoutWorld.STATUS_KEY, new DomainStatusV1(status, 900, NOW_MS - PayoutWorld.MAX_PAUSE,
                        PayoutWorld.EXIT_DELAY).encode());
                world.reanchor(1_001, NOW_MS - HOUR);

                EnterExitMode.Built built = EnterExitMode.build(world.enterContext(NOW_MS),
                        new EnterExitMode.ProlongedPause(Optional.of(world.state.proof(PayoutWorld.STATUS_KEY))),
                        world.evaluator());

                world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
                world.include(built);
                int shard = UserExits.balanceExitShard(world.pins, LANE_A, HOLDER);
                OpenVaultTxBuilder.Built balance = UserExits.balanceExit(world.openContext(PayoutWorld.PARAMS),
                        LANE_A, HOLDER, OpenVaultWorld.HOLDER_KEY, PayoutWorld.cat(new byte[] {0x60},
                                OpenVaultWorld.HOLDER_KEY), world.custody, world.shards[shard], world.mirrors[shard],
                        key -> Optional.of(world.state.proof(key)), 8, world.evaluator());
                world.evaluate(balance.transaction(), balance.cbor(), balance.resolvedInputs());
            }
        }
    }

    @Test
    void aShortPauseAnActiveDomainAndAProofOfAnotherRootAreRefused() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        world.state.put(PayoutWorld.STATUS_KEY, new DomainStatusV1(DomainStatusV1.Status.PAUSED, 900,
                NOW_MS - PayoutWorld.MAX_PAUSE + 1, PayoutWorld.EXIT_DELAY).encode());
        world.reanchor(1_001, NOW_MS - HOUR);
        StateProof shortPause = world.state.proof(PayoutWorld.STATUS_KEY);
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS),
                new EnterExitMode.ProlongedPause(Optional.of(shortPause)), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("becomes prolonged at");

        world.state.put(PayoutWorld.STATUS_KEY, new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 900,
                NOW_MS - 30 * DAY, PayoutWorld.EXIT_DELAY).encode());
        world.reanchor(1_002, NOW_MS - HOUR);
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.ProlongedPause(
                Optional.of(world.state.proof(PayoutWorld.STATUS_KEY))), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("ACTIVE");
        // The earlier PAUSED leaf is not under the live anchor's root.
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS),
                new EnterExitMode.ProlongedPause(Optional.of(shortPause)), world.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("ask another node");
    }

    // ------------------------------------------------------------------ the thread and the script

    @Test
    void exitModeIsTerminalAndTheThreadMustBeThePinnedOne() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        world.reanchor(1_001, NOW_MS - OpenVaultWorld.HEARTBEAT);
        EnterExitMode.Built built = EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.StaleAnchor(),
                world.evaluator());
        world.include(built);
        assertThatThrownBy(() -> EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.StaleAnchor(),
                world.evaluator())).isInstanceOf(UserExits.Refused.class).hasMessageContaining("already in exit mode");

        OpenVaultWorld other = new OpenVaultWorld(OpenVaultBackend.JULC);
        EnterExitMode.Context context = other.enterContext(NOW_MS);
        EnterExitMode.Context foreign = new EnterExitMode.Context(context.pins(), other.fee, context.anchor(),
                context.script(), context.scriptRefs(), context.funding(), context.validFromSlot(), context.ttlSlot(),
                context.validFromMs(), context.protocolParams());
        assertThatThrownBy(() -> EnterExitMode.build(foreign, new EnterExitMode.StaleAnchor(), other.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("not this domain's exit-mode thread");
        EnterExitMode.Context noAnchor = new EnterExitMode.Context(context.pins(), context.thread(), other.fee,
                context.script(), context.scriptRefs(), context.funding(), context.validFromSlot(), context.ttlSlot(),
                context.validFromMs(), context.protocolParams());
        assertThatThrownBy(() -> EnterExitMode.build(noAnchor, new EnterExitMode.StaleAnchor(), other.evaluator()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("pinned anchor");
    }

    /**
     * A NORMAL thread may carry other tokens (its bootstrap policy allows them): the EXIT continuation stays clean and
     * the other tokens go to the fee payer in an output of their own, so the transaction balances and passes.
     */
    @Test
    void otherTokensOnTheThreadGoToTheFeePayerAndTheContinuationStaysClean() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        world.reanchor(1_001, NOW_MS - OpenVaultWorld.HEARTBEAT);
        AssetId stray = AssetId.of(PayoutWorld.filled(28, 0x5a), new byte[] {9});
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>(world.exitMode.assets());
        assets.put(stray, BigInteger.valueOf(42));
        world.utxos.remove(world.exitMode.outpoint());
        world.exitMode = world.add(new ResolvedOutput(world.exitMode.outpoint(), world.exitMode.address(),
                world.exitMode.lovelace(), assets, world.exitMode.inlineDatum(), Optional.empty()));

        EnterExitMode.Built built = EnterExitMode.build(world.enterContext(NOW_MS), new EnterExitMode.StaleAnchor(),
                world.evaluator());

        world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
        assertThat(built.continuation().assets()).containsOnlyKeys(AssetId.of(PayoutWorld.EXIT_POLICY, new byte[0]));
        var carried = built.transaction().getBody().getOutputs().get(1);
        assertThat(SettleBodyCheck.addressBytes(carried)).isEqualTo(PayoutWorld.FEE_ADDRESS);
        assertThat(SettleBodyCheck.assets(carried)).containsEntry(stray, BigInteger.valueOf(42));
    }

    /** Without a reference script, the applied validator rides in the witness set, at its own real address. */
    @Test
    void theValidatorCanBeCarriedInTheWitnessSetAtItsRealAddress() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.JULC);
        world.reanchor(1_001, NOW_MS - OpenVaultWorld.HEARTBEAT);
        PlutusV3Script script = JulcScriptAdapter.fromProgram(OpenVaultWorld.exitModeProgram());
        byte[] realHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(OpenVaultWorld.exitModeProgram()));
        EnterExitMode.Pins pins = world.exitPins(realHash);
        ResolvedOutput thread = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x6e, 0), pins.threadAddress(),
                BigInteger.valueOf(2_000_000), PayoutWorld.assets(AssetId.of(PayoutWorld.EXIT_POLICY, new byte[0]), 1),
                Optional.of(new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}), Optional.empty()));
        EnterExitMode.Context context = new EnterExitMode.Context(pins, thread, world.anchor, Optional.of(script),
                List.of(), new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS),
                PayoutWorld.NOW_SLOT, PayoutWorld.NOW_SLOT + 600, NOW_MS, PayoutWorld.PARAMS);

        EnterExitMode.Built built = EnterExitMode.build(context, new EnterExitMode.StaleAnchor(), world.evaluator());

        world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
        assertThat(built.transaction().getWitnessSet().getPlutusV3Scripts()).hasSize(1);
        EnterExitMode.Context wrongScript = new EnterExitMode.Context(pins, thread, world.anchor,
                Optional.of(world.shardScript), List.of(), context.funding(), context.validFromSlot(),
                context.ttlSlot(), context.validFromMs(), context.protocolParams());
        assertThatThrownBy(() -> EnterExitMode.build(wrongScript, new EnterExitMode.StaleAnchor(), world.evaluator()))
                .isInstanceOf(PayoutTxBuilder.BuildException.class).hasMessageContaining("not the pinned");
    }

    // ------------------------------------------------------------------ helpers

    private static ExitLeafV1 exitLeaf(OpenVaultWorld world) {
        ExitLeafV1 leaf = new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        world.state.put(OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(OpenVaultWorld.EXIT_PREFIX,
                LANE_A_ID.bytes()), HOLDER), leaf.encode());
        return leaf;
    }

    /** A forced request (R1) at the inbox address, its token named by the request id, posted at {@code postedAtMs}. */
    private static ResolvedOutput request(OpenVaultWorld world, int seed, long postedAtMs) {
        Hash32 requestId = GatewayIds.forcedRequestId(Hash32.of(PayoutWorld.filled(32, 0x77)), seed);
        ConstrPlutusData datum = ConstrPlutusData.of(0, BytesPlutusData.of(PayoutWorld.filled(28, 0xa1)),
                BytesPlutusData.of(LANE_A_ID.bytes()), ConstrPlutusData.of(1),
                BytesPlutusData.of(PayoutWorld.cat(new byte[] {0x60}, PayoutWorld.filled(28, 0xa2))),
                BytesPlutusData.of(PayoutWorld.filled(28, 0xa3)), BigIntPlutusData.of(postedAtMs));
        TreeMap<AssetId, BigInteger> token = PayoutWorld.assets(AssetId.of(OpenVaultWorld.INBOX_POLICY,
                requestId.bytes()), 1);
        try {
            return world.add(new ResolvedOutput(PayoutWorld.outpoint(0x78, seed),
                    world.exitPins(PayoutWorld.EXIT_HASH).inboxAddress(), BigInteger.valueOf(2_000_000), token,
                    Optional.of(datum.serializeToBytes()), Optional.empty()));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static EnterExitMode.CensoredRequest censored(OpenVaultWorld world, ResolvedOutput request) {
        EnterExitMode.Pins pins = world.exitPins(PayoutWorld.EXIT_HASH);
        byte[] key = pins.forcedKey(EnterExitMode.requestId(pins, request));
        return new EnterExitMode.CensoredRequest(request, Optional.of(world.state.absence(key)));
    }
}
