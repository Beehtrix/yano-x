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
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.proofs.MpfNormalizedProof;
import org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.EntryChain;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.anchorDatum;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.anchorParams;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.context;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.entryProof;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.filled;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.historicalClaim;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.singleLeafRoot;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.stateProof;

/**
 * ADR-071 T6: a key's value at a past height H, proven on-chain through {@code entry(H+1)} under the anchored root.
 *
 * <p>The chain ({@link EntryChain}) is anchored at {@link #ANCHOR} while the tip is at {@link #TIP}, so the anchor
 * and tip roots differ. Each trie version is replayed from genesis, as a node that holds that version has it.</p>
 */
class HistoricalStateOnChainVerifierTest extends ContractTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final int FILLERS = 400;
    private static final int ANCHOR = 8;
    private static final int TIP = 12;
    private static final int H = 3;

    private static JulcEval eval;
    private static MpfTestTrie anchorVersion;
    private static MpfTestTrie tipVersion;
    private static MpfTestTrie versionH;

    @BeforeAll
    static void chain() {
        initCrypto();
        eval = JulcEval.forClass(HistoricalStateOnChainVerifier.class);
        anchorVersion = EntryChain.at(ANCHOR, FILLERS);
        tipVersion = EntryChain.at(TIP, FILLERS);
        versionH = EntryChain.at(H, FILLERS);
    }

    /** Conformance: every Python vector's entry decodes in Java and proves its balance through the compiled script. */
    @Test
    void everyIndependentVectorVerifiesInJavaAndInTheCompiledScript() {
        JsonNode vectors = EntryOnChainFixtures.vectors().path("historical");
        assertThat(vectors).hasSize(6);
        for (JsonNode vector : vectors) {
            String name = vector.path("name").asText();
            long height = vector.path("height").asLong();
            byte[] stateKey = HEX.parseHex(vector.path("stateKey").asText());
            byte[] stateValue = HEX.parseHex(vector.path("stateValue").asText());
            byte[] stateRoot = HEX.parseHex(vector.path("stateRootAtHeight").asText());
            byte[] nextKey = HEX.parseHex(vector.path("nextEntryKey").asText());
            byte[] nextEntry = HEX.parseHex(vector.path("nextEntry").asText());
            byte[] anchored = HEX.parseHex(vector.path("anchoredRoot").asText());
            assertThat(FinalizedBlockMessageRootIndex.blockKey(height + 1)).as(name).isEqualTo(nextKey);
            assertThat(FinalizedBlockMessageRootIndex.decode(nextEntry).parentStateRoot()).as(name)
                    .isEqualTo(stateRoot);
            assertThat(FinalizedBlockMessageRootIndex.decode(nextEntry).canonicalBytes()).isEqualTo(nextEntry);
            assertThat(singleLeafRoot(stateKey, stateValue)).as(name).isEqualTo(stateRoot);
            assertThat(singleLeafRoot(nextKey, nextEntry)).as(name).isEqualTo(anchored);
            PlutusData claim = historicalClaim(
                    entryProof(nextEntry, HEX.parseHex(vector.path("nextEntryLeafSuffix").asText()), PlutusData.list()),
                    height, PlutusData.constr(0, PlutusData.bytes(stateKey), PlutusData.bytes(stateValue),
                            PlutusData.bytes(HEX.parseHex(vector.path("stateLeafSuffix").asText())),
                            PlutusData.list()));
            assertThat(inclusion(claim, anchored)).as(name).isTrue();
            assertThat(eval.call("stateRootAt", entryProof(nextEntry,
                    HEX.parseHex(vector.path("nextEntryLeafSuffix").asText()), PlutusData.list()),
                    BigInteger.valueOf(height), anchored).asByteString()).as(name).isEqualTo(stateRoot);
        }
    }

    /**
     * T6 (r4): with distinct anchor and tip roots, the {@code entry(H+1)} path generated from the anchor's trie
     * version verifies against the anchor root; the path generated from the tip is rejected against it.
     */
    @Test
    void theEntryPathMustComeFromTheAnchorsTrieVersion() {
        assertThat(anchorVersion.root()).isNotEqualTo(tipVersion.root());
        byte[] nextKey = FinalizedBlockMessageRootIndex.blockKey(H + 1);
        MpfNormalizedProof fromAnchor = anchorVersion.inclusion(nextKey);
        MpfNormalizedProof fromTip = tipVersion.inclusion(nextKey);
        assertThat(fromAnchor.value()).as("the entry never changes").isEqualTo(fromTip.value());
        PlutusData balance = stateProof(versionH.inclusion(EntryChain.ALICE));

        assertThat(inclusion(historicalClaim(entryProof(fromAnchor), H, balance), anchorVersion.root())).isTrue();
        assertThat(inclusion(historicalClaim(entryProof(fromTip), H, balance), anchorVersion.root())).isFalse();
        // Each path verifies against the root of the version it came from.
        assertThat(inclusion(historicalClaim(entryProof(fromTip), H, balance), tipVersion.root())).isTrue();
    }

    /** T6: the balance at H is the one block H left, not the anchored or current one. */
    @Test
    void provesTheBalanceAtHeightH() {
        PlutusData next = entryProof(anchorVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(H + 1)));
        MpfNormalizedProof atH = versionH.inclusion(EntryChain.ALICE);
        assertThat(atH.value()).isEqualTo(EntryChain.balance(1000 + H));
        assertThat(inclusion(historicalClaim(next, H, stateProof(atH)), anchorVersion.root())).isTrue();
        // The anchored and the current balances, proven under their own versions, are not the balance at H.
        for (MpfTestTrie later : List.of(anchorVersion, tipVersion)) {
            assertThat(inclusion(historicalClaim(next, H, stateProof(later.inclusion(EntryChain.ALICE))),
                    anchorVersion.root())).isFalse();
        }
    }

    /** T6 negatives: {@code entry(H)} in place of {@code entry(H+1)}, and wrong heights. */
    @Test
    void refusesTheWrongEntryAndTheWrongHeight() {
        PlutusData balance = stateProof(versionH.inclusion(EntryChain.ALICE));
        PlutusData entryH = entryProof(anchorVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(H)));
        PlutusData entryNext = entryProof(anchorVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(H + 1)));
        byte[] root = anchorVersion.root();
        assertThat(inclusion(historicalClaim(entryNext, H, balance), root)).isTrue();
        // entry(H) at the claimed height H: the key is derived from H + 1, so entry(H) is not found there.
        assertThat(inclusion(historicalClaim(entryH, H, balance), root)).isFalse();
        // entry(H) read as the proof for H - 1: its parent is stateRoot(H - 1), where the balance differs.
        assertThat(inclusion(historicalClaim(entryH, H - 1, balance), root)).isFalse();
        // Wrong heights for entry(H + 1).
        assertThat(inclusion(historicalClaim(entryNext, H + 1, balance), root)).isFalse();
        assertThat(inclusion(historicalClaim(entryNext, H - 1, balance), root)).isFalse();
        for (long height : new long[] {-1, Long.MAX_VALUE}) {
            assertThat(inclusion(historicalClaim(entryNext, height, balance), root)).as("height %d", height)
                    .isFalse();
        }
        // A height at or past the anchor has no entry(H + 1) under the anchored root.
        PlutusData tipEntry = entryProof(tipVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(ANCHOR + 1)));
        PlutusData atAnchor = stateProof(anchorVersion.inclusion(EntryChain.ALICE));
        assertThat(inclusion(historicalClaim(tipEntry, ANCHOR, atAnchor), root)).isFalse();
        assertThat(inclusion(historicalClaim(tipEntry, ANCHOR, atAnchor), tipVersion.root())).isTrue();
    }

    /** Absence at H, inclusion once created, and the genesis state at H = 0 through {@code entry(1)}. */
    @Test
    void provesAbsenceAndTheGenesisState() {
        byte[] root = anchorVersion.root();
        int before = EntryChain.BOB_CREATED - 1;
        PlutusData next = entryProof(anchorVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(before + 1)));
        MpfTestTrie versionBefore = EntryChain.at(before, FILLERS);
        PlutusData absent = MpfTestTrie.absenceData(versionBefore.absence(EntryChain.BOB));
        assertThat(eval.call("verifyAbsenceAtRoot", historicalClaim(next, before, absent), root).asBoolean())
                .isTrue();
        MpfTestTrie versionCreated = EntryChain.at(EntryChain.BOB_CREATED, FILLERS);
        PlutusData created = entryProof(anchorVersion.inclusion(
                FinalizedBlockMessageRootIndex.blockKey(EntryChain.BOB_CREATED + 1)));
        assertThat(inclusion(historicalClaim(created, EntryChain.BOB_CREATED,
                stateProof(versionCreated.inclusion(EntryChain.BOB))), root)).isTrue();
        // Bob's absence proven at a height where he exists fails.
        assertThat(eval.call("verifyAbsenceAtRoot", historicalClaim(created, EntryChain.BOB_CREATED, absent), root)
                .asBoolean()).isFalse();

        MpfTestTrie genesis = EntryChain.at(0, FILLERS);
        PlutusData first = entryProof(anchorVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(1)));
        byte[] filler = MpfTestTrie.key("filler/", 17);
        assertThat(inclusion(historicalClaim(first, 0, stateProof(genesis.inclusion(filler))), root)).isTrue();
        assertThat(eval.call("verifyAbsenceAtRoot", historicalClaim(first, 0,
                MpfTestTrie.absenceData(genesis.absence(EntryChain.ALICE))), root).asBoolean()).isTrue();
    }

    /** The reference validator proves a balance at H under a v1 and a v2 anchor datum, for its fixed key only. */
    @Test
    void theReferenceValidatorAcceptsUnderV1AndV2AnchorDatums() {
        PlutusData claim = historicalClaim(
                entryProof(anchorVersion.inclusion(FinalizedBlockMessageRootIndex.blockKey(H + 1))), H,
                stateProof(versionH.inclusion(EntryChain.ALICE)));
        Program compiled = compileValidator(HistoricalStateAnchorValidator.class).program();
        Program program = compiled.applyParams(anchorParams(PlutusData.bytes(EntryChain.ALICE)));
        Program otherKey = compiled.applyParams(anchorParams(PlutusData.bytes(EntryChain.BOB)));
        for (int version : List.of(1, 2)) {
            assertSuccess(evaluate(program, spend(anchorDatum(version, ANCHOR, anchorVersion.root()), claim)));
            assertFailure(evaluate(program, spend(anchorDatum(version, TIP, tipVersion.root()), claim)));
            assertFailure(evaluate(otherKey, spend(anchorDatum(version, ANCHOR, anchorVersion.root()), claim)));
        }
        assertFailure(evaluate(program, spend(anchorDatum(3, ANCHOR, anchorVersion.root()), claim)));
    }

    private PlutusData spend(PlutusData anchorDatum, PlutusData claim) {
        return context(spendingContext(new TxOutRef(new TxId(filled(0x61, 32)), BigInteger.ZERO), PlutusData.UNIT),
                anchorDatum, claim);
    }

    private static boolean inclusion(PlutusData claim, byte[] anchoredRoot) {
        return eval.call("verifyInclusionAtRoot", claim, anchoredRoot).asBoolean();
    }
}
