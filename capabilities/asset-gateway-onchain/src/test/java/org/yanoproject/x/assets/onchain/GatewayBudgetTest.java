package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.TxOutRef;
import org.julclang.vm.EvalResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Measured execution units and transaction sizes (ADR-059 §10 "budgets are measured, not estimated"; M4 exit
 * criterion). Each row is one whole transaction: the units are the sum over every script it runs (the lead vault
 * input, the follower vault inputs, which only find the lead, and the shard), and the size is the full serialized
 * transaction ({@link TxSizes}: body, inline datums, reference inputs, collateral, witnesses and per-input
 * redeemers with their units). The state trie holds {@value #STATE_LEAVES} leaves and each shard {@value #SHARD_IDS}
 * paid ids, so proofs have realistic depth. A batch cap is the largest batch whose units AND size fit. Results are
 * printed as {@code BUDGET|...} and {@code CAP|...} lines; {@code BUDGETS.md} records them.
 *
 * <p>The ADR-065 open vault is measured under both backends on the same transactions ({@code OPEN|...} lines,
 * {@code backend} in the name); its exit delegate's withdrawal is part of every delegated transaction (D14).
 */
class GatewayBudgetTest extends OpenVaultTestBase {
    static final int STATE_LEAVES = 20_000;
    static final int SHARD_IDS = 4_000;
    static final int MAX_TX_BYTES = 16_384;
    private static StateTrie bigState;
    private static List<ClaimFx> exitClaims;

    record Measured(long cpu, long mem, int bytes) {
        boolean fits() {
            return cpu <= MAX_TX_CPU && mem <= MAX_TX_MEM && bytes <= MAX_TX_BYTES;
        }

        String verdict() {
            return (cpu <= MAX_TX_CPU && mem <= MAX_TX_MEM ? "" : " EXCEEDS-UNITS")
                    + (bytes <= MAX_TX_BYTES ? "" : " EXCEEDS-SIZE");
        }
    }

    @BeforeAll
    static void bigTrie() {
        exitClaims = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            exitClaims.add(userClaim(0, 300 + i, TOKEN));
        }
        bigState = stateWith(STATE_LEAVES, statusLeaf(DomainStatusV1.Status.ACTIVE, NOW - 30 * DAY, EXIT_DELAY),
                TOKEN_VAULT, TOKEN, exitClaims);
    }

    /** Runs every script input of {@code tx} (vault or shard, by address) and sizes the whole transaction. */
    private Measured measure(Tx tx, Program vault, int scriptRefs) {
        return measure(tx, vault, shard(), scriptRefs);
    }

    /** As {@link #measure(Tx, Program, int)}, with {@code shard} as the nullifier-shard backend (r23). */
    private Measured measure(Tx tx, Program vault, Program shard, int scriptRefs) {
        long cpu = 0;
        long mem = 0;
        Map<TxOutRef, long[]> units = new HashMap<>();
        for (Spent spent : tx.inputs) {
            if (spent.redeemer() == null) {
                continue;
            }
            Program program = spent.input().resolved().address().equals(vaultAddress()) ? vault : shard;
            EvalResult result = evaluate(program, tx.spending(spent.input().outRef()));
            assertThat(result.isSuccess()).as("budget scenario succeeds: %s", result).isTrue();
            long c = result.budgetConsumed().cpuSteps();
            long m = result.budgetConsumed().memoryUnits();
            units.put(spent.input().outRef(), new long[] {c, m});
            cpu += c;
            mem += m;
        }
        return new Measured(cpu, mem, TxSizes.bytes(tx, units, scriptRefs));
    }

    private static void report(String name, int k, int vaultInputs, Measured m, String note) {
        System.out.printf("BUDGET|%s|%d|%d|%d|%d|%.1f%%|%.1f%%|%d|%s%s%n", name, k, vaultInputs, m.cpu(), m.mem(),
                100.0 * m.cpu() / MAX_TX_CPU, 100.0 * m.mem() / MAX_TX_MEM, m.bytes(), note, m.verdict());
    }

    private static int redeemerBytes(Tx tx) {
        int bytes = 0;
        for (Spent spent : tx.inputs) {
            if (spent.redeemer() != null) {
                bytes += TxSizes.dataBytes(spent.redeemer());
            }
        }
        return bytes;
    }

    // ------------------------------------------------------------------
    // Settle and Exit

    private static Payout settlePayout(int k, int followers) {
        Payout payout = new Payout();
        payout.shardTrie = new ShardTrie(0).seed(SHARD_IDS);
        for (int i = 0; i < k; i++) {
            payout.claims.add(userClaim(0, i, TOKEN));
        }
        payout.vaultRedeemer = settleRedeemer(payout.claims, 0);
        payout.anchor = anchorDatum(2, bigState.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR);
        payout.followerInputs = followers;
        return payout;
    }

    private static Payout exitPayout(int k, int followers) {
        List<ClaimFx> claims = exitClaims.subList(0, k);
        Payout payout = new Payout();
        payout.shardTrie = new ShardTrie(0).seed(SHARD_IDS);
        payout.claims.addAll(claims);
        payout.vaultRedeemer = exitRedeemer(claims, claimProofs(bigState, claims), bigState.proof(STATUS_KEY), 0);
        payout.anchor = anchorDatum(2, bigState.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR);
        payout.signers = 0;
        payout.followerInputs = followers;
        return payout;
    }

    /** The token vault with the profile's batch caps at the on-chain maximum, 64, to find the physical caps. */
    private static Program uncappedVault() {
        PlutusData[] params = vaultParams(TOKEN);
        params[19] = PlutusData.integer(64);
        params[20] = PlutusData.integer(64);
        return program(AssetVaultValidator.class, params);
    }

    @Test
    void settleCapByUnitsAndSize() {
        settleCaps("Settle", shard(), new int[] {0, 3, 7});
    }

    /** ADR-059 r23: the same batches with the Aiken shard backend; the profile caps (16, 8) must still fit. */
    @Test
    void settleAndExitCapsWithTheAikenShard() {
        settleCaps("Settle(aiken)", aikenShard(), new int[] {0, 7});
        exitCaps("Exit(aiken)", aikenShard(), new int[] {0, 3});
    }

    private void settleCaps(String name, Program shard, int[] followerCounts) {
        for (int followers : followerCounts) {
            int largest = 0;
            for (int k = 1; k <= 64; k = k < 16 ? k * 2 : k + 1) {
                Tx tx = settlePayout(k, followers).build().tx();
                Measured m = measure(tx, uncappedVault(), shard, 2);
                report(name, k, followers + 1, m, "redeemer bytes=" + redeemerBytes(tx));
                if (!m.fits()) {
                    break;
                }
                largest = k;
            }
            System.out.printf("CAP|%s|%d|%d%n", name, followers + 1, largest);
            assertThat(largest).as("%s cap with %d vault inputs", name, followers + 1).isGreaterThanOrEqualTo(16);
        }
    }

    @Test
    void exitCapByUnitsAndSize() {
        exitCaps("Exit", shard(), new int[] {0, 3});
    }

    private void exitCaps(String name, Program shard, int[] followerCounts) {
        for (int followers : followerCounts) {
            int largest = 0;
            for (int k = 1; k <= 16; k++) {
                Tx tx = exitPayout(k, followers).build().tx();
                Measured m = measure(tx, uncappedVault(), shard, 2);
                report(name, k, followers + 1, m, "state folds=" + bigState.depth(exitClaims.get(k - 1).key())
                        + " redeemer bytes=" + redeemerBytes(tx));
                if (!m.fits()) {
                    break;
                }
                largest = k;
            }
            System.out.printf("CAP|%s|%d|%d%n", name, followers + 1, largest);
            // The deployed profile cap is 8 (BUDGETS.md): it must fit with either shard backend.
            assertThat(largest).as("%s cap with %d vault inputs", name, followers + 1).isGreaterThanOrEqualTo(8);
        }
    }

    // ------------------------------------------------------------------
    // BalanceExit

    @Test
    void balanceExitWithSeveralVaultInputs() {
        byte[] holderId = filled(0xa0, 28);
        byte[] holderKey = filled(0xd1, 28);
        byte[] exitKey = GatewayFixtures.concat(GatewayFixtures.concat(EXIT_PREFIX, TOKEN_VAULT.bytes()), holderId);
        StateTrie state = new StateTrie().fill("ap/account/", STATE_LEAVES).put(exitKey,
                new ExitLeafV1(holderKey, TOKEN_VAULT, BigInteger.valueOf(250), BigInteger.valueOf(1_200_000))
                        .encode());
        byte[] escape = GatewayIds.escapeNullifier(TOKEN_VAULT, holderId).bytes();
        int shard = escape[31] & 0x0f;
        byte[] recipient = GatewayFixtures.enterpriseKeyAddress(filled(0xd2, 28));
        PlutusData redeemer = PlutusData.constr(7, PlutusData.bytes(holderId), PlutusData.bytes(holderKey),
                PlutusData.integer(250), PlutusData.integer(1_200_000), PlutusData.bytes(recipient),
                state.proof(exitKey), PlutusData.integer(shard));
        for (int vaultInputs : new int[] {1, 4, 8, 16, 24}) {
            Inserts inserts = new ShardTrie(shard).seed(SHARD_IDS).plan(List.of(escape));
            Tx tx = new Tx();
            long lovelace = 20_000_000;
            long quantity = 5_000;
            tx.spend(vaultInput(VAULT_REF, assetValue(TOKEN, 20_000_000, 5_000), continuationDatum(List.of())),
                    redeemer);
            for (int i = 1; i < vaultInputs; i++) {
                tx.spend(vaultInput(ref(0x61, i), assetValue(TOKEN, 1_200_000, 1), continuationDatum(List.of())),
                        follow());
                lovelace += 1_200_000;
                quantity += 1;
            }
            tx.spend(new TxInInfo(shardRef(shard), new TxOut(GatewayFixtures.scriptAddress(SHARD_HASH),
                    lovelace(2_000_000).merge(token(SHARD_POLICY, new byte[] {(byte) shard}, 1)),
                    new OutputDatum.OutputDatumInline(shardDatum(shard, inserts.before())), Optional.empty())),
                    inserts.redeemer());
            tx.spend(keyInput(FEE_REF, 50_000_000L), null);
            tx.output(payTo(recipient, assetValue(TOKEN, 1_200_000, 250)));
            tx.output(out(vaultAddress(), assetValue(TOKEN, lovelace - 1_200_000, quantity - 250),
                    continuationDatum(List.of(escape))));
            tx.output(out(GatewayFixtures.scriptAddress(SHARD_HASH),
                    lovelace(2_000_000).merge(token(SHARD_POLICY, new byte[] {(byte) shard}, 1)),
                    shardDatum(shard, inserts.after())));
            tx.reference(exitModeInput(exitMode(state.root())));
            tx.signer(new PubKeyHash(holderKey));
            Measured m = measure(tx, vault(TOKEN), 2);
            report("BalanceExit", 1, vaultInputs, m, "state folds=" + state.depth(exitKey));
            if (vaultInputs <= 16) {
                assertThat(m.fits()).as("BalanceExit with %d vault inputs", vaultInputs).isTrue();
            }
        }
    }

    // ------------------------------------------------------------------
    // AcceptProved and Consolidate

    @Test
    void provedAcceptCapByUnitsAndSize() {
        int largest = 0;
        for (int k = 1; k <= 32; k = k < 8 ? k + 1 : k + 2) {
            StateTrie state = new StateTrie().fill("ap/account/", STATE_LEAVES);
            Tx tx = new Tx();
            List<PlutusData> proofs = new ArrayList<>();
            org.julclang.ledger.Value total = lovelace(0);
            List<byte[]> keys = new ArrayList<>();
            for (int i = 0; i < k; i++) {
                Hash32 txId = Hash32.of(filled(0x70 + i, 32));
                byte[] key = GatewayFixtures.concat(DEPOSIT_PREFIX,
                        GatewayIds.depositId(TOKEN_VAULT, txId, i).bytes());
                state.put(key, GatewayFixtures.creditedRecord(TOKEN_VAULT, txId, i, 500 + i).encode());
                keys.add(key);
            }
            for (int i = 0; i < k; i++) {
                proofs.add(state.proof(keys.get(i)));
            }
            PlutusData redeemer = PlutusData.constr(4, PlutusData.list(proofs.toArray(new PlutusData[0])));
            for (int i = 0; i < k; i++) {
                org.julclang.ledger.Value value = assetValue(TOKEN, 2_000_000, 500 + i);
                tx.spend(vaultInput(ref(0x70 + i, i), value, depositDatum(
                        GatewayFixtures.enterpriseKeyAddress(filled(0xc1, 28)), filled(0xc1, 28))),
                        i == 0 ? redeemer : follow());
                total = total.merge(value);
            }
            tx.spend(keyInput(FEE_REF, 5_000_000L), null);
            tx.output(out(vaultAddress(), total, continuationDatum(List.of())));
            tx.reference(anchorInput(anchorDatum(2, state.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
            tx.reference(exitModeInput(normalMode()));
            Measured m = measure(tx, vault(TOKEN), 1);
            report("AcceptProved", k, k, m, "state folds=" + state.depth(keys.get(0)) + " redeemer bytes="
                    + redeemerBytes(tx));
            if (!m.fits()) {
                break;
            }
            largest = k;
        }
        System.out.println("CAP|AcceptProved|" + largest);
        assertThat(largest).isGreaterThanOrEqualTo(8);
    }

    @Test
    void consolidateCapByUnitsAndSize() {
        int largest = 0;
        for (int v = 2; v <= 40; v = v < 16 ? v * 2 : v + 2) {
            Tx tx = VaultConsolidateConformanceTest.consolidation(TOKEN, v, VaultConsolidateConformanceTest.EXIT, true);
            Measured m = measure(tx, vault(TOKEN), 1);
            report("Consolidate", v, v, m, "redeemer bytes=" + redeemerBytes(tx));
            if (!m.fits()) {
                break;
            }
            largest = v;
        }
        System.out.println("CAP|Consolidate|" + largest);
        assertThat(largest).isGreaterThanOrEqualTo(16);
    }

    // ------------------------------------------------------------------
    // Exit mode

    @Test
    void enterExitModeOnACensoredRequest() {
        byte[] requestId = GatewayIds.forcedRequestId(Hash32.of(filled(0x77, 32)), 0).bytes();
        StateTrie state = new StateTrie().fill("ap/account/", STATE_LEAVES);
        PlutusData redeemer = PlutusData.constr(1, PlutusData.bytes(requestId),
                state.absence(GatewayFixtures.concat(FORCED_PREFIX, requestId)));
        PlutusData request = PlutusData.constr(0, PlutusData.bytes(filled(0xa1, 28)),
                PlutusData.bytes(TOKEN_VAULT.bytes()), PlutusData.constr(1),
                PlutusData.bytes(GatewayFixtures.enterpriseKeyAddress(filled(0xa2, 28))),
                PlutusData.bytes(filled(0xa3, 28)), PlutusData.integer(NOW - FORCED_DEADLINE - HOUR));
        Tx tx = new Tx();
        tx.spend(new TxInInfo(ref(0x64, 0), new TxOut(GatewayFixtures.scriptAddress(EXIT_HASH),
                lovelace(2_000_000).merge(token(EXIT_POLICY, new byte[0], 1)),
                new OutputDatum.OutputDatumInline(normalMode()), Optional.empty())), redeemer);
        tx.spend(keyInput(FEE_REF, 5_000_000L), null);
        tx.output(out(GatewayFixtures.scriptAddress(EXIT_HASH),
                lovelace(2_000_000).merge(token(EXIT_POLICY, new byte[0], 1)),
                PlutusData.constr(1, PlutusData.bytes(state.root()), PlutusData.integer(120),
                        PlutusData.integer(NOW - HOUR))));
        tx.reference(anchorInput(anchorDatum(2, state.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
        tx.reference(new TxInInfo(ref(0x78, 0), new TxOut(GatewayFixtures.scriptAddress(INBOX_HASH),
                lovelace(2_000_000).merge(token(INBOX_HASH, requestId, 1)),
                new OutputDatum.OutputDatumInline(request), Optional.empty())));
        EvalResult result = evaluate(exitModeValidator(), tx.spending(ref(0x64, 0)));
        assertThat(result.isSuccess()).isTrue();
        Measured m = new Measured(result.budgetConsumed().cpuSteps(), result.budgetConsumed().memoryUnits(),
                TxSizes.bytes(tx, Map.of(ref(0x64, 0), new long[] {result.budgetConsumed().cpuSteps(),
                        result.budgetConsumed().memoryUnits()}), 1));
        report("EnterExitMode(b)", 1, 0, m, "absence folds=" + state.absenceProof(
                GatewayFixtures.concat(FORCED_PREFIX, requestId)).folds().size());
        assertThat(m.fits()).isTrue();
    }

    // ------------------------------------------------------------------
    // Script sizes

    @Test
    void scriptSizes() {
        for (Class<?> type : List.of(AssetVaultValidator.class, AssetShardValidator.class,
                AssetShardThreadPolicy.class, ExitModeThreadPolicy.class, ExitModeThreadValidator.class,
                ForcedInboxValidator.class)) {
            Program template = program(type);
            int size = org.julclang.clientlib.JulcScriptAdapter.fromProgram(template).getCborHex().length() / 2;
            System.out.printf("SIZE|%s|%d%n", type.getSimpleName(), size);
        }
        int aikenTemplate = org.julclang.clientlib.JulcScriptAdapter.fromProgram(aikenShardTemplate()).getCborHex()
                .length() / 2;
        int aikenApplied = org.julclang.clientlib.JulcScriptAdapter.fromProgram(aikenShard()).getCborHex()
                .length() / 2;
        int julcApplied = org.julclang.clientlib.JulcScriptAdapter.fromProgram(shard()).getCborHex().length() / 2;
        System.out.printf("SIZE|AssetShardValidator(applied)|%d%n", julcApplied);
        System.out.printf("SIZE|AssetShardValidatorAiken|%d%n", aikenTemplate);
        System.out.printf("SIZE|AssetShardValidatorAiken(applied)|%d%n", aikenApplied);
        assertThat(aikenApplied).isLessThan(15_500);
        for (AssetId asset : List.of(TOKEN, AssetId.ADA)) {
            int applied = org.julclang.clientlib.JulcScriptAdapter.fromProgram(vault(asset)).getCborHex().length() / 2;
            System.out.printf("SIZE|AssetVaultValidator(%s, applied)|%d%n", asset.isAda() ? "ADA" : "token", applied);
            // A reference script must fit in one output of a transaction of at most 16,384 bytes.
            assertThat(applied).isLessThan(15_500);
        }
    }

    // ------------------------------------------------------------------
    // ADR-065 open vault, both backends (D14, D15)

    private static StateTrie openState;
    private static List<ClaimFx> openExitClaims;

    @BeforeAll
    static void openTrie() {
        openExitClaims = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            openExitClaims.add(userClaim(0, 300 + i, LANE_A));
        }
        openState = stateWith(STATE_LEAVES, statusLeaf(DomainStatusV1.Status.ACTIVE, NOW - 30 * DAY, EXIT_DELAY),
                LANE_A_ID, LANE_A, openExitClaims);
    }

    /**
     * Runs every script of {@code tx} with the open vault of {@code backend} (profile caps at the on-chain maximum,
     * 64), its exit delegate and the julc shard, and sizes the whole transaction with its withdrawals.
     */
    private Measured measureOpen(Tx tx, Backend backend, int scriptRefs, StringBuilder note) {
        long cpu = 0;
        long mem = 0;
        Map<TxOutRef, long[]> units = new HashMap<>();
        Map<String, long[]> rewards = new HashMap<>();
        long vaultMem = 0;
        for (Spent spent : tx.inputs) {
            if (spent.redeemer() == null) {
                continue;
            }
            boolean vault = spent.input().resolved().address().equals(vaultAddress());
            EvalResult result = evaluate(vault ? openVault(backend, 64, 64) : shard(),
                    tx.spending(spent.input().outRef()));
            assertThat(result.isSuccess()).as("%s budget scenario succeeds: %s", backend, result).isTrue();
            long c = result.budgetConsumed().cpuSteps();
            long m = result.budgetConsumed().memoryUnits();
            units.put(spent.input().outRef(), new long[] {c, m});
            cpu += c;
            mem += m;
            vaultMem += vault ? m : 0;
        }
        long delegateMem = 0;
        for (ScriptWithdrawal w : tx.scriptWithdrawals) {
            EvalResult result = evaluate(exitDelegate(backend), tx.rewarding(w.hash()));
            assertThat(result.isSuccess()).as("%s delegate succeeds: %s", backend, result).isTrue();
            long c = result.budgetConsumed().cpuSteps();
            long m = result.budgetConsumed().memoryUnits();
            rewards.put(java.util.HexFormat.of().formatHex(w.hash()), new long[] {c, m});
            cpu += c;
            mem += m;
            delegateMem += m;
        }
        note.setLength(0);
        note.append("vault mem=").append(vaultMem);
        if (delegateMem > 0) {
            note.append(" e mem=").append(delegateMem);
        }
        return new Measured(cpu, mem, TxSizes.bytes(tx, units, rewards, scriptRefs));
    }

    /** Measures {@code tx} under both backends; returns whether each fits, julc first. */
    private boolean[] openRow(String name, int k, int vaultInputs, Tx tx, int scriptRefs, String extra) {
        boolean[] fits = new boolean[2];
        for (Backend backend : Backend.values()) {
            StringBuilder note = new StringBuilder();
            Measured m = measureOpen(tx, backend, scriptRefs, note);
            report("OPEN-" + name + "(" + backend.name().toLowerCase(java.util.Locale.ROOT) + ")", k, vaultInputs, m,
                    note + " redeemer bytes=" + redeemerBytes(tx) + extra);
            fits[backend.ordinal()] = m.fits();
        }
        return fits;
    }

    @Test
    void openVaultSettleAndExitCaps() {
        for (int followers : new int[] {0, 7}) {
            int[] largest = new int[2];
            boolean[] open = {true, true};
            for (int k = 1; k <= 64 && (open[0] || open[1]); k = k < 16 ? k * 2 : k + 1) {
                OpenPayout payout = new OpenPayout().claims(k);
                payout.shardSeed = SHARD_IDS;
                payout.topUps = followers;
                boolean[] fits = openRow("Settle", k, followers + 1, payout.tx(), 2, "");
                for (int b = 0; b < 2; b++) {
                    if (open[b] && fits[b]) {
                        largest[b] = k;
                    } else {
                        open[b] = false;
                    }
                }
            }
            for (Backend backend : Backend.values()) {
                System.out.printf("CAP|OPEN-Settle(%s)|%d|%d%n", backend, followers + 1, largest[backend.ordinal()]);
                assertThat(largest[backend.ordinal()]).as("%s open Settle cap", backend).isGreaterThanOrEqualTo(16);
            }
        }
        for (int followers : new int[] {0, 3}) {
            int[] largest = new int[2];
            boolean[] open = {true, true};
            for (int k = 1; k <= 16 && (open[0] || open[1]); k++) {
                OpenPayout payout = new OpenPayout();
                payout.claims = new ArrayList<>(openExitClaims.subList(0, k));
                payout.exit = true;
                payout.state = openState;
                payout.shardSeed = SHARD_IDS;
                payout.topUps = followers;
                boolean[] fits = openRow("Exit", k, followers + 1, payout.tx(), 2,
                        " state folds=" + openState.depth(openExitClaims.get(k - 1).key()));
                for (int b = 0; b < 2; b++) {
                    if (open[b] && fits[b]) {
                        largest[b] = k;
                    } else {
                        open[b] = false;
                    }
                }
            }
            for (Backend backend : Backend.values()) {
                System.out.printf("CAP|OPEN-Exit(%s)|%d|%d%n", backend, followers + 1, largest[backend.ordinal()]);
                assertThat(largest[backend.ordinal()]).as("%s open Exit cap", backend).isGreaterThanOrEqualTo(8);
            }
        }
    }

    @Test
    void openVaultDelegatedAndDepositActions() {
        for (int followers : new int[] {0, 3, 7, 15}) {
            OpenBalanceExit exit = new OpenBalanceExit();
            exit.followers = followers;
            exit.stateFill = STATE_LEAVES;
            exit.shardSeed = SHARD_IDS;
            boolean[] fits = openRow("BalanceExit", 1, followers + 1, exit.tx(), 3, "");
            assertThat(fits).containsOnly(true);
        }
        for (int k : new int[] {1, 4, 8, 16}) {
            OpenAccept accept = new OpenAccept();
            accept.deposits = new ArrayList<>();
            for (int i = 0; i < k; i++) {
                accept.deposits.add(value(2_000_000, LANE_A, 500 + i));
            }
            boolean[] fits = openRow("AcceptCosigned", k, k, accept.tx(), 1, "");
            assertThat(fits).containsOnly(true);
        }
        int[] provedCap = new int[2];
        boolean[] open = {true, true};
        for (int k = 1; k <= 24 && (open[0] || open[1]); k = k < 8 ? k + 1 : k + 2) {
            OpenAccept accept = new OpenAccept();
            accept.proved = true;
            accept.stateFill = STATE_LEAVES;
            accept.deposits = new ArrayList<>();
            for (int i = 0; i < k; i++) {
                accept.deposits.add(value(2_000_000, LANE_A, 500 + i));
            }
            boolean[] fits = openRow("AcceptProved", k, k, accept.tx(), 1, "");
            for (int b = 0; b < 2; b++) {
                if (open[b] && fits[b]) {
                    provedCap[b] = k;
                } else {
                    open[b] = false;
                }
            }
        }
        for (Backend backend : Backend.values()) {
            System.out.printf("CAP|OPEN-AcceptProved(%s)|%d%n", backend, provedCap[backend.ordinal()]);
            assertThat(provedCap[backend.ordinal()]).isGreaterThanOrEqualTo(8);
        }
        int[] consolidateCap = new int[2];
        open = new boolean[] {true, true};
        for (int v = 2; v <= 40 && (open[0] || open[1]); v = v < 16 ? v * 2 : v + 4) {
            OpenConsolidate consolidate = new OpenConsolidate();
            consolidate.inputs = new ArrayList<>();
            for (int i = 0; i < v; i++) {
                consolidate.inputs.add(i % 2 == 0
                        ? vaultInput(ref(0x61, i), value(1_500_000, LANE_A, 10 + i),
                        laneContinuation(LANE_A_ID, List.of()))
                        : vaultInput(ref(0x61, i), lovelace(FLOOR), laneTopUp(LANE_A_ID)));
            }
            boolean[] fits = openRow("Consolidate", v, v, consolidate.tx(), 2, "");
            for (int b = 0; b < 2; b++) {
                if (open[b] && fits[b]) {
                    consolidateCap[b] = v;
                } else {
                    open[b] = false;
                }
            }
        }
        for (Backend backend : Backend.values()) {
            System.out.printf("CAP|OPEN-Consolidate(%s)|%d%n", backend, consolidateCap[backend.ordinal()]);
            assertThat(consolidateCap[backend.ordinal()]).isGreaterThanOrEqualTo(16);
        }
        for (RefundKind kind : RefundKind.values()) {
            OpenRefund refund = new OpenRefund();
            refund.kind = kind;
            refund.absent = kind == RefundKind.ABSENT;
            refund.reason = kind == RefundKind.RELEASED ? RELEASED : 16;
            refund.stateFill = STATE_LEAVES;
            String name = switch (kind) {
                case RELEASED -> "RefundReleased";
                case UNCREDITED -> "RefundUncredited";
                case ABSENT -> "RefundAbsent";
            };
            boolean[] fits = openRow(name, 1, 1, refund.tx(), kind == RefundKind.RELEASED ? 1 : 2, "");
            assertThat(fits).containsOnly(true);
        }
        OpenSweep sweep = new OpenSweep();
        sweep.stateFill = STATE_LEAVES;
        sweep.shardSeed = SHARD_IDS;
        assertThat(openRow("SweepExit", 1, 1, sweep.tx(), 2, "")).containsOnly(true);
    }

    /**
     * ADR-065 D14/D15: both backends' applied scripts against the 15,500-byte guard; the smaller applied open vault is
     * the default backend.
     */
    @Test
    void openVaultScriptSizes() {
        int julcTemplate = bytesOf(program(OpenVaultValidator.class));
        int julcApplied = bytesOf(openVault(Backend.JULC));
        int julcDelegateTemplate = bytesOf(program(OpenVaultExitDelegate.class));
        int julcDelegateApplied = bytesOf(exitDelegate(Backend.JULC));
        int aikenTemplate = bytesOf(aikenTemplate(OPEN_AIKEN));
        int aikenApplied = bytesOf(openVault(Backend.AIKEN));
        int aikenDelegateTemplate = bytesOf(aikenTemplate(EXIT_AIKEN));
        int aikenDelegateApplied = bytesOf(exitDelegate(Backend.AIKEN));
        System.out.printf("SIZE|OpenVaultValidator|%d|%d%n", julcTemplate, julcApplied);
        System.out.printf("SIZE|OpenVaultExitDelegate|%d|%d%n", julcDelegateTemplate, julcDelegateApplied);
        System.out.printf("SIZE|OpenVaultValidatorAiken|%d|%d%n", aikenTemplate, aikenApplied);
        System.out.printf("SIZE|OpenVaultExitDelegateAiken|%d|%d%n", aikenDelegateTemplate, aikenDelegateApplied);
        System.out.printf("DEFAULT|open-vault-backend|%s%n", aikenApplied <= julcApplied ? "aiken" : "julc");
        for (int applied : new int[] {julcApplied, julcDelegateApplied, aikenApplied, aikenDelegateApplied}) {
            assertThat(applied).isLessThan(15_500);
        }
        // D15: the default is the smaller applied open vault; BUDGETS.md records Aiken.
        assertThat(aikenApplied).isLessThan(julcApplied);
    }

    private static int bytesOf(Program program) {
        return org.julclang.clientlib.JulcScriptAdapter.fromProgram(program).getCborHex().length() / 2;
    }
}
