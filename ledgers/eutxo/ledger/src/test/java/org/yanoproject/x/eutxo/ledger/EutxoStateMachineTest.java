package org.yanoproject.x.eutxo.ledger;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.util.CostModelUtil;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.plutus.spec.CostMdls;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.plutus.util.ScriptDataHashGenerator;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.eutxo.contracts.EutxoDepositClaim;
import org.yanoproject.x.eutxo.contracts.EutxoDepositNotice;
import org.yanoproject.x.eutxo.contracts.EutxoDepositRecord;
import org.yanoproject.x.eutxo.contracts.EutxoIgnoredConfirmations;
import org.yanoproject.x.eutxo.contracts.EutxoL2KeyBinding;
import org.yanoproject.x.eutxo.contracts.EutxoL2KeyRegistration;
import org.yanoproject.x.eutxo.contracts.EutxoOutpoint;
import org.yanoproject.x.eutxo.contracts.EutxoProfile;
import org.yanoproject.x.eutxo.contracts.EutxoQueryCodec;
import org.yanoproject.x.eutxo.contracts.EutxoReceipt;
import org.yanoproject.x.eutxo.contracts.EutxoRecord;
import org.yanoproject.x.eutxo.contracts.EutxoReserve;
import org.yanoproject.x.eutxo.contracts.EutxoStateKeys;
import org.yanoproject.x.eutxo.contracts.EutxoTransactionSummary;
import org.yanoproject.x.eutxo.contracts.EutxoValidityCommitment;
import org.yanoproject.x.eutxo.contracts.EutxoValidityCommitmentEngine;
import org.yanoproject.x.eutxo.contracts.EutxoValidityCommitmentProvider;
import org.yanoproject.x.eutxo.contracts.EutxoValidityTransition;
import org.yanoproject.x.eutxo.contracts.EutxoWithdrawalClaim;
import org.yanoproject.x.eutxo.contracts.EutxoWithdrawalConfirmation;
import org.yanoproject.x.eutxo.contracts.EutxoWithdrawalDatum;
import org.yanoproject.x.eutxo.contracts.EutxoWithdrawalRecord;
import org.yanoproject.x.eutxo.testkit.EutxoTestWallet;
import org.yanoproject.x.eutxo.testkit.EutxoTransactionFixtures;
import org.yanoproject.x.eutxo.testkit.MemoryAppState;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EutxoStateMachineTest {
    private static final EutxoTestWallet ALICE = wallet(1);
    private static final EutxoTestWallet BOB = wallet(2);

    @Test
    void sameBlockChainingWorksAndFirstConflictingSpendWins() {
        EutxoStateMachine machine = machine(ALICE.address(), 100);
        MemoryAppState state = new MemoryAppState();

        // Materialize genesis with an empty first block.
        apply(machine, block(1), state);
        EutxoRecord genesis = records(machine, state, ALICE.address()).getFirst();

        Transaction first = EutxoTransactionFixtures.signedPayment(
                genesis.outpoint(),
                ALICE,
                List.of(
                        payment(BOB.address(), 60),
                        payment(ALICE.address(), 40)),
                0,
                0);
        String firstId = TransactionUtil.getTxHash(
                EutxoTransactionFixtures.serialize(first));
        Transaction chained = EutxoTransactionFixtures.signedPayment(
                new EutxoOutpoint(firstId, 0),
                BOB,
                List.of(payment(ALICE.address(), 60)),
                0,
                0);
        Transaction conflict = EutxoTransactionFixtures.signedPayment(
                genesis.outpoint(),
                ALICE,
                List.of(payment(BOB.address(), 100)),
                0,
                0);

        AppMessage firstMessage = message(11, first);
        AppMessage chainedMessage = message(12, chained);
        AppMessage conflictMessage = message(13, conflict);
        apply(machine, block(2, firstMessage, chainedMessage, conflictMessage), state);
        state.committedHeight(2);

        assertThat(records(machine, state, BOB.address())).isEmpty();
        assertThat(records(machine, state, ALICE.address()))
                .extracting(record -> outputCoin(record).longValueExact())
                .containsExactlyInAnyOrder(40L, 60L);
        assertThat(receipt(machine, state, firstMessage).status())
                .isEqualTo(EutxoReceipt.Status.ACCEPTED);
        assertThat(receipt(machine, state, chainedMessage).status())
                .isEqualTo(EutxoReceipt.Status.ACCEPTED);
        assertThat(receipt(machine, state, conflictMessage).status())
                .isEqualTo(EutxoReceipt.Status.REJECTED);
        assertThat(receipt(machine, state, conflictMessage).code())
                .isEqualTo("INPUT_NOT_FOUND");
        List<EutxoTransactionSummary> summaries =
                EutxoTransactionSummary.decodeList(machine.query(
                        EutxoQueryCodec.TRANSACTION_SUMMARIES_PATH,
                        EutxoQueryCodec.summaryPageRequest(0, 10),
                        state));
        assertThat(summaries).hasSize(3);
        assertThat(summaries.getFirst().messageId())
                .isEqualTo(java.util.HexFormat.of().formatHex(
                        conflictMessage.getMessageId()));
        EutxoTransactionSummary accepted =
                EutxoTransactionSummary.decode(machine.query(
                        EutxoQueryCodec.TRANSACTION_SUMMARY_PATH,
                        EutxoQueryCodec.transactionRequest(firstId),
                        state));
        assertThat(accepted.status())
                .isEqualTo(EutxoTransactionSummary.Status.ACCEPTED);
        assertThat(accepted.inputs()).hasSize(1);
        assertThat(accepted.outputs()).extracting(
                        entry -> entry.lovelace().longValueExact())
                .containsExactly(60L, 40L);
    }

    @Test
    void invalidWitnessDoesNotMutateUtxosAndCanBeRetriedAsANewAttempt() {
        EutxoStateMachine machine = machine(ALICE.address(), 50);
        MemoryAppState state = new MemoryAppState();
        apply(machine, block(1), state);
        EutxoRecord genesis = records(machine, state, ALICE.address()).getFirst();

        Transaction wrongSigner = EutxoTransactionFixtures.signedPayment(
                genesis.outpoint(),
                BOB,
                List.of(payment(BOB.address(), 50)),
                0,
                0);
        AppMessage attempt = message(21, wrongSigner);
        byte[] rootBefore = state.stateRoot();
        apply(machine, block(2, attempt), state);

        assertThat(records(machine, state, ALICE.address())).containsExactly(genesis);
        assertThat(receipt(machine, state, attempt).code()).isEqualTo("MISSING_INPUT_WITNESS");
        assertThat(state.stateRoot()).isNotEqualTo(rootBefore); // attempt receipt is committed
        assertThat(machine.query(
                EutxoQueryCodec.TRANSACTION_PATH,
                EutxoQueryCodec.transactionRequest(TransactionUtil.getTxHash(
                        EutxoTransactionFixtures.serialize(wrongSigner))),
                state))
                .isEqualTo(EutxoQueryCodec.optionalReceipt(null));
    }

    @Test
    void replayOnIndependentStateProducesIdenticalRoot() {
        EutxoStateMachine firstMachine = machine(ALICE.address(), 100);
        EutxoStateMachine secondMachine = machine(ALICE.address(), 100);
        MemoryAppState firstState = new MemoryAppState();
        MemoryAppState secondState = new MemoryAppState();
        AppBlock genesisBlock = block(1);
        apply(firstMachine, genesisBlock, firstState);
        apply(secondMachine, genesisBlock, secondState);
        EutxoRecord genesis = records(firstMachine, firstState, ALICE.address()).getFirst();
        Transaction payment = EutxoTransactionFixtures.signedPayment(
                genesis.outpoint(), ALICE, List.of(payment(BOB.address(), 100)), 0, 0);
        AppBlock paymentBlock = block(2, message(31, payment));

        apply(firstMachine, paymentBlock, firstState);
        apply(secondMachine, paymentBlock, secondState);

        assertThat(firstState.sameState(secondState)).isTrue();
        assertThat(firstState.stateRoot()).isEqualTo(secondState.stateRoot());
    }

    /**
     * A V1 payment whose metadata nests 129 lists is decoded and applied as before: the pre-decode CBOR check bounds
     * nesting only by the transaction's own size.
     */
    @Test
    void aPaymentWithDeeplyNestedMetadataIsAppliedAsBefore() throws Exception {
        EutxoStateMachine machine = machine(ALICE.address(), 100);
        MemoryAppState state = new MemoryAppState();
        apply(machine, block(1), state);
        EutxoRecord genesis = records(machine, state, ALICE.address()).getFirst();
        com.bloxbean.cardano.client.metadata.cbor.CBORMetadataList nested =
                new com.bloxbean.cardano.client.metadata.cbor.CBORMetadataList().add("leaf");
        for (int level = 1; level < 129; level++) {
            nested = new com.bloxbean.cardano.client.metadata.cbor.CBORMetadataList().add(nested);
        }
        com.bloxbean.cardano.client.metadata.cbor.CBORMetadata metadata =
                new com.bloxbean.cardano.client.metadata.cbor.CBORMetadata();
        metadata.put(BigInteger.ONE, nested);
        com.bloxbean.cardano.client.transaction.spec.AuxiliaryData auxiliary =
                com.bloxbean.cardano.client.transaction.spec.AuxiliaryData.builder().metadata(metadata).build();
        Transaction unsigned = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(TransactionInput.builder()
                                .transactionId(genesis.outpoint().transactionId())
                                .index(genesis.outpoint().index()).build()))
                        .outputs(List.of(TransactionOutput.builder().address(BOB.address())
                                .value(Value.fromCoin(BigInteger.valueOf(100))).build()))
                        .fee(BigInteger.ZERO)
                        .networkId(NetworkId.TESTNET)
                        .auxiliaryDataHash(auxiliary.getAuxiliaryDataHash())
                        .build())
                .auxiliaryData(auxiliary)
                .isValid(true)
                .build();
        Transaction signed = com.bloxbean.cardano.client.transaction.TransactionSigner.INSTANCE.sign(unsigned,
                ALICE.signingKey());
        AppMessage submitted = message(57, signed);
        apply(machine, block(2, submitted), state);

        assertThat(receipt(machine, state, submitted).status()).as(receipt(machine, state, submitted).code())
                .isEqualTo(EutxoReceipt.Status.ACCEPTED);
        assertThat(records(machine, state, BOB.address())).hasSize(1);
    }

    @Test
    void threeMemberReplayRestartAndSnapshotProduceIdenticalRoots() {
        Map<String, String> settings = Map.of(
                "machines.eutxo.profile", "yano-eutxo-v1",
                "machines.eutxo.expected-profile-digest",
                "2499d01ee7cb0d09d0d498040c6351accd9da83df31666cd4463d0b1722d1212",
                "machines.eutxo.genesis.address", ALICE.address(),
                "machines.eutxo.genesis.lovelace", "100");
        EutxoRecord genesis = EutxoGenesis.from(settings).records().getFirst();
        List<Transaction> corpus = paymentCorpus(genesis);

        StateMachineConformance.Result result =
                StateMachineConformance.builder(new EutxoStateMachineProvider())
                        .chainId("eutxo-conformance")
                        .settings(settings)
                        .blocks(corpus.size())
                        .messagesPerBlock(1)
                        .runs(3)
                        .restartAtHeight(2)
                        .snapshotAtHeight(3)
                        .messageGenerator((height, index, random) ->
                                new StateMachineConformance.CorpusMessage(
                                        EutxoStateMachine.TOPIC,
                                        EutxoTransactionFixtures.serialize(
                                                corpus.get(Math.toIntExact(height - 1)))))
                        .run();

        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        assertThat(result.outcomesPerRun()).hasSize(4);
        result.outcomesPerRun().forEach(outcomes ->
                assertThat(outcomes).containsKeys(1L, 2L, 3L, 4L));
    }

    @Test
    void plutusV3AlwaysSucceedsExecutesThroughScalusAndMutatesExactOutputs()
            throws Exception {
        PlutusV3Script script = PlutusV3Script.builder()
                .type("PlutusScriptV3")
                .cborHex("46450101002499")
                .build();
        String scriptAddress =
                AddressProvider.getEntAddress(script, Networks.testnet()).getAddress();
        Map<String, String> settings = Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.genesis.address", scriptAddress,
                "machines.eutxo.genesis.lovelace", "100",
                "machines.eutxo.genesis.inline-datum-hex",
                PlutusData.unit().serializeToHex());
        EutxoGenesis genesis = EutxoGenesis.from(settings);
        EutxoStateMachine machine = new EutxoStateMachine(
                EutxoProfile.V2,
                genesis,
                new KeyPaymentTransitionEngine(EutxoProfile.V2));
        MemoryAppState state = new MemoryAppState();
        apply(machine, block(1), state);

        Transaction spend = plutusSpend(
                genesis.records().getFirst().outpoint(), script, ALICE.address(), 100);
        AppMessage submitted = message(41, spend);
        apply(machine, block(2, submitted), state);

        EutxoReceipt receipt = receipt(machine, state, submitted);
        assertThat(receipt.status()).isEqualTo(EutxoReceipt.Status.ACCEPTED);
        assertThat(records(machine, state, scriptAddress)).isEmpty();
        assertThat(records(machine, state, ALICE.address())).hasSize(1);
    }

    @Test
    void rejectedPlutusEvaluationHasStableCodeAndDoesNotSpendInput()
            throws Exception {
        PlutusV3Script script = PlutusV3Script.builder()
                .type("PlutusScriptV3")
                .cborHex("46450101002499")
                .build();
        String scriptAddress =
                AddressProvider.getEntAddress(script, Networks.testnet()).getAddress();
        Map<String, String> settings = Map.of(
                "machines.eutxo.genesis.address", scriptAddress,
                "machines.eutxo.genesis.lovelace", "100",
                "machines.eutxo.genesis.inline-datum-hex",
                PlutusData.unit().serializeToHex());
        EutxoGenesis genesis = EutxoGenesis.from(settings);
        EutxoStateMachine machine = new EutxoStateMachine(
                EutxoProfile.V2,
                genesis,
                new KeyPaymentTransitionEngine(
                        EutxoProfile.V2,
                        com.bloxbean.cardano.client.crypto.config.CryptoConfiguration
                                .INSTANCE.getSigningProvider(),
                        (transaction, inputs) -> PlutusV3Evaluator.Evaluation.reject(
                                "PLUTUS_VALIDATION_FAILED", "bounded rejection")));
        MemoryAppState state = new MemoryAppState();
        apply(machine, block(1), state);
        AppMessage submitted = message(42, plutusSpend(
                genesis.records().getFirst().outpoint(), script, ALICE.address(), 100));

        apply(machine, block(2, submitted), state);

        assertThat(receipt(machine, state, submitted).code())
                .isEqualTo("PLUTUS_VALIDATION_FAILED");
        assertThat(records(machine, state, scriptAddress)).hasSize(1);
        assertThat(records(machine, state, ALICE.address())).isEmpty();
    }

    @Test
    void scriptInputCannotBeSpentWithoutAPlutusWitness() throws Exception {
        PlutusV3Script script = PlutusV3Script.builder()
                .type("PlutusScriptV3")
                .cborHex("46450101002499")
                .build();
        String scriptAddress =
                AddressProvider.getEntAddress(script, Networks.testnet()).getAddress();
        Map<String, String> settings = Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.genesis.address", scriptAddress,
                "machines.eutxo.genesis.lovelace", "100",
                "machines.eutxo.genesis.inline-datum-hex",
                PlutusData.unit().serializeToHex());
        EutxoGenesis genesis = EutxoGenesis.from(settings);
        EutxoStateMachine machine = (EutxoStateMachine)
                new EutxoStateMachineProvider().create(context(settings));
        MemoryAppState state = new MemoryAppState();
        apply(machine, block(1), state);
        Transaction unsigned = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(TransactionInput.builder()
                                .transactionId(genesis.transactionId())
                                .index(0)
                                .build()))
                        .outputs(List.of(TransactionOutput.builder()
                                .address(ALICE.address())
                                .value(Value.fromCoin(BigInteger.valueOf(100)))
                                .build()))
                        .fee(BigInteger.ZERO)
                        .networkId(NetworkId.TESTNET)
                        .build())
                .isValid(true)
                .build();
        AppMessage submitted = message(43, unsigned);

        apply(machine, block(2, submitted), state);

        assertThat(receipt(machine, state, submitted).code())
                .isEqualTo("SCRIPT_WITNESS_MISSING");
        assertThat(records(machine, state, scriptAddress)).hasSize(1);
    }

    /**
     * The stable-vault deposit with {@code depositorSigned=false} written as the two-byte simple value {@code f8 14}
     * still yields one deposit record: the pre-decode check leaves simple-value forms to the decoder.
     */
    @Test
    void aDepositClaimWithATwoByteFalseStillYieldsOneDepositRecord() throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        EutxoStateMachine machine = (EutxoStateMachine) new EutxoStateMachineProvider().create(context(Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", vaultAddress,
                "machines.eutxo.bridge.vault-script-hash", vaultScriptHash)));
        MemoryAppState state = new MemoryAppState();
        EutxoDepositClaim claim = depositClaim(vaultAddress, vaultScriptHash, BigInteger.valueOf(25));
        assertThat(claim.depositorSigned()).isFalse();
        byte[] encoded = claim.encode();
        assertThat(encoded[encoded.length - 1]).isEqualTo((byte) 0xf4);
        byte[] twoByteFalse = Arrays.copyOf(encoded, encoded.length + 1);
        twoByteFalse[encoded.length - 1] = (byte) 0xf8;
        twoByteFalse[encoded.length] = 0x14;
        L1Observation observation = L1Observation.transaction("bridge-deposits",
                java.util.HexFormat.of().parseHex(claim.acceptedOutpoint().transactionId()), claim.l1Slot(),
                claim.l1BlockHash(), twoByteFalse);

        apply(machine, block(1, observationMessage(52, observation)), state);

        assertThat(state.get(EutxoStateKeys.deposit(claim.acceptedOutpoint()))).isPresent();
        assertThat(records(machine, state, ALICE.address())).hasSize(1);
    }

    /**
     * Q1: a stable-vault deposit claim prefixed with an indefinite-length tag ({@code df}) was read as one tagged
     * array by the decoder before the pre-decode check, and credited; it still credits one record.
     */
    @Test
    void aDepositClaimPrefixedWithAnIndefiniteTagStillCreditsOneRecord() throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        EutxoStateMachine machine = (EutxoStateMachine) new EutxoStateMachineProvider().create(context(Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", vaultAddress,
                "machines.eutxo.bridge.vault-script-hash", vaultScriptHash)));
        MemoryAppState state = new MemoryAppState();
        EutxoDepositClaim claim = depositClaim(vaultAddress, vaultScriptHash, BigInteger.valueOf(25));
        byte[] encoded = claim.encode();
        byte[] tagged = new byte[encoded.length + 1];
        tagged[0] = (byte) 0xdf;
        System.arraycopy(encoded, 0, tagged, 1, encoded.length);
        L1Observation observation = L1Observation.transaction("bridge-deposits",
                java.util.HexFormat.of().parseHex(claim.acceptedOutpoint().transactionId()), claim.l1Slot(),
                claim.l1BlockHash(), tagged);

        apply(machine, block(1, observationMessage(53, observation)), state);

        assertThat(state.get(EutxoStateKeys.deposit(claim.acceptedOutpoint()))).isPresent();
        assertThat(records(machine, state, ALICE.address())).hasSize(1);
    }

    @Test
    void stableVaultObservationCreditsExactlyOnceAndUpdatesReserveAtomically()
            throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        Map<String, String> settings = Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", vaultAddress,
                "machines.eutxo.bridge.vault-script-hash", vaultScriptHash);
        EutxoStateMachine machine = (EutxoStateMachine)
                new EutxoStateMachineProvider().create(context(settings));
        MemoryAppState state = new MemoryAppState();
        TransactionOutput mirroredOutput = TransactionOutput.builder()
                .address(ALICE.address())
                .value(Value.fromCoin(BigInteger.valueOf(25)))
                .build();
        byte[] outputCbor =
                com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.serialize(
                        mirroredOutput.serialize());
        EutxoDepositClaim claim = new EutxoDepositClaim(
                EutxoDepositClaim.ABI_VERSION,
                "eutxo-test",
                new EutxoOutpoint("22".repeat(32), 1),
                100,
                fill(32, 3),
                vaultAddress,
                vaultScriptHash,
                outputCbor,
                ALICE.address(),
                outputCbor,
                fill(32, 4),
                new EutxoOutpoint("33".repeat(32), 0),
                1_000);
        L1Observation observation = L1Observation.transaction(
                "bridge-deposits",
                java.util.HexFormat.of().parseHex("22".repeat(32)),
                100,
                fill(32, 3),
                claim.encode());
        AppMessage deposit = observationMessage(51, observation);

        assertThat(machine.validate(deposit).isAccepted()).isTrue();
        apply(machine, block(1, deposit, deposit), state);

        assertThat(records(machine, state, ALICE.address()))
                .singleElement()
                .satisfies(record -> {
                    assertThat(record.origin()).isEqualTo(EutxoRecord.Origin.L1_DEPOSIT);
                    assertThat(record.outpoint()).isEqualTo(claim.mirroredOutpoint());
                });
        EutxoDepositRecord retained = state.get(
                        EutxoStateKeys.deposit(claim.acceptedOutpoint()))
                .map(EutxoDepositRecord::decode)
                .orElseThrow();
        assertThat(retained.claim()).isEqualTo(claim);
        EutxoReserve reserve = state.get(EutxoStateKeys.reserve(EutxoReserve.LOVELACE))
                .map(EutxoReserve::decode)
                .orElseThrow();
        assertThat(reserve.stableVault()).isEqualTo(BigInteger.valueOf(25));
        assertThat(reserve.spendableMirrored()).isEqualTo(BigInteger.valueOf(25));
    }

    @Test
    void aKeyBindingThatCannotApplyLeavesTheDepositCreditedWithoutAKey() throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        EutxoStateMachine machine = (EutxoStateMachine) new EutxoStateMachineProvider().create(context(Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", vaultAddress,
                "machines.eutxo.bridge.vault-script-hash", vaultScriptHash)));
        MemoryAppState state = new MemoryAppState();
        EutxoDepositClaim plain = depositClaim(vaultAddress, vaultScriptHash, BigInteger.valueOf(25));
        // Signed by its depositor, but this chain selects no L2 authorization profile. Applying it used to throw,
        // which stalls the chain for good; now the deposit is credited and no key is registered.
        EutxoDepositClaim bound = new EutxoDepositClaim(
                plain.abiVersion(), plain.chainId(), plain.acceptedOutpoint(), plain.l1Slot(), plain.l1BlockHash(),
                plain.vaultAddress(), plain.vaultScriptHash(), plain.acceptedOutputCbor(), plain.l2Address(),
                plain.mirroredOutputCbor(), plain.depositNonce(), plain.stagingOutpoint(), plain.refundDeadline(),
                new com.bloxbean.cardano.client.address.Address(ALICE.address()).getPaymentCredentialHash()
                        .orElseThrow(),
                new EutxoL2KeyBinding("zeroj-jubjub-dev-v1", 1, fill(32, 6)), true);

        apply(machine, block(1, observationMessage(65, depositObservation(bound))), state);

        assertThat(records(machine, state, ALICE.address())).singleElement()
                .satisfies(record -> assertThat(record.outpoint()).isEqualTo(bound.mirroredOutpoint()));
        assertThat(state.get(EutxoStateKeys.deposit(bound.acceptedOutpoint()))).isPresent();
        assertThat(state.get(EutxoStateKeys.l2Key(java.util.HexFormat.of().formatHex(
                bound.depositorKeyHash())))).isEmpty();
        assertThat(notice(machine, state, bound)).satisfies(notice -> {
            assertThat(notice.outcome()).isEqualTo(EutxoDepositNotice.Outcome.CREDITED_WITHOUT_KEY_BINDING);
            assertThat(notice.reason()).isEqualTo("KEY_BINDING_PROFILE");
        });
    }

    private static EutxoDepositNotice notice(EutxoStateMachine machine, MemoryAppState state,
                                             EutxoDepositClaim claim) {
        return EutxoQueryCodec.decodeOptionalDepositNotice(machine.query(EutxoQueryCodec.DEPOSIT_NOTICE_PATH,
                EutxoQueryCodec.depositRequest(claim.acceptedOutpoint()), state));
    }

    private static EutxoIgnoredConfirmations ignored(EutxoStateMachine machine, MemoryAppState state) {
        return EutxoQueryCodec.decodeOptionalIgnoredConfirmations(machine.query(
                EutxoQueryCodec.IGNORED_CONFIRMATIONS_PATH, new byte[0], state));
    }

    @Test
    void anL2KeyBindingRegistersOnlyForADepositorSignedOwnedAddressWithoutAConflict() throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        String profileId = "zeroj-jubjub-dev-v1";
        EutxoValidityCommitmentEngine engine = new EutxoValidityCommitmentEngine() {
            @Override public String id() { return "stub-validity"; }
            @Override public String profileDigest() { return "00".repeat(32); }
            @Override public String authorizationProfile() { return profileId; }
            @Override public String authorizationProfileDigest() { return "11".repeat(32); }
            @Override public EutxoValidityCommitment genesis() {
                return new EutxoValidityCommitment(new byte[32], new byte[]{1});
            }
            @Override public EutxoValidityCommitment commit(EutxoValidityTransition transition) {
                return new EutxoValidityCommitment(new byte[32], new byte[]{1});
            }
        };
        EutxoValidityCommitmentProvider provider = new EutxoValidityCommitmentProvider() {
            @Override public String id() { return "stub-validity"; }
            @Override public EutxoValidityCommitmentEngine create(String chainId, EutxoProfile profile,
                                                                  Map<String, String> settings) {
                return engine;
            }
        };
        EutxoStateMachine machine = (EutxoStateMachine) new EutxoStateMachineProvider(provider).create(context(Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", vaultAddress,
                "machines.eutxo.bridge.vault-script-hash", vaultScriptHash,
                "machines.eutxo.validity.enabled", "true",
                "machines.eutxo.validity.provider", "stub-validity")));
        MemoryAppState state = new MemoryAppState();
        byte[] alice = credential(ALICE.address());
        byte[] bob = credential(BOB.address());

        // Signed by Alice for Alice's own address: registers. Unsigned for Bob: does not. Signed by Alice but
        // naming Bob's address (the other half of the old attack): does not. A second, different signed binding
        // for Alice conflicts with her registration: does not replace it. Every deposit is still credited.
        EutxoDepositClaim registered = boundClaim(0x51, ALICE.address(), alice, 0x61, true, vaultAddress);
        EutxoDepositClaim unsigned = boundClaim(0x52, BOB.address(), bob, 0x62, false, vaultAddress);
        EutxoDepositClaim notOwner = boundClaim(0x53, BOB.address(), alice, 0x63, true, vaultAddress);
        EutxoDepositClaim conflicting = boundClaim(0x54, ALICE.address(), alice, 0x64, true, vaultAddress);
        long height = 1;
        for (EutxoDepositClaim claim : List.of(registered, unsigned, notOwner, conflicting)) {
            apply(machine, block(height, observationMessage(0x70 + (int) height, depositObservation(claim))), state);
            height++;
        }

        assertThat(EutxoL2KeyRegistration.decode(state.get(EutxoStateKeys.l2Key(
                java.util.HexFormat.of().formatHex(alice))).orElseThrow()).publicKey())
                .isEqualTo(fill(32, 0x61));
        assertThat(state.get(EutxoStateKeys.l2Key(java.util.HexFormat.of().formatHex(bob)))).isEmpty();
        for (EutxoDepositClaim claim : List.of(registered, unsigned, notOwner, conflicting)) {
            assertThat(state.get(EutxoStateKeys.deposit(claim.acceptedOutpoint()))).isPresent();
        }

        // Signed by Alice for a script-controlled L2 address: a script has no key to bind, so nothing registers,
        // even under Alice's own credential, and the deposit is still credited.
        String scriptAddress = AddressProvider.getEntAddress(Credential.fromScript(alice), Networks.testnet())
                .toBech32();
        EutxoDepositClaim scriptBound = boundClaim(0x56, scriptAddress, alice, 0x66, true, vaultAddress);
        apply(machine, block(height, observationMessage(0x7e, depositObservation(scriptBound))), state);
        height++;
        assertThat(EutxoL2KeyRegistration.decode(state.get(EutxoStateKeys.l2Key(
                HexFormat.of().formatHex(alice))).orElseThrow()).publicKey())
                .isEqualTo(fill(32, 0x61));
        assertThat(state.get(EutxoStateKeys.deposit(scriptBound.acceptedOutpoint()))).isPresent();

        // A one-byte Bech32 payload claims a key-hash payment part but has no credential bytes; extracting the
        // credential throws, which must not fail the block.
        String truncated = "addr_test1vqylkdml";
        EutxoDepositClaim odd = boundClaim(0x55, truncated, alice, 0x65, true, vaultAddress);
        apply(machine, block(height, observationMessage(0x7f, depositObservation(odd))), state);
        assertThat(state.get(EutxoStateKeys.deposit(odd.acceptedOutpoint()))).isPresent();

        // Each binding that was not applied leaves a notice with its reason; the registered one leaves none.
        assertThat(notice(machine, state, registered)).isNull();
        assertThat(notice(machine, state, unsigned).reason()).isEqualTo("KEY_BINDING_UNSIGNED");
        assertThat(notice(machine, state, notOwner).reason()).isEqualTo("KEY_BINDING_DEPOSITOR");
        assertThat(notice(machine, state, conflicting).reason()).isEqualTo("KEY_BINDING_CONFLICT");
        assertThat(notice(machine, state, odd).reason()).isEqualTo("KEY_BINDING_INVALID");
        EutxoDepositClaim script = boundClaim(0x56,
                "addr_test1wzn5ee2qaqvly3hx7e0nk3vhm240n5muq3plhjcnvx9ppjgf62u6a", alice, 0x66, true, vaultAddress);
        apply(machine, block(height + 1, observationMessage(0x7e, depositObservation(script))), state);
        assertThat(notice(machine, state, script).reason()).isEqualTo("KEY_BINDING_ADDRESS");
        for (EutxoDepositClaim claim : List.of(unsigned, notOwner, conflicting, odd, script)) {
            assertThat(notice(machine, state, claim).outcome())
                    .isEqualTo(EutxoDepositNotice.Outcome.CREDITED_WITHOUT_KEY_BINDING);
        }
    }

    private static byte[] credential(String address) {
        return new com.bloxbean.cardano.client.address.Address(address).getPaymentCredentialHash().orElseThrow();
    }

    private static EutxoDepositClaim boundClaim(int outpointByte, String l2Address, byte[] depositor, int keyByte,
                                                boolean signed, String vaultAddress) throws Exception {
        byte[] output = com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.serialize(
                TransactionOutput.builder().address(l2Address).value(Value.fromCoin(BigInteger.valueOf(25)))
                        .build().serialize());
        return new EutxoDepositClaim(EutxoDepositClaim.ABI_VERSION, "eutxo-test",
                new EutxoOutpoint(String.format("%02x", outpointByte).repeat(32), 0), 100 + outpointByte,
                fill(32, outpointByte), vaultAddress, "11".repeat(28), output, l2Address, output,
                fill(32, outpointByte), new EutxoOutpoint("33".repeat(32), outpointByte), 1_000, depositor,
                new EutxoL2KeyBinding("zeroj-jubjub-dev-v1", 1, fill(32, keyByte)), signed);
    }

    @Test
    void signedWithdrawalBecomesIrrevocableAndExactL1ConfirmationReconcilesReserve()
            throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        String withdrawalAddress = BOB.address();
        Map<String, String> settings = Map.ofEntries(
                Map.entry("machines.eutxo.profile", EutxoProfile.V2.id()),
                Map.entry("machines.eutxo.bridge.observer-id", "bridge-deposits"),
                Map.entry("machines.eutxo.bridge.vault-address", vaultAddress),
                Map.entry("machines.eutxo.bridge.vault-script-hash", vaultScriptHash),
                Map.entry("machines.eutxo.bridge.confirmation-observer-id",
                        "bridge-withdrawals"),
                Map.entry("machines.eutxo.bridge.withdrawal-address", withdrawalAddress),
                Map.entry("machines.eutxo.bridge.epoch", "7"),
                Map.entry("machines.eutxo.bridge.max-withdrawal-lovelace", "25"),
                Map.entry("machines.eutxo.bridge.max-pending-withdrawals", "2"),
                Map.entry("machines.eutxo.bridge.withdrawals-paused", "false"));
        EutxoStateMachine machine = (EutxoStateMachine)
                new EutxoStateMachineProvider().create(context(settings));
        MemoryAppState state = new MemoryAppState();
        EutxoDepositClaim depositClaim = depositClaim(
                vaultAddress, vaultScriptHash, BigInteger.valueOf(25));
        L1Observation depositObservation = L1Observation.transaction(
                "bridge-deposits",
                java.util.HexFormat.of().parseHex(
                        depositClaim.acceptedOutpoint().transactionId()),
                depositClaim.l1Slot(),
                depositClaim.l1BlockHash(),
                depositClaim.encode());
        apply(machine, block(1, observationMessage(61, depositObservation)), state);

        EutxoWithdrawalDatum datum = new EutxoWithdrawalDatum(
                1, "eutxo-test", 7, ALICE.address(), fill(32, 6));
        Transaction withdrawal = EutxoTransactionFixtures.signedOutputs(
                depositClaim.mirroredOutpoint(),
                ALICE,
                List.of(TransactionOutput.builder()
                        .address(withdrawalAddress)
                        .value(Value.fromCoin(BigInteger.valueOf(25)))
                        .inlineDatum(PlutusData.deserialize(datum.encode()))
                        .build()),
                0,
                0);
        String withdrawalTxId = TransactionUtil.getTxHash(
                EutxoTransactionFixtures.serialize(withdrawal));
        EutxoWithdrawalClaim claim = new EutxoWithdrawalClaim(
                1,
                "eutxo-test",
                7,
                new EutxoOutpoint(withdrawalTxId, 0),
                ALICE.address(),
                BigInteger.valueOf(25),
                datum.nonce(),
                0,
                2);
        AppMessage withdrawalMessage = message(62, withdrawal);
        apply(machine, block(2, withdrawalMessage), state);

        assertThat(receipt(machine, state, withdrawalMessage).status())
                .isEqualTo(EutxoReceipt.Status.ACCEPTED);
        assertThat(records(machine, state, ALICE.address())).isEmpty();
        assertThat(records(machine, state, withdrawalAddress)).isEmpty();
        EutxoWithdrawalRecord pending = EutxoQueryCodec.decodeOptionalWithdrawalRecord(
                machine.query(
                        EutxoQueryCodec.WITHDRAWAL_PATH,
                        EutxoQueryCodec.withdrawalRequest(claim.claimId()),
                        state));
        assertThat(pending.status()).isEqualTo(EutxoWithdrawalRecord.Status.PENDING);
        assertThat(EutxoQueryCodec.decodeDepositRecords(machine.query(
                EutxoQueryCodec.DEPOSITS_PATH,
                EutxoQueryCodec.lifecyclePageRequest(0, 10),
                state))).extracting(record -> record.claim().acceptedOutpoint())
                .containsExactly(depositClaim.acceptedOutpoint());
        assertThat(EutxoQueryCodec.decodeCount(machine.query(
                EutxoQueryCodec.DEPOSIT_COUNT_PATH, new byte[0], state)))
                .isEqualTo(1);
        assertThat(EutxoQueryCodec.decodeWithdrawalRecords(machine.query(
                EutxoQueryCodec.WITHDRAWALS_PATH,
                EutxoQueryCodec.lifecyclePageRequest(0, 10),
                state))).extracting(record -> record.claim().claimId())
                .containsExactly(claim.claimId());
        assertThat(EutxoQueryCodec.decodeCount(machine.query(
                EutxoQueryCodec.WITHDRAWAL_COUNT_PATH, new byte[0], state)))
                .isEqualTo(1);
        EutxoReserve pendingReserve = EutxoReserve.decode(
                state.get(EutxoStateKeys.reserve(EutxoReserve.LOVELACE)).orElseThrow());
        assertThat(pendingReserve.spendableMirrored()).isZero();
        assertThat(pendingReserve.pendingWithdrawals()).isEqualTo(BigInteger.valueOf(25));

        // A single-claim confirmation proves no vault spend: a forged one that does not match the claim exactly
        // must be ignored, not halt the bridge.
        EutxoWithdrawalConfirmation forged = new EutxoWithdrawalConfirmation(1, "eutxo-test", 7, claim.claimId(),
                "76".repeat(32), 0, ALICE.address(), BigInteger.valueOf(24), new EutxoOutpoint("76".repeat(32), 1),
                BigInteger.ZERO, 199, fill(32, 6));
        apply(machine, block(3, observationMessage(66, L1Observation.transaction("bridge-withdrawals",
                java.util.HexFormat.of().parseHex("76".repeat(32)), 199, fill(32, 6), forged.encode()))), state);
        assertThat(state.get(EutxoStateKeys.bridgeHalt())).isEmpty();
        assertThat(EutxoQueryCodec.decodeOptionalWithdrawalRecord(machine.query(EutxoQueryCodec.WITHDRAWAL_PATH,
                EutxoQueryCodec.withdrawalRequest(claim.claimId()), state)).status())
                .isEqualTo(EutxoWithdrawalRecord.Status.PENDING);
        assertThat(ignored(machine, state)).isEqualTo(
                new EutxoIgnoredConfirmations(1, "76".repeat(32), "CLAIM_MISMATCH", 3));

        EutxoWithdrawalConfirmation confirmation =
                new EutxoWithdrawalConfirmation(
                        1,
                        "eutxo-test",
                        7,
                        claim.claimId(),
                        "77".repeat(32),
                        0,
                        ALICE.address(),
                        BigInteger.valueOf(25),
                        new EutxoOutpoint("77".repeat(32), 1),
                        BigInteger.ZERO,
                        200,
                        fill(32, 7));
        L1Observation confirmationObservation = L1Observation.transaction(
                "bridge-withdrawals",
                java.util.HexFormat.of().parseHex("77".repeat(32)),
                200,
                fill(32, 7),
                confirmation.encode());
        AppMessage confirmationMessage =
                observationMessage(63, confirmationObservation);
        // The exact payout is confirmed even though the bridge halted while it was in flight: a halt never clears,
        // so dropping it would leave the claim pending forever.
        state.put(EutxoStateKeys.bridgeHalt(), "TEST_HALT".getBytes(StandardCharsets.US_ASCII));
        apply(machine, block(4, confirmationMessage, confirmationMessage), state);

        EutxoWithdrawalRecord confirmed = EutxoQueryCodec.decodeOptionalWithdrawalRecord(
                machine.query(
                        EutxoQueryCodec.WITHDRAWAL_PATH,
                        EutxoQueryCodec.withdrawalRequest(claim.claimId()),
                        state));
        assertThat(confirmed.status()).isEqualTo(EutxoWithdrawalRecord.Status.CONFIRMED);
        assertThat(EutxoQueryCodec.decodeWithdrawalRecords(machine.query(
                EutxoQueryCodec.WITHDRAWALS_PATH,
                EutxoQueryCodec.lifecyclePageRequest(0, 10),
                state))).extracting(EutxoWithdrawalRecord::status)
                .containsExactly(EutxoWithdrawalRecord.Status.CONFIRMED);
        EutxoReserve reconciled = EutxoReserve.decode(
                state.get(EutxoStateKeys.reserve(EutxoReserve.LOVELACE)).orElseThrow());
        assertThat(reconciled.stableVault()).isZero();
        assertThat(reconciled.pendingWithdrawals()).isZero();
        assertThat(reconciled.confirmedWithdrawals()).isEqualTo(BigInteger.valueOf(25));
        // The rest of this test runs unhalted.
        state.delete(EutxoStateKeys.bridgeHalt());

        // A second, different settlement for the confirmed claim (a rebind) is ignored too.
        EutxoWithdrawalConfirmation rebind = new EutxoWithdrawalConfirmation(1, "eutxo-test", 7, claim.claimId(),
                "75".repeat(32), 0, ALICE.address(), BigInteger.valueOf(25), new EutxoOutpoint("75".repeat(32), 1),
                BigInteger.ZERO, 201, fill(32, 5));
        apply(machine, block(5, observationMessage(67, L1Observation.transaction("bridge-withdrawals",
                java.util.HexFormat.of().parseHex("75".repeat(32)), 201, fill(32, 5), rebind.encode()))), state);
        assertThat(state.get(EutxoStateKeys.bridgeHalt())).isEmpty();
        assertThat(EutxoQueryCodec.decodeOptionalWithdrawalRecord(machine.query(EutxoQueryCodec.WITHDRAWAL_PATH,
                EutxoQueryCodec.withdrawalRequest(claim.claimId()), state)).settlementTransactionId())
                .isEqualTo("77".repeat(32));
        assertThat(ignored(machine, state)).isEqualTo(
                new EutxoIgnoredConfirmations(2, "75".repeat(32), "CLAIM_REBIND", 5));
    }

    @Test
    void aConflictingRebindOrAFullAddressCreditsNothingAndAFullAddressRejectsAnL2Payment() throws Exception {
        String vaultAddress = "addr_test1_bridge_vault";
        String vaultScriptHash = "11".repeat(28);
        EutxoStateMachine machine = (EutxoStateMachine) new EutxoStateMachineProvider().create(context(Map.of(
                "machines.eutxo.profile", EutxoProfile.V2.id(),
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", vaultAddress,
                "machines.eutxo.bridge.vault-script-hash", vaultScriptHash)));
        MemoryAppState state = new MemoryAppState();
        EutxoDepositClaim first = depositClaim(vaultAddress, vaultScriptHash, BigInteger.valueOf(25));
        apply(machine, block(1, observationMessage(70, depositObservation(first))), state);

        // The same accepted outpoint with different data credits nothing; the outpoint keeps its first deposit.
        EutxoDepositClaim conflicting = depositClaim(vaultAddress, vaultScriptHash, BigInteger.valueOf(26));
        apply(machine, block(2, observationMessage(71, depositObservation(conflicting))), state);
        assertThat(EutxoReserve.decode(state.get(EutxoStateKeys.reserve(EutxoReserve.LOVELACE)).orElseThrow())
                .stableVault()).isEqualTo(BigInteger.valueOf(25));

        // Fill BOB's address to the profile bound. A deposit to it would make putRecord throw, which stalls
        // the chain; it credits nothing instead, and an L2 payment to it is rejected with a receipt.
        List<EutxoRecord> full = new ArrayList<>();
        for (int index = 0; index < EutxoProfile.V2.maxAddressUtxos(); index++) {
            full.add(new EutxoRecord(new EutxoOutpoint(String.format("%064x", index + 1), 0), BOB.address(),
                    first.mirroredOutputCbor(), EutxoRecord.Origin.L1_DEPOSIT));
        }
        state.put(EutxoStateKeys.addressIndex(BOB.address()), EutxoQueryCodec.records(full));
        TransactionOutput toBob = TransactionOutput.builder()
                .address(BOB.address()).value(Value.fromCoin(BigInteger.valueOf(30))).build();
        byte[] toBobCbor = com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.serialize(toBob.serialize());
        EutxoDepositClaim bobDeposit = new EutxoDepositClaim(EutxoDepositClaim.ABI_VERSION, "eutxo-test",
                new EutxoOutpoint("23".repeat(32), 0), 101, fill(32, 3), vaultAddress, vaultScriptHash, toBobCbor,
                BOB.address(), toBobCbor, fill(32, 8), new EutxoOutpoint("34".repeat(32), 0), 1_000);
        apply(machine, block(3, observationMessage(72, depositObservation(bobDeposit))), state);
        assertThat(state.get(EutxoStateKeys.deposit(bobDeposit.acceptedOutpoint()))).isEmpty();
        assertThat(notice(machine, state, bobDeposit)).satisfies(notice -> {
            assertThat(notice.outcome()).isEqualTo(EutxoDepositNotice.Outcome.UNCREDITED);
            assertThat(notice.reason()).isEqualTo("ADDRESS_FULL");
            assertThat(notice.height()).isEqualTo(3);
        });
        assertThat(notice(machine, state, first)).isNull();

        Transaction payment = EutxoTransactionFixtures.signedOutputs(first.mirroredOutpoint(), ALICE,
                List.of(TransactionOutput.builder().address(BOB.address())
                        .value(Value.fromCoin(BigInteger.valueOf(25))).build()), 0, 0);
        AppMessage paymentMessage = message(73, payment);
        apply(machine, block(4, paymentMessage), state);
        EutxoReceipt receipt = receipt(machine, state, paymentMessage);
        assertThat(receipt.status()).isEqualTo(EutxoReceipt.Status.REJECTED);
        assertThat(receipt.code()).isEqualTo("EUTXO_ADDRESS_BOUND");
        assertThat(records(machine, state, ALICE.address())).hasSize(1);
    }

    private static L1Observation depositObservation(EutxoDepositClaim claim) {
        return L1Observation.transaction("bridge-deposits",
                java.util.HexFormat.of().parseHex(claim.acceptedOutpoint().transactionId()),
                claim.l1Slot(), claim.l1BlockHash(), claim.encode());
    }

    @Test
    void invalidWithdrawalPauseFlagFailsClosed() {
        Map<String, String> settings = Map.of(
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", "addr_test1vault",
                "machines.eutxo.bridge.vault-script-hash", "11".repeat(28),
                "machines.eutxo.bridge.confirmation-observer-id", "bridge-withdrawals",
                "machines.eutxo.bridge.withdrawal-address", BOB.address(),
                "machines.eutxo.bridge.withdrawals-paused", "yes");

        assertThatThrownBy(() -> new EutxoStateMachineProvider().create(context(settings)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("true or false");
    }

    @Test
    void unknownSingleClaimConfirmationIsIgnoredWithoutHaltingTheBridge() {
        Map<String, String> settings = Map.of(
                "machines.eutxo.bridge.observer-id", "bridge-deposits",
                "machines.eutxo.bridge.vault-address", "addr_test1vault",
                "machines.eutxo.bridge.vault-script-hash", "11".repeat(28),
                "machines.eutxo.bridge.confirmation-observer-id", "bridge-withdrawals",
                "machines.eutxo.bridge.withdrawal-address", BOB.address(),
                "machines.eutxo.bridge.epoch", "1");
        EutxoStateMachine machine = (EutxoStateMachine)
                new EutxoStateMachineProvider().create(context(settings));
        MemoryAppState state = new MemoryAppState();
        EutxoWithdrawalConfirmation unknown = new EutxoWithdrawalConfirmation(
                1,
                "eutxo-test",
                1,
                "88".repeat(32),
                "99".repeat(32),
                0,
                ALICE.address(),
                BigInteger.ONE,
                new EutxoOutpoint("99".repeat(32), 1),
                BigInteger.TEN,
                300,
                fill(32, 9));
        L1Observation observation = L1Observation.transaction(
                "bridge-withdrawals",
                java.util.HexFormat.of().parseHex("99".repeat(32)),
                300,
                fill(32, 9),
                unknown.encode());

        // A single-claim confirmation proves no vault spend, so anyone can fabricate one for any claim id.
        apply(machine, block(1, observationMessage(64, observation)), state);

        assertThat(state.get(EutxoStateKeys.bridgeHalt())).isEmpty();
        assertThat(ignored(machine, state)).isEqualTo(
                new EutxoIgnoredConfirmations(1, "99".repeat(32), "UNKNOWN_CLAIM", 1));

        // A confirmation for another bridge epoch is rejected by the ledger: counted as NOT_THIS_BRIDGE, with
        // the transaction id taken from the observation's anchor.
        EutxoWithdrawalConfirmation otherEpoch = new EutxoWithdrawalConfirmation(1, "eutxo-test", 2,
                "88".repeat(32), "9b".repeat(32), 0, ALICE.address(), BigInteger.ONE,
                new EutxoOutpoint("9b".repeat(32), 1), BigInteger.TEN, 301, fill(32, 9));
        apply(machine, block(2, observationMessage(68, L1Observation.transaction("bridge-withdrawals",
                java.util.HexFormat.of().parseHex("9b".repeat(32)), 301, fill(32, 9), otherEpoch.encode()))), state);
        assertThat(ignored(machine, state)).isEqualTo(
                new EutxoIgnoredConfirmations(2, "9b".repeat(32), "NOT_THIS_BRIDGE", 2));

        // While the bridge is halted, a confirmation that matches no pending claim is ignored for that reason.
        state.put(EutxoStateKeys.bridgeHalt(), "TEST_HALT".getBytes(StandardCharsets.US_ASCII));
        apply(machine, block(3, observationMessage(69, observation)), state);
        assertThat(ignored(machine, state)).isEqualTo(
                new EutxoIgnoredConfirmations(3, "99".repeat(32), "UNKNOWN_CLAIM", 3));
    }

    private static EutxoDepositClaim depositClaim(
            String vaultAddress,
            String vaultScriptHash,
            BigInteger lovelace
    ) throws Exception {
        TransactionOutput mirroredOutput = TransactionOutput.builder()
                .address(ALICE.address())
                .value(Value.fromCoin(lovelace))
                .build();
        byte[] outputCbor =
                com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.serialize(
                        mirroredOutput.serialize());
        return new EutxoDepositClaim(
                EutxoDepositClaim.ABI_VERSION,
                "eutxo-test",
                new EutxoOutpoint("22".repeat(32), 1),
                100,
                fill(32, 3),
                vaultAddress,
                vaultScriptHash,
                outputCbor,
                ALICE.address(),
                outputCbor,
                fill(32, 4),
                new EutxoOutpoint("33".repeat(32), 0),
                1_000);
    }

    private static List<Transaction> paymentCorpus(EutxoRecord genesis) {
        List<Transaction> transactions = new ArrayList<>();
        EutxoOutpoint input = genesis.outpoint();
        EutxoTestWallet owner = ALICE;
        for (int index = 0; index < 4; index++) {
            EutxoTestWallet receiver = owner == ALICE ? BOB : ALICE;
            Transaction transaction = EutxoTransactionFixtures.signedPayment(
                    input, owner, List.of(payment(receiver.address(), 100)), 0, 0);
            transactions.add(transaction);
            input = new EutxoOutpoint(
                    TransactionUtil.getTxHash(EutxoTransactionFixtures.serialize(transaction)),
                    0);
            owner = receiver;
        }
        return List.copyOf(transactions);
    }

    private static EutxoStateMachine machine(String address, long lovelace) {
        Map<String, String> settings = Map.of(
                "machines.eutxo.profile", "yano-eutxo-v1",
                "machines.eutxo.genesis.address", address,
                "machines.eutxo.genesis.lovelace", Long.toString(lovelace));
        return (EutxoStateMachine) new EutxoStateMachineProvider().create(context(settings));
    }

    private static AppStateMachineContext context(Map<String, String> settings) {
        return new AppStateMachineContext() {
            @Override
            public String chainId() {
                return "eutxo-test";
            }

            @Override
            public Map<String, String> settings() {
                return settings;
            }
        };
    }

    private static List<EutxoRecord> records(
            EutxoStateMachine machine,
            MemoryAppState state,
            String address
    ) {
        return EutxoQueryCodec.decodeRecords(machine.query(
                EutxoQueryCodec.ADDRESS_PATH,
                EutxoQueryCodec.addressRequest(address),
                state));
    }

    private static EutxoReceipt receipt(
            EutxoStateMachine machine,
            MemoryAppState state,
            AppMessage message
    ) {
        return EutxoQueryCodec.decodeOptionalReceipt(machine.query(
                EutxoQueryCodec.ATTEMPT_PATH,
                message.getMessageId(),
                state));
    }

    private static BigInteger outputCoin(EutxoRecord record) {
        try {
            return com.bloxbean.cardano.client.transaction.spec.TransactionOutput.deserialize(
                    com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.deserialize(
                            record.outputCbor()))
                    .getValue()
                    .getCoin();
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static EutxoTransactionFixtures.Payment payment(String address, long lovelace) {
        return new EutxoTransactionFixtures.Payment(address, BigInteger.valueOf(lovelace));
    }

    private static Transaction plutusSpend(
            EutxoOutpoint input,
            PlutusV3Script script,
            String receiver,
            long lovelace
    ) throws Exception {
        Redeemer redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(0)
                .data(PlutusData.unit())
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.valueOf(14_000_000))
                        .steps(BigInteger.valueOf(10_000_000_000L))
                        .build())
                .build();
        CostMdls costModels = new CostMdls();
        costModels.add(CostModelUtil.PlutusV3CostModel);
        TransactionBody body = TransactionBody.builder()
                .inputs(List.of(TransactionInput.builder()
                        .transactionId(input.transactionId())
                        .index(input.index())
                        .build()))
                .outputs(List.of(TransactionOutput.builder()
                        .address(receiver)
                        .value(Value.fromCoin(BigInteger.valueOf(lovelace)))
                        .build()))
                .fee(BigInteger.ZERO)
                .networkId(NetworkId.TESTNET)
                .scriptDataHash(ScriptDataHashGenerator.generate(
                        List.of(redeemer), List.of(), costModels))
                .build();
        return Transaction.builder()
                .body(body)
                .witnessSet(TransactionWitnessSet.builder()
                        .plutusV3Scripts(List.of(script))
                        .redeemers(List.of(redeemer))
                        .build())
                .isValid(true)
                .build();
    }

    private static EutxoTestWallet wallet(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return EutxoTestWallet.fromSeed(seed);
    }

    private static byte[] fill(int length, int value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static AppMessage observationMessage(int idByte, L1Observation observation) {
        byte[] id = fill(32, idByte);
        return AppMessage.builder()
                .version(1)
                .messageId(id)
                .chainId("eutxo-test")
                .topic(observation.topic())
                .sender(new byte[32])
                .senderSeq(idByte)
                .expiresAt(Long.MAX_VALUE)
                .body(observation.encode())
                .authScheme(0)
                .authProof(new byte[64])
                .build();
    }

    private static AppMessage message(int idByte, Transaction transaction) {
        byte[] id = new byte[32];
        Arrays.fill(id, (byte) idByte);
        return AppMessage.builder()
                .version(1)
                .messageId(id)
                .chainId("eutxo-test")
                .topic(EutxoStateMachine.TOPIC)
                .sender(new byte[32])
                .senderSeq(idByte)
                .expiresAt(Long.MAX_VALUE)
                .body(EutxoTransactionFixtures.serialize(transaction))
                .authScheme(0)
                .authProof(new byte[64])
                .build();
    }

    private static void apply(
            EutxoStateMachine machine,
            AppBlock block,
            MemoryAppState state
    ) {
        machine.apply(AppBlockExecutionContext.fromValidatedBlock(block), state,
                org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter
                        .rejecting("unused"));
    }

    private static AppBlock block(long height, AppMessage... messages) {
        return new AppBlock(
                AppBlock.BLOCK_VERSION,
                "eutxo-test",
                height,
                new byte[32],
                0,
                new byte[0],
                height,
                new byte[32],
                new byte[32],
                List.of(messages),
                new byte[32],
                FinalityCert.empty());
    }
}
