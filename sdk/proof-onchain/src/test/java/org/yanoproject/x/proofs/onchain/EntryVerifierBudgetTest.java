package org.yanoproject.x.proofs.onchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.julclang.compiler.CompileResult;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.cbor.PlutusDataCborEncoder;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxOutRef;
import org.julclang.testkit.ContractTest;
import org.julclang.vm.EvalResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.proofs.MpfNormalizedProof;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.MAX_TX_BYTES;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.MAX_TX_CPU;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.MAX_TX_MEM;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.anchorDatum;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.anchorParams;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.context;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.entryProof;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.filled;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.historicalClaim;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.outcomeClaim;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.path;
import static org.yanoproject.x.proofs.onchain.EntryOnChainFixtures.stateProof;

/**
 * ADR-071 T14: the budgets of D11's three on-chain verifiers, each through its reference validator with a v1 and a
 * v2 anchor datum read by {@code acceptedAnchorState}, under the Conway mainnet {@code maxTxExecutionUnits}
 * (10,000,000,000 steps, 16,500,000 memory).
 *
 * <p>The state is {@value #ACCOUNTS} account keys plus one entry per block for {@value #ANCHOR} blocks, so every
 * MPF path has the depth of a populated trie. The message and outcome blocks hold {@value #LEAVES} leaves each
 * (12-level paths) and the last leaf is proven. Each case prints a {@code BUDGET|} line.</p>
 */
class EntryVerifierBudgetTest extends ContractTest {
    static final int ACCOUNTS = 20_000;
    static final int ANCHOR = 32;
    static final int LEAVES = 4_096;
    static final int BLOCK = 20;
    static final int RECEIPT_BYTES = 300;
    static final byte[] ALICE = "account/alice".getBytes(StandardCharsets.US_ASCII);
    static final byte[] PAYMENTS = "payments".getBytes(StandardCharsets.UTF_8);

    private static MpfTestTrie anchored;
    private static MpfTestTrie atBlockBefore;
    private static List<byte[]> messageIds;
    private static List<byte[]> outcomeHashes;
    private static byte[] lastLookupKey;
    private static byte[] lastBody;

    @BeforeAll
    static void state() {
        initCrypto();
        messageIds = new ArrayList<>();
        outcomeHashes = new ArrayList<>();
        for (int i = 0; i < LEAVES; i++) {
            messageIds.add(Blake2bUtil.blake2bHash256(("message-" + i).getBytes(StandardCharsets.US_ASCII)));
            byte[] lookupKey = Blake2bUtil.blake2bHash256(("intent-" + i).getBytes(StandardCharsets.US_ASCII));
            byte[] body = filled(i % 251, RECEIPT_BYTES);
            outcomeHashes.add(new OutcomeRecordV1(BLOCK, i, "payments", lookupKey, body).hash());
            lastLookupKey = lookupKey;
            lastBody = body;
        }
        anchored = chain(ANCHOR);
        atBlockBefore = chain(BLOCK - 1);
    }

    /** Blocks {@code 1..height} over {@value #ACCOUNTS} accounts; block {@value #BLOCK} is the large block. */
    private static MpfTestTrie chain(int height) {
        MpfTestTrie trie = MpfTestTrie.of("account/", ACCOUNTS);
        for (int h = 1; h <= height; h++) {
            byte[] parent = trie.root();
            trie.put(ALICE, EntryOnChainFixtures.EntryChain.balance(1000 + h));
            boolean large = h == BLOCK;
            byte[] entry = new FinalizedBlockMessageRootIndex.BlockRecord(
                    large ? messagesRoot(messageIds) : Blake2bUtil.blake2bHash256(new byte[] {(byte) h}),
                    large ? LEAVES : 1, large ? OutcomeKeys.outcomesRoot(outcomeHashes) : new byte[32],
                    large ? LEAVES : 0, 1_700_000_000_000L + h * 1_000L, parent).canonicalBytes();
            trie.put(FinalizedBlockMessageRootIndex.blockKey(h), entry);
        }
        return trie;
    }

    @Test
    void everyVerifierFitsTheTransactionLimitsUnderV1AndV2Datums() {
        MpfNormalizedProof entry = anchored.inclusion(FinalizedBlockMessageRootIndex.blockKey(BLOCK));
        int last = LEAVES - 1;

        PlutusData messageClaim = PlutusData.constr(0, entryProof(entry), PlutusData.integer(BLOCK),
                PlutusData.bytes(messageIds.get(last)), PlutusData.integer(last),
                PlutusData.list(messagePath(messageIds, last).toArray(PlutusData[]::new)));
        measure("message-root", compileValidator(BlockMessageRootAnchorValidator.class), anchorParams(),
                messageClaim, true);

        PlutusData outcomeClaim = outcomeClaim(entryProof(entry), BLOCK, last, PAYMENTS, lastLookupKey, lastBody,
                path(OutcomeKeys.outcomeProof(outcomeHashes, last)));
        measure("outcome", compileValidator(BlockOutcomeAnchorValidator.class),
                anchorParams(PlutusData.bytes(PAYMENTS), PlutusData.bytes(lastLookupKey)), outcomeClaim, true);

        PlutusData historicalClaim = historicalClaim(entryProof(entry), BLOCK - 1,
                stateProof(atBlockBefore.inclusion(ALICE)));
        measure("historical-state", compileValidator(HistoricalStateAnchorValidator.class),
                anchorParams(PlutusData.bytes(ALICE)), historicalClaim, true);
    }

