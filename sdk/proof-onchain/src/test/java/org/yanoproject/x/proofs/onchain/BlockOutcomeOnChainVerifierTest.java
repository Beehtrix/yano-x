package org.yanoproject.x.proofs.onchain;

import com.fasterxml.jackson.databind.JsonNode;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxOutRef;
import org.julclang.testkit.ContractTest;
import org.julclang.testkit.JulcEval;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofSide;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;
import org.yanoproject.x.framework.api.appchain.effects.ListCommitment;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.anchorDatum;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.anchorParams;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.context;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.entryProof;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.filled;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.leafSuffix;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.outcomeClaim;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.path;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.singleLeafRoot;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.step;

/** ADR-071 T5: the outcome path on-chain, against the independent vectors and every binding it must enforce. */
class BlockOutcomeOnChainVerifierTest extends ContractTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final long HEIGHT = 41;
    private static final byte[] PAYMENTS = "payments".getBytes(StandardCharsets.UTF_8);

    private static JulcEval eval;

    @BeforeAll
    static void compile() {
        initCrypto();
        eval = JulcEval.forClass(BlockOutcomeOnChainVerifier.class);
    }

    /**
     * Conformance: the Java encoders reproduce every Python record, list root, path and entry, and the compiled
     * verifier accepts every record of every vector at its own height, source and lookup key.
     */
    @Test
    void everyIndependentVectorVerifiesInJavaAndInTheCompiledScript() {
        JsonNode vectors = EntryOnChainFixtures.vectors().path("outcomes");
        assertThat(vectors).hasSize(9);
        int records = 0;
        for (JsonNode vector : vectors) {
            long height = vector.path("height").asLong();
            byte[] value = HEX.parseHex(vector.path("entry").asText());
            byte[] key = HEX.parseHex(vector.path("entryKey").asText());
            byte[] root = HEX.parseHex(vector.path("singleLeafStateRoot").asText());
            assertThat(FinalizedBlockMessageRootIndex.blockKey(height)).isEqualTo(key);
            assertThat(singleLeafRoot(key, value)).isEqualTo(root);
            FinalizedBlockMessageRootIndex.BlockRecord entry = FinalizedBlockMessageRootIndex.decode(value);
            assertThat(entry.canonicalBytes()).isEqualTo(value);
            List<byte[]> hashes = new ArrayList<>();
            for (JsonNode record : vector.path("records")) {
                hashes.add(HEX.parseHex(record.path("hash").asText()));
            }
            assertThat(OutcomeKeys.outcomesRoot(hashes)).isEqualTo(entry.outcomesRoot())
                    .isEqualTo(HEX.parseHex(vector.path("outcomesRoot").asText()));
            assertThat(entry.outcomeCount()).isEqualTo(hashes.size());
            for (JsonNode record : vector.path("records")) {
                int ordinal = record.path("ordinal").asInt();
                byte[] source = record.path("source").asText().getBytes(StandardCharsets.UTF_8);
                byte[] lookupKey = HEX.parseHex(record.path("lookupKey").asText());
                byte[] body = HEX.parseHex(record.path("body").asText());
                OutcomeRecordV1 java = new OutcomeRecordV1(height, ordinal, record.path("source").asText(),
                        lookupKey, body);
                String name = vector.path("name").asText() + " #" + ordinal;
                assertThat(HEX.formatHex(java.encode())).as(name).isEqualTo(record.path("encoded").asText());
                assertThat(java.hash()).as(name).isEqualTo(hashes.get(ordinal));
                assertThat(BlockOutcomeOnChainVerifier.recordHash(height, ordinal, source, lookupKey, body))
                        .as(name).isEqualTo(hashes.get(ordinal));
                List<EffectProofStep> javaPath = OutcomeKeys.outcomeProof(hashes, ordinal);
                List<PlutusData> vectorPath = vectorPath(record.path("path"));
                assertThat(javaPath).as(name).hasSize(record.path("path").size());
                for (int level = 0; level < javaPath.size(); level++) {
                    JsonNode step = record.path("path").get(level);
                    assertThat(javaPath.get(level).side().ordinal()).as(name).isEqualTo(step.get(0).asInt());
                    assertThat(HEX.formatHex(javaPath.get(level).siblingHash())).as(name)
                            .isEqualTo(step.get(1).asText());
                }
                PlutusData claim = outcomeClaim(entryProof(value, leafSuffix(key), PlutusData.list()), height,
                        ordinal, source, lookupKey, body, vectorPath);
                assertThat(verify(claim, root, source, lookupKey)).as(name).isTrue();
                records++;
            }
        }
        assertThat(records).isEqualTo(74);
    }

    /** T5: pass-through steps are explicit, carry no sibling, and appear exactly where the count puts them. */
    @Test
    void passThroughStepsAreExplicitAndOnlyWhereTheCountPutsThem() {
        Block block = block(3);
        List<PlutusData> path = path(OutcomeKeys.outcomeProof(block.hashes(), 2));
        assertThat(path.getFirst()).isEqualTo(step(2, new byte[0]));
        assertThat(block.verify(2, path)).isTrue();
        // The message tree's rule (duplicate the last node) instead of the pass-through.
        List<PlutusData> duplicated = new ArrayList<>(path);
        duplicated.set(0, step(1, block.hashes().get(2)));
        assertThat(block.verify(2, duplicated)).isFalse();
        // A pass-through with a sibling, a dropped pass-through, and a pass-through where a sibling exists.
        List<PlutusData> withSibling = new ArrayList<>(path);
        withSibling.set(0, step(2, block.hashes().get(2)));
        assertThat(block.verify(2, withSibling)).isFalse();
        assertThat(block.verify(2, path.subList(1, path.size()))).isFalse();
        List<PlutusData> first = new ArrayList<>(path(OutcomeKeys.outcomeProof(block.hashes(), 0)));
        first.set(0, step(2, new byte[0]));
        assertThat(block.verify(0, first)).isFalse();
    }

    /** T5: the root is bound to the entry's count; another count, or a claim path for another count, fails. */
    @Test
    void theRootIsBoundToTheEntrysOutcomeCount() {
        Block block = block(5);
        List<PlutusData> path = path(OutcomeKeys.outcomeProof(block.hashes(), 4));
        assertThat(block.verify(4, path)).isTrue();
        for (int count : new int[] {4, 6, 8}) {
            Block wrongCount = block.withEntryCount(count);
            assertThat(wrongCount.verify(4, path)).as("entry count %d", count).isFalse();
        }
        // The same five leaves committed as a four-leaf list (the last dropped): the path for five does not fit it.
        Block four = block.withRoot(OutcomeKeys.outcomesRoot(block.hashes().subList(0, 4)), 4);
        assertThat(four.verify(3, path(OutcomeKeys.outcomeProof(block.hashes(), 3)))).isFalse();
        assertThat(four.verify(3, path(OutcomeKeys.outcomeProof(block.hashes().subList(0, 4), 3)))).isTrue();
    }

    /** T5: the domain is the outcome list's; the effects list's domain over the same leaves fails. */
    @Test
    void theRootIsBoundToTheOutcomeDomain() {
        Block block = block(4);
        List<PlutusData> path = path(OutcomeKeys.outcomeProof(block.hashes(), 1));
        assertThat(block.verify(1, path)).isTrue();
        for (String domain : List.of("yano:fx:list-root:v1", "yano:ox:list-root:v2")) {
            byte[] root = new ListCommitment(domain, OutcomeKeys.MAX_OUTCOMES_PER_BLOCK).root(block.hashes());
            assertThat(block.withRoot(root, 4).verify(1, path)).as(domain).isFalse();
        }
    }

    /** T5: every step's side is the one its position fixes; a swapped side fails at every level. */
    @Test
    void swappedSidesAreRejectedAtEveryLevel() {
        Block block = block(7);
        for (int ordinal = 0; ordinal < 7; ordinal++) {
            List<EffectProofStep> steps = OutcomeKeys.outcomeProof(block.hashes(), ordinal);
            assertThat(block.verify(ordinal, path(steps))).isTrue();
            for (int level = 0; level < steps.size(); level++) {
                EffectProofStep step = steps.get(level);
                if (step.side() == EffectProofSide.PASS_THROUGH) {
                    continue;
                }
                List<EffectProofStep> swapped = new ArrayList<>(steps);
                swapped.set(level, new EffectProofStep(step.side() == EffectProofSide.LEFT
                        ? EffectProofSide.RIGHT : EffectProofSide.LEFT, step.siblingHash()));
                assertThat(block.verify(ordinal, path(swapped))).as("ordinal %d level %d", ordinal, level)
                        .isFalse();
            }
        }
    }

    /** T5: a record with another source, lookup key, body, ordinal or height fails. */
    @Test
    void theRecordIsBoundToItsSourceKeyBodyOrdinalAndHeight() {
        Block block = block(3);
        List<PlutusData> path = path(OutcomeKeys.outcomeProof(block.hashes(), 1));
        byte[] lookupKey = Block.lookupKey(1);
        byte[] body = Block.body(1);
        assertThat(block.verify(1, PAYMENTS, lookupKey, body, HEIGHT, path, PAYMENTS, lookupKey)).isTrue();
        byte[] other = "composite.event-bindings".getBytes(StandardCharsets.UTF_8);
        // The caller expects another source: the record's own source does not match.
        assertThat(block.verify(1, PAYMENTS, lookupKey, body, HEIGHT, path, other, lookupKey)).isFalse();
        // The claim names the expected source, but the committed record has another.
        assertThat(block.verify(1, other, lookupKey, body, HEIGHT, path, other, lookupKey)).isFalse();
        byte[] otherKey = Block.lookupKey(2);
        assertThat(block.verify(1, PAYMENTS, lookupKey, body, HEIGHT, path, PAYMENTS, otherKey)).isFalse();
        assertThat(block.verify(1, PAYMENTS, otherKey, body, HEIGHT, path, PAYMENTS, otherKey)).isFalse();
        assertThat(block.verify(1, PAYMENTS, lookupKey, Block.body(2), HEIGHT, path, PAYMENTS, lookupKey)).isFalse();
        assertThat(block.verify(0, PAYMENTS, lookupKey, body, HEIGHT, path, PAYMENTS, lookupKey)).isFalse();
        // I11: the entry key comes from the claimed height, so the entry is not found at another height.
        assertThat(block.verify(1, PAYMENTS, lookupKey, body, HEIGHT + 1, path, PAYMENTS, lookupKey)).isFalse();
        assertThat(block.verify(1, PAYMENTS, lookupKey, body, HEIGHT - 1, path, PAYMENTS, lookupKey)).isFalse();
    }

    /** An empty block's entry (count 0, zero root) proves nothing; an ordinal past the count fails. */
    @Test
    void noRecordIsProvenPastTheCount() {
        Block empty = block(1).withRoot(new byte[32], 0);
        assertThat(empty.verify(0, List.of())).isFalse();
        Block one = block(1);
        assertThat(one.verify(0, List.of())).isTrue();
        assertThat(one.verify(1, PAYMENTS, Block.lookupKey(1), Block.body(1), HEIGHT, List.of(), PAYMENTS,
                Block.lookupKey(1))).isFalse();
    }

    /** The reference validator proves an outcome under a v1 and a v2 anchor datum, and fixes source and key. */
    @Test
    void theReferenceValidatorAcceptsUnderV1AndV2AnchorDatums() {
        Block block = block(5);
        int ordinal = 3;
        PlutusData claim = block.claim(ordinal, PAYMENTS, Block.lookupKey(ordinal), Block.body(ordinal), HEIGHT,
                path(OutcomeKeys.outcomeProof(block.hashes(), ordinal)));
        Program compiled = compileValidator(BlockOutcomeAnchorValidator.class).program();
        Program program = compiled.applyParams(anchorParams(PlutusData.bytes(PAYMENTS),
                PlutusData.bytes(Block.lookupKey(ordinal))));
        Program otherKey = compiled.applyParams(anchorParams(PlutusData.bytes(PAYMENTS),
                PlutusData.bytes(Block.lookupKey(1))));
        for (int version : List.of(1, 2)) {
            assertSuccess(evaluate(program, spend(anchorDatum(version, HEIGHT + 10, block.stateRoot()), claim)));
            byte[] otherRoot = block.stateRoot();
            otherRoot[0] ^= 1;
            assertFailure(evaluate(program, spend(anchorDatum(version, HEIGHT + 10, otherRoot), claim)));
            assertFailure(evaluate(otherKey, spend(anchorDatum(version, HEIGHT + 10, block.stateRoot()), claim)));
        }
        assertFailure(evaluate(program, spend(anchorDatum(3, HEIGHT + 10, block.stateRoot()), claim)));
    }

    private PlutusData spend(PlutusData anchorDatum, PlutusData claim) {
        return context(spendingContext(new TxOutRef(new TxId(filled(0x61, 32)), BigInteger.ZERO), PlutusData.UNIT),
                anchorDatum, claim);
    }

    private static boolean verify(PlutusData claim, byte[] root, byte[] source, byte[] lookupKey) {
        return eval.call("verifyAtRoot", claim, root, source, lookupKey).asBoolean();
    }

    private static List<PlutusData> vectorPath(JsonNode steps) {
        List<PlutusData> result = new ArrayList<>();
        for (JsonNode step : steps) {
            result.add(step(step.get(0).asLong(), HEX.parseHex(step.get(1).asText())));
        }
        return result;
    }

    private static Block block(int count) {
        List<byte[]> hashes = new ArrayList<>();
        for (int ordinal = 0; ordinal < count; ordinal++) {
            hashes.add(new OutcomeRecordV1(HEIGHT, ordinal, "payments", Block.lookupKey(ordinal),
                    Block.body(ordinal)).hash());
        }
        return new Block(hashes, OutcomeKeys.outcomesRoot(hashes), count);
    }

    /** Block {@link #HEIGHT}'s outcome list of payments receipts, its entry, and a one-leaf state holding it. */
    private record Block(List<byte[]> hashes, byte[] outcomesRoot, int entryCount) {
        static byte[] lookupKey(int ordinal) {
            return filled(0x50 + ordinal, 32);
        }

        static byte[] body(int ordinal) {
            return ("receipt-" + ordinal).getBytes(StandardCharsets.UTF_8);
        }

        Block withEntryCount(int count) {
            return new Block(hashes, outcomesRoot, count);
        }

        Block withRoot(byte[] root, int count) {
            return new Block(hashes, root, count);
        }

        byte[] entry() {
            return new FinalizedBlockMessageRootIndex.BlockRecord(filled(0x0a, 32), 2, outcomesRoot, entryCount,
                    1_700_000_041_000L, filled(0x0b, 32)).canonicalBytes();
        }

        byte[] stateRoot() {
            return singleLeafRoot(FinalizedBlockMessageRootIndex.blockKey(HEIGHT), entry());
        }

        PlutusData claim(int ordinal, byte[] source, byte[] lookupKey, byte[] body, long height,
                         List<PlutusData> path) {
            return outcomeClaim(entryProof(entry(), leafSuffix(FinalizedBlockMessageRootIndex.blockKey(HEIGHT)),
                    PlutusData.list()), height, ordinal, source, lookupKey, body, path);
        }

        boolean verify(int ordinal, List<PlutusData> path) {
            return verify(ordinal, PAYMENTS, lookupKey(ordinal), body(ordinal), HEIGHT, path, PAYMENTS,
                    lookupKey(ordinal));
        }

        boolean verify(int ordinal, byte[] source, byte[] lookupKey, byte[] body, long height, List<PlutusData> path,
                       byte[] expectedSource, byte[] expectedLookupKey) {
            return BlockOutcomeOnChainVerifierTest.verify(claim(ordinal, source, lookupKey, body, height, path),
                    stateRoot(), expectedSource, expectedLookupKey);
        }
    }
}
