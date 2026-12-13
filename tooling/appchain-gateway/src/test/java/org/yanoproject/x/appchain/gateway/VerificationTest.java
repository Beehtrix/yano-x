package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.common.model.Networks;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code gateway verify}'s checks of the bootstrap transactions (ADR-072 D5 step 9, T6's DevKit case): the derived
 * placement passes, and a self-consistent mint for another vault or a thread for another validator is named.
 */
class VerificationTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String ANCHOR_BOOTSTRAP = "b0".repeat(32);

    static class Chain implements GatewayL1 {
        final Map<String, Transaction> txs = new LinkedHashMap<>();
        /** Address history, as Blockfrost-compatible providers serve it; null keeps none. */
        Map<String, List<String>> history;
        final Map<String, List<Output>> unspent = new HashMap<>();

        @Override
        public List<String> history(String address) {
            if (history == null) return GatewayL1.super.history(address);
            return history.getOrDefault(address, List.of());
        }

        @Override
        public Tip tip() {
            return new Tip(100, 100);
        }

        @Override
        public long blockSlot(long height) {
            return height;
        }

        @Override
        public Optional<Transaction> transaction(String hash) {
            return Optional.ofNullable(txs.get(hash));
        }

        @Override
        public List<Output> unspent(String address) {
            return unspent.getOrDefault(address, List.of());
        }

        @Override
        public String submit(byte[] signed) {
            throw new UnsupportedOperationException();
        }

        void add(String hash, List<String> inputs, List<Output> outputs) {
            txs.put(hash, new Transaction(hash, 1, 1, inputs, outputs));
        }

        /** Records {@code hash} in the history of {@code address}, oldest first. */
        void touch(String address, String hash) {
            if (history == null) history = new HashMap<>();
            history.computeIfAbsent(address, key -> new ArrayList<>()).add(hash);
        }
    }

    static Map<String, BigInteger> value(String unit) {
        Map<String, BigInteger> amounts = new LinkedHashMap<>();
        amounts.put("lovelace", BigInteger.valueOf(2_000_000));
        amounts.put(unit, BigInteger.ONE);
        return amounts;
    }

    /** An L1 holding exactly the derived bootstrap; {@code otherVault} names the shard tokens for another vault. */
    static Chain chain(GatewayDerivation.Derived d, String otherVault, String otherThread) {
        Chain l1 = new Chain();
        String seed = HEX.formatHex(d.plan().seedTxId());
        List<GatewayL1.Output> seedOutputs = new ArrayList<>();
        for (int i = 0; i < d.plan().seedOutputs(); i++) {
            seedOutputs.add(new GatewayL1.Output(seed, i, "addr", Map.of("lovelace", BigInteger.TEN), null, null));
        }
        l1.add(seed, List.of("f0".repeat(32) + "#0"), seedOutputs);
        String anchorUnit = HEX.formatHex(d.anchor().threadPolicyId()) + HEX.formatHex(d.anchor().threadAssetName());
        String anchorAddress = com.bloxbean.cardano.client.address.AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromScript(d.anchor().scriptHash()), Networks.testnet())
                .getAddress();
        l1.add(ANCHOR_BOOTSTRAP, List.of(d.anchorSeed()), List.of(new GatewayL1.Output(ANCHOR_BOOTSTRAP, 0,
                anchorAddress, value(anchorUnit), anchorDatum(d, d.chain().chainId(), MEMBERS, 2), null)));
        String threadName = otherThread != null ? otherThread : HEX.formatHex(d.exitThreadTokenName());
        String thread = "c1".repeat(32);
        l1.add(thread, List.of(d.exitSeed()), List.of(new GatewayL1.Output(thread, 0, d.exitAddress(),
                value(HEX.formatHex(d.exitPolicyId()) + threadName), GatewayPlutus.normalMode().serializeToHex(),
                null)));
        GatewayDerivation.Vault vault = d.vaults().getFirst();
        String policy = HEX.formatHex(vault.shardScriptHash());
        String vaultHash = otherVault != null ? otherVault : HEX.formatHex(vault.scriptHash());
        List<GatewayL1.Output> shards = new ArrayList<>();
        String mint = "c2".repeat(32);
        for (int i = 0; i < Deployment.SHARDS; i++) {
            shards.add(new GatewayL1.Output(mint, i, vault.shardAddress(),
                    value(policy + String.format("%02x", i) + vaultHash),
                    GatewayPlutus.shardDatum(i, new byte[32]).serializeToHex(), null));
        }
        l1.add(mint, List.of(vault.shardSeed()), shards);
        String unspendable = Wallets.unspendableAddress(Networks.testnet());
        String refs = "c3".repeat(32);
        l1.add(refs, List.of(), List.of(
                new GatewayL1.Output(refs, 0, unspendable, Map.of("lovelace", BigInteger.TEN), null,
                        HEX.formatHex(vault.scriptHash())),
                new GatewayL1.Output(refs, 1, unspendable, Map.of("lovelace", BigInteger.TEN), null,
                        HEX.formatHex(vault.shardScriptHash()))));
        return l1;
    }

    static final List<String> MEMBERS = List.of("a1".repeat(32), "b2".repeat(32), "c3".repeat(32));
    static final Verification.AnchorSet SEALED = new Verification.AnchorSet(MEMBERS, 2);

    /** A v2 bootstrap datum as the node writes it: height 0, zero block hash and state root. */
    static String anchorDatum(GatewayDerivation.Derived d, String chainId, List<String> members, int threshold) {
        return HEX.formatHex(new org.yanoproject.x.framework.cardano.api.anchor.AnchorDatumV2(chainId,
                d.chain().effectiveGenesisId(), d.chain().anchorApplicationId(), d.chain().commitmentProfile(),
                d.chain().formatFingerprint(), 0, new byte[32], new byte[32],
                members.stream().map(HEX::parseHex).toList(), threshold, 1_000L).encode());
    }

    @Test
    void theAnchorBootstrapDatumCarriesTheSealedMembersAndThreshold() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        java.util.function.Function<String, List<Verification.Finding>> verifyWith = datum -> {
            Chain l1 = chain(d, null, null);
            GatewayL1.Transaction bootstrap = l1.transaction(ANCHOR_BOOTSTRAP).orElseThrow();
            GatewayL1.Output placed = bootstrap.outputs().getFirst();
            l1.add(ANCHOR_BOOTSTRAP, bootstrap.inputs(), List.of(new GatewayL1.Output(ANCHOR_BOOTSTRAP, 0,
                    placed.address(), placed.amounts(), datum, null)));
            return new Verification(l1, d, Networks.testnet(), SEALED).verify(record(d));
        };
        assertThat(Verification.passed(verifyWith.apply(anchorDatum(d, d.chain().chainId(), MEMBERS, 2)))).isTrue();
        assertThat(verifyWith.apply(anchorDatum(d, d.chain().chainId(), MEMBERS, 3)))
                .anySatisfy(finding -> {
                    assertThat(finding.ok()).isFalse();
                    assertThat(finding.text()).contains("its threshold is 3");
                });
        assertThat(verifyWith.apply(anchorDatum(d, d.chain().chainId(), List.of("a1".repeat(32), "b2".repeat(32),
                "d4".repeat(32)), 2))).anySatisfy(finding -> assertThat(finding.text()).contains("other members"));
        assertThat(verifyWith.apply(anchorDatum(d, "other", MEMBERS, 2)))
                .anySatisfy(finding -> assertThat(finding.text()).contains("it names chain other"));
        assertThat(verifyWith.apply("d87980"))
                .anySatisfy(finding -> assertThat(finding.text()).contains("is not an anchor datum"));
    }

    static DeploymentRecord record(GatewayDerivation.Derived d) {
        return new DeploymentRecord("paydemo", "pay", "devkit", HEX.formatHex(d.plan().seedTxId()),
                Optional.of(ANCHOR_BOOTSTRAP), Map.of("exit-mode-thread", "c1".repeat(32),
                "shards-0", "c2".repeat(32)), Map.of("vaults.0.script-ref", "c3".repeat(32) + "#0",
                "vaults.0.shard-script-ref", "c3".repeat(32) + "#1"));
    }

    @Test
    void theDerivedBootstrapPasses() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        List<Verification.Finding> findings = new Verification(chain(d, null, null), d, Networks.testnet(), SEALED)
                .verify(record(d));
        assertThat(findings).filteredOn(finding -> !finding.ok()).isEmpty();
        assertThat(Verification.passed(findings)).isTrue();
    }

    @Test
    void aSelfConsistentShardMintForAnotherVaultIsNamed() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        List<Verification.Finding> findings = new Verification(chain(d, "ab".repeat(28), null), d,
                Networks.testnet(), SEALED).verify(record(d));
        assertThat(Verification.passed(findings)).isFalse();
        assertThat(findings).anySatisfy(finding -> assertThat(finding.text())
                .contains("named for another vault").contains("readiness gate stays closed"));
    }

    @Test
    void aThreadForAnotherValidatorIsNamed() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        List<Verification.Finding> findings = new Verification(chain(d, null, "cd".repeat(28)), d,
                Networks.testnet(), SEALED).verify(record(d));
        assertThat(Verification.passed(findings)).isFalse();
        assertThat(findings).anySatisfy(finding -> assertThat(finding.text()).contains("a thread for another"
                + " validator"));
    }

    @Test
    void aSeedSpentByAnotherTransactionFails() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = chain(d, null, null);
        GatewayL1.Transaction thread = l1.txs.get("c1".repeat(32));
        l1.txs.put(thread.hash(), new GatewayL1.Transaction(thread.hash(), 1, 1, List.of("ee".repeat(32) + "#0"),
                thread.outputs()));
        List<Verification.Finding> findings = new Verification(l1, d, Networks.testnet(), SEALED).verify(record(d));
        assertThat(findings).anySatisfy(finding -> {
            assertThat(finding.ok()).isFalse();
            assertThat(finding.text()).contains("spends seed output 1");
        });
    }

    @Test
    void deployNamesTheNewCeremonyWhenASeedWasSpentByAnotherTransaction() {
        // T8, D9: a seed gone from the deployer's address while its role's tokens do not exist.
        Wallets.Wallet deployer = Wallets.wallet("11".repeat(32), Networks.testnet());
        String seed = "aa".repeat(32) + "#1";
        Chain l1 = new Chain() {
            boolean present = true;

            @Override
            public List<Output> unspent(String address) {
                return present && address.equals(deployer.address())
                        ? List.of(new Output("aa".repeat(32), 1, address, Map.of("lovelace", BigInteger.TEN), null,
                        null)) : List.of();
            }
        };
        assertThat(Deployment.seedGone(l1, deployer, seed, "exit-mode thread")).isEmpty();
        Chain spent = new Chain();
        assertThat(Deployment.seedGone(spent, deployer, seed, "exit-mode thread")).hasValueSatisfying(message ->
                assertThat(message).contains("spent by another transaction").contains("new ceremony")
                        .contains("Nothing was deleted"));
    }

    @Test
    void onlyTheCheckedCanonicalReferencesAreReturnedForTheNode() {
        // A8: a record key the verification does not check (here a second spelling of vault 0's) never reaches a node.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        DeploymentRecord base = record(d);
        Map<String, String> refs = new java.util.TreeMap<>(base.references());
        refs.put("vaults.00.script-ref", "dd".repeat(32) + "#0");
        DeploymentRecord padded = new DeploymentRecord(base.application(), base.chain(), base.network(),
                base.seedTx(), base.anchorBootstrap(), base.transactions(), refs);
        Verification verification = new Verification(chain(d, null, null), d, Networks.testnet(), SEALED);
        assertThat(Verification.passed(verification.verify(padded))).isTrue();
        assertThat(verification.checkedReferences()).containsOnlyKeys("vaults.0.script-ref",
                "vaults.0.shard-script-ref");
        assertThat(verification.checkedReferences().get("vaults.0.script-ref")).isEqualTo("c3".repeat(32) + "#0");

        // A canonical key naming an outpoint that does not hold its script fails and is not handed to the node.
        Map<String, String> swapped = new java.util.TreeMap<>(base.references());
        swapped.put("vaults.0.script-ref", "c3".repeat(32) + "#1");
        Verification wrong = new Verification(chain(d, null, null), d, Networks.testnet(), SEALED);
        assertThat(Verification.passed(wrong.verify(new DeploymentRecord(base.application(), base.chain(),
                base.network(), base.seedTx(), base.anchorBootstrap(), base.transactions(), swapped)))).isFalse();
        assertThat(wrong.checkedReferences()).containsOnlyKeys("vaults.0.shard-script-ref");
    }

    @Test
    void anOpenVaultPlanIsRefusedAtEntry() {
        Map<String, String> settings = DeploymentProgramsTest.settings();
        settings.put("gateway.open-vault.backend", "aiken");
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(settings);
        assertThatThrownBy(() -> new Verification(chain(DeploymentProgramsTest.derived(
                DeploymentProgramsTest.settings()), null, null), d, Networks.testnet(), SEALED).verify(record(d)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("open vault");
    }

    @Test
    void aFloorTopUpIsTheContinuationFloorWithTheTopUpDatumAndNothingElse() {
        // A7: one check for deploy's completion and for verify; an absent top-up is a note, never a failure.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        String address = d.vaults().getFirst().address();
        BigInteger floor = d.plan().continuationFloor();
        String datum = com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData.of(2).serializeToHex();
        java.util.function.BiFunction<Map<String, BigInteger>, String, GatewayL1.Output> output =
                (amounts, inline) -> new GatewayL1.Output("f1".repeat(32), 0, address, amounts, inline, null);
        assertThat(Deployment.isFloorOutput(output.apply(Map.of("lovelace", floor), datum), address, floor)).isTrue();
        assertThat(Deployment.isFloorOutput(output.apply(Map.of("lovelace", floor.subtract(BigInteger.ONE)), datum),
                address, floor)).isFalse();
        assertThat(Deployment.isFloorOutput(output.apply(Map.of("lovelace", floor, "ab".repeat(28), BigInteger.ONE),
                datum), address, floor)).isFalse();
        assertThat(Deployment.isFloorOutput(output.apply(Map.of("lovelace", floor), "d87980"), address, floor))
                .isFalse();
        // The record names a floor transaction without a floor output: verify passes with a note.
        List<Verification.Finding> findings = new Verification(chain(d, null, null), d, Networks.testnet(), SEALED)
                .verify(withFloor(record(d), "c1".repeat(32)));
        assertThat(Verification.passed(findings)).isTrue();
        assertThat(findings).anySatisfy(finding -> {
            assertThat(finding.note()).isTrue();
            assertThat(finding.text()).contains("floor top-up").contains("holds no floor output");
        });
        Chain withTopUp = chain(d, null, null);
        withTopUp.add("f1".repeat(32), List.of(), List.of(output.apply(Map.of("lovelace", floor), datum)));
        assertThat(new Verification(withTopUp, d, Networks.testnet(), SEALED).verify(withFloor(record(d), "f1".repeat(32))))
                .anySatisfy(finding -> {
                    assertThat(finding.note()).isFalse();
                    assertThat(finding.text()).contains("pays the continuation floor");
                });
    }

    @Test
    void deployRefusesToPayForAGatewayWhoseAnchorSeedIsGone() {
        // A4: seed output 0 at the anchor wallet, or the pinned thread at the anchor address; otherwise refuse.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        String wallet = Wallets.wallet("22".repeat(32), Networks.testnet()).address();
        String[] seed = d.anchorSeed().split("#");
        Map<String, List<GatewayL1.Output>> utxos = new HashMap<>();
        Chain l1 = new Chain() {
            @Override
            public List<Output> unspent(String address) {
                return utxos.getOrDefault(address, List.of());
            }
        };
        utxos.put(wallet, List.of(new GatewayL1.Output(seed[0], Integer.parseInt(seed[1]), wallet,
                Map.of("lovelace", BigInteger.TEN), null, null)));
        assertThat(Deployment.anchorSeedGone(l1, wallet, Networks.testnet(), d)).isEmpty();
        utxos.clear();
        assertThat(Deployment.anchorSeedGone(l1, wallet, Networks.testnet(), d)).hasValueSatisfying(message ->
                assertThat(message).contains("can never anchor").contains("Nothing was paid"));
        String anchorAddress = com.bloxbean.cardano.client.address.AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromScript(d.anchor().scriptHash()),
                Networks.testnet()).getAddress();
        utxos.put(anchorAddress, List.of(new GatewayL1.Output("b0".repeat(32), 0, anchorAddress,
                value(HEX.formatHex(d.anchor().threadPolicyId()) + HEX.formatHex(d.anchor().threadAssetName())),
                "d87980", null)));
        assertThat(Deployment.anchorSeedGone(l1, wallet, Networks.testnet(), d)).isEmpty();
    }

    @Test
    void onlyTheStepsNotDoneYetArePaidFor() {
        // A3: a done step costs nothing; with every step done there is nothing to fund.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Journal journal = Journal.open(temporary.resolve("journal.json"));
        StepRunner runner = new StepRunner(new Chain(), journal, 2, 1, 1_000, (step, event, hash) -> { });
        java.util.function.Function<Boolean, java.util.function.Function<String, StepRunner.Step>> step =
                done -> name -> new StepRunner.Step(name, () -> done ? Optional.of("aa".repeat(32))
                        : Optional.empty(), Optional::empty, () -> {
                    throw new IllegalStateException("not built");
                });
        BigInteger reference = Deployment.stepCost("reference-vault-0", d);
        BigInteger floor = d.plan().continuationFloor();
        assertThat(reference).isPositive();
        assertThat(Deployment.outstandingCost(runner, List.of(step.apply(false).apply("exit-mode-thread"),
                step.apply(false).apply("reference-vault-0"), step.apply(false).apply("floor-0")), d))
                .isEqualTo(reference.add(floor));
        assertThat(Deployment.outstandingCost(runner, List.of(step.apply(true).apply("reference-vault-0"),
                step.apply(false).apply("floor-0")), d)).isEqualTo(floor);
        assertThat(Deployment.outstandingCost(runner, List.of(step.apply(true).apply("reference-vault-0"),
                step.apply(true).apply("floor-0")), d)).isZero();
    }

    static DeploymentRecord withFloor(DeploymentRecord record, String floorTx) {
        Map<String, String> transactions = new java.util.TreeMap<>(record.transactions());
        transactions.put("floor-0", floorTx);
        return new DeploymentRecord(record.application(), record.chain(), record.network(), record.seedTx(),
                record.anchorBootstrap(), transactions, record.references());
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path temporary;

    @Test
    void coinSelectionNeverSeesAReservedSeed() {
        // I74: only a role's own transaction collects its seed; every other selection is blind to the seeds.
        Utxo seed = Utxo.builder().txHash("aa".repeat(32)).outputIndex(1).build();
        Utxo free = Utxo.builder().txHash("aa".repeat(32)).outputIndex(4).build();
        TxBuilder.Reserving view = new TxBuilder.Reserving(new com.bloxbean.cardano.client.api.UtxoSupplier() {
            @Override
            public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
                return List.of(seed, free);
            }

            @Override
            public Optional<Utxo> getTxOutput(String txHash, int index) {
                return Optional.empty();
            }
        }, Set.of("aa".repeat(32) + "#1"));
        assertThat(view.getPage("addr", 100, 1, OrderEnum.asc)).containsExactly(free);
    }

    // ------------------------------------------------------------ M3b: recovery after first use, phase 2

    private static final String DEPLOYER = "addr_test_deployer";
    private static final String ANCHOR_WALLET = "addr_test_anchor";

    /** The derived bootstrap, then a settlement that moved the exit-mode thread on (its output is now the holder). */
    private static Chain usedChain(GatewayDerivation.Derived d) {
        Chain l1 = chain(d, null, null);
        String unit = HEX.formatHex(d.exitPolicyId()) + HEX.formatHex(d.exitThreadTokenName());
        String settlement = "d1".repeat(32);
        GatewayL1.Output moved = new GatewayL1.Output(settlement, 0, d.exitAddress(), value(unit), null, null);
        l1.add(settlement, List.of("c1".repeat(32) + "#0"), List.of(moved));
        l1.unspent.put(d.exitAddress(), List.of(moved));
        String seed = HEX.formatHex(d.plan().seedTxId());
        l1.touch(DEPLOYER, seed);
        l1.touch(DEPLOYER, "c1".repeat(32));
        l1.touch(DEPLOYER, "c2".repeat(32));
        l1.touch(ANCHOR_WALLET, seed);
        l1.touch(ANCHOR_WALLET, ANCHOR_BOOTSTRAP);
        return l1;
    }

    @Test
    void aLostJournalRecoversTheMintThatSpentTheSeedNotTheLaterHolder() {
        // Codex 6: after first use the exit-mode thread is held by a settlement; the step's own transaction is the
        // immutable spend of seed output 1.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = usedChain(d);
        String unit = HEX.formatHex(d.exitPolicyId()) + HEX.formatHex(d.exitThreadTokenName());
        assertThat(Deployment.minted(l1, DEPLOYER, d.exitSeed(), d.exitAddress(), unit)).contains("c1".repeat(32));
        // Without address history the later holder is not taken for the mint: it does not spend the seed.
        l1.history = null;
        assertThat(Deployment.minted(l1, DEPLOYER, d.exitSeed(), d.exitAddress(), unit)).isEmpty();
        // A mint whose seed spend put nothing at the role's address is not the role's mint.
        Chain other = usedChain(d);
        assertThat(Deployment.minted(other, DEPLOYER, d.exitSeed(), "addr_elsewhere", unit)).isEmpty();
    }

    @Test
    void aSeedSpendThatFailedItsScriptsIsNotTheMint() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = usedChain(d);
        GatewayL1.Transaction thread = l1.txs.get("c1".repeat(32));
        l1.txs.put(thread.hash(), new GatewayL1.Transaction(thread.hash(), 1, 1, thread.inputs(), thread.outputs(),
                false));
        String unit = HEX.formatHex(d.exitPolicyId()) + HEX.formatHex(d.exitThreadTokenName());
        assertThat(Deployment.minted(l1, DEPLOYER, d.exitSeed(), d.exitAddress(), unit)).isEmpty();
        List<Verification.Finding> findings = new Verification(l1, d, Networks.testnet(), SEALED).verify(record(d));
        assertThat(Verification.passed(findings)).isFalse();
        assertThat(findings).anySatisfy(finding -> assertThat(finding.text()).contains("exit-mode thread mint")
                .contains("failed its scripts on L1 (phase 2)"));
    }

    @Test
    void theBootstrapTheAnchorCommandRecordedIsUsedOnceL1ShowsItWithoutAddressHistory() {
        // Codex 7: once the thread has moved on, an L1 API without history finds no bootstrap; the recorded hash does.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = usedChain(d);
        l1.history = null;
        assertThat(Deployment.anchorBootstrap(l1, ANCHOR_WALLET, Networks.testnet(), d)).isEmpty();
        assertThat(Deployment.anchorBootstrap(l1, Optional.of(ANCHOR_BOOTSTRAP), Optional.of(ANCHOR_WALLET),
                Networks.testnet(), d)).contains(ANCHOR_BOOTSTRAP);
        // A recorded hash L1 does not show as the bootstrap is not recorded.
        assertThat(Deployment.anchorBootstrap(l1, Optional.of("c1".repeat(32)), Optional.empty(), Networks.testnet(),
                d)).isEmpty();
    }

    @Test
    void aReferenceOutputOfATransactionThatFailedItsScriptsIsNotVerified() {
        // Phase 2 made none of the transaction's outputs, whatever its body lists: the outpoint is not handed to a node.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = usedChain(d);
        GatewayL1.Transaction refs = l1.txs.get("c3".repeat(32));
        l1.txs.put(refs.hash(), new GatewayL1.Transaction(refs.hash(), 1, 1, refs.inputs(), refs.outputs(), false));
        Verification verification = new Verification(l1, d, Networks.testnet(), SEALED);
        List<Verification.Finding> findings = verification.verify(record(d));
        assertThat(Verification.passed(findings)).isFalse();
        assertThat(verification.checkedReferences()).isEmpty();
        assertThat(findings).anySatisfy(finding -> assertThat(finding.text()).contains("vault 0 reference script")
                .contains("failed its scripts on L1 (phase 2)"));
    }

    @Test
    void theAnchorBootstrapIsRecoveredFromTheSpendOfSeedOutputZero() {
        // Codex 10: a lost bootstrap answer still leaves the bootstrap on L1 as the spend of seed output 0.
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = usedChain(d);
        assertThat(Deployment.anchorBootstrap(l1, ANCHOR_WALLET, Networks.testnet(), d)).contains(ANCHOR_BOOTSTRAP);
        assertThat(Deployment.notAnchorBootstrap(l1, ANCHOR_BOOTSTRAP, Networks.testnet(), d)).isEmpty();
        assertThat(Deployment.notAnchorBootstrap(l1, "c1".repeat(32), Networks.testnet(), d)).get().asString()
                .contains("does not spend seed output 0");
        assertThat(Deployment.notAnchorBootstrap(l1, "ee".repeat(32), Networks.testnet(), d)).get().asString()
                .contains("is not on L1");
        // A spend of seed output 0 that does not place the pinned thread at the anchor address is not recorded.
        GatewayL1.Transaction boot = l1.txs.get(ANCHOR_BOOTSTRAP);
        l1.add(ANCHOR_BOOTSTRAP, boot.inputs(), List.of(new GatewayL1.Output(ANCHOR_BOOTSTRAP, 0, "addr_elsewhere",
                boot.outputs().getFirst().amounts(), null, null)));
        assertThat(Deployment.anchorBootstrap(l1, ANCHOR_WALLET, Networks.testnet(), d)).isEmpty();
        assertThat(Deployment.notAnchorBootstrap(l1, ANCHOR_BOOTSTRAP, Networks.testnet(), d)).get().asString()
                .contains("does not place the pinned anchor thread");
        l1.txs.put(ANCHOR_BOOTSTRAP, new GatewayL1.Transaction(ANCHOR_BOOTSTRAP, 1, 1, boot.inputs(),
                boot.outputs(), false));
        assertThat(Deployment.notAnchorBootstrap(l1, ANCHOR_BOOTSTRAP, Networks.testnet(), d)).get().asString()
                .contains("phase 2");
    }
}