    /**
     * The largest outcome body (16,384 bytes) still fits the execution units, but its redeemer alone exceeds the
     * 16,384-byte transaction size, so a validator that acts on such a record must take a hash of the body instead.
     */
    @Test
    void theLargestOutcomeBodyFitsTheUnitsButNotTheTransactionSize() {
        byte[] body = filled(0x7f, OutcomeKeys.MAX_BODY_BYTES);
        byte[] lookupKey = filled(0x42, 32);
        List<byte[]> hashes = List.of(new OutcomeRecordV1(ANCHOR + 1, 0, "payments", lookupKey, body).hash());
        MpfTestTrie trie = chain(ANCHOR);
        byte[] entryValue = new FinalizedBlockMessageRootIndex.BlockRecord(new byte[32], 1,
                OutcomeKeys.outcomesRoot(hashes), 1, 1_700_000_100_000L, trie.root()).canonicalBytes();
        trie.put(FinalizedBlockMessageRootIndex.blockKey(ANCHOR + 1), entryValue);
        PlutusData claim = outcomeClaim(entryProof(trie.inclusion(FinalizedBlockMessageRootIndex.blockKey(
                ANCHOR + 1))), ANCHOR + 1, 0, PAYMENTS, lookupKey, body, List.of());
        Program program = compileValidator(BlockOutcomeAnchorValidator.class).program().applyParams(
                anchorParams(PlutusData.bytes(PAYMENTS), PlutusData.bytes(lookupKey)));
        EvalResult result = evaluate(program, spend(anchorDatum(2, ANCHOR + 1, trie.root()), claim));
        assertSuccess(result);
        assertThat(result.budgetConsumed().cpuSteps()).isLessThanOrEqualTo(MAX_TX_CPU);
        assertThat(result.budgetConsumed().memoryUnits()).isLessThanOrEqualTo(MAX_TX_MEM);
        int redeemerBytes = PlutusDataCborEncoder.encode(claim).length;
        assertThat(redeemerBytes).isGreaterThan((int) MAX_TX_BYTES);
        report("outcome-max-body", 2, result, -1, redeemerBytes);
    }

    private void measure(String name, CompileResult compiled, PlutusData[] params, PlutusData claim,
                         boolean fitsSize) {
        Program program = compiled.program().applyParams(params);
        int redeemerBytes = PlutusDataCborEncoder.encode(claim).length;
        for (int version : List.of(1, 2)) {
            EvalResult result = evaluate(program, spend(anchorDatum(version, ANCHOR, anchored.root()), claim));
            assertSuccess(result);
            assertThat(result.budgetConsumed().cpuSteps()).as("%s v%d steps", name, version)
                    .isLessThanOrEqualTo(MAX_TX_CPU);
            assertThat(result.budgetConsumed().memoryUnits()).as("%s v%d memory", name, version)
                    .isLessThanOrEqualTo(MAX_TX_MEM);
            report(name, version, result, compiled.scriptSizeBytes(), redeemerBytes);
        }
        if (fitsSize) {
            assertThat(redeemerBytes).as("%s redeemer bytes", name).isLessThan((int) MAX_TX_BYTES / 2);
        }
    }

    private static void report(String name, int version, EvalResult result, int scriptBytes, int redeemerBytes) {
        long cpu = result.budgetConsumed().cpuSteps();
        long mem = result.budgetConsumed().memoryUnits();
        System.out.printf("BUDGET|%s|datum v%d|cpu %d (%.1f%%)|mem %d (%.1f%%)|script %d bytes|redeemer %d bytes%n",
                name, version, cpu, 100.0 * cpu / MAX_TX_CPU, mem, 100.0 * mem / MAX_TX_MEM, scriptBytes,
                redeemerBytes);
    }

    private PlutusData spend(PlutusData anchorDatum, PlutusData claim) {
        return context(spendingContext(new TxOutRef(new TxId(filled(0x61, 32)), BigInteger.ZERO), PlutusData.UNIT),
                anchorDatum, claim);
    }

    /** The header's message tree: an odd level duplicates its last node. */
    private static byte[] messagesRoot(List<byte[]> ids) {
        List<byte[]> level = new ArrayList<>(ids);
        while (level.size() > 1) {
            level = nextLevel(level);
        }
        return level.getFirst();
    }

    private static List<PlutusData> messagePath(List<byte[]> ids, int index) {
        List<PlutusData> path = new ArrayList<>();
        List<byte[]> level = new ArrayList<>(ids);
        int position = index;
        while (level.size() > 1) {
            int sibling = position ^ 1;
            path.add(PlutusData.bytes(level.get(Math.min(sibling, level.size() - 1))));
            level = nextLevel(level);
            position /= 2;
        }
        return path;
    }

    private static List<byte[]> nextLevel(List<byte[]> level) {
        List<byte[]> next = new ArrayList<>();
        for (int i = 0; i < level.size(); i += 2) {
            next.add(MpfTestTrie.hash(level.get(i), level.get(Math.min(i + 1, level.size() - 1))));
        }
        return next;
    }
}
