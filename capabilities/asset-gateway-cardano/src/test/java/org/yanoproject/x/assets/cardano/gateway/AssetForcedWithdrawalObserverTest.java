package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.clientlib.eval.SlotConfig;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalObservationV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.BLOCK_HASH;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.CHAIN;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.DOMAIN;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.GENESIS;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.SLOT;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.block;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.bytes;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.constr;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.filled;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.integer;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.lovelace;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.output;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.token;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.tx;

/**
 * ADR-059 D8g R1, R4: the {@code asset-forced-withdrawal-v1} observer. A request mint and a burn are built as real
 * transactions, evaluated against the compiled, parameterized {@code ForcedInboxValidator}, serialized into real block
 * bytes and parsed by the node's block parser before the observer reads them; the model-level cases cover what the
 * script cannot produce (malformed datums, tokens elsewhere) and the observer's purity and identity.
 */
class AssetForcedWithdrawalObserverTest {
    static final SlotConfig SLOTS = new SlotConfig(0, 0, 1_000);
    static final byte[] EXIT_POLICY = filled(28, 0x72);
    /** The thread validator's hash: the thread token's name and the thread address (carrier-token provenance). */
    static final byte[] EXIT_HASH = filled(28, 0x73);
    static final byte[] REQUESTER = filled(28, 0xa7);
    static final String REQUESTER_ADDRESS = AddressProvider.getEntAddress(Credential.fromKey(REQUESTER),
            Networks.testnet()).getAddress();
    static final byte[] ACCOUNT = filled(28, 0xac);
    static final Hash32 VAULT = SettlementFixtures.USDM_ID;
    static final PlutusV3Script INBOX_SCRIPT;
    static final byte[] INBOX_HASH;

    static {
        Program inbox = AssetSettlementTasksTest.template("ForcedInboxValidator").applyParams(
                PlutusData.bytes(DOMAIN.bytes()), PlutusData.bytes(filled(28, 0x51)), PlutusData.bytes(new byte[0]),
                PlutusData.bytes(filled(28, 0x52)), PlutusData.bytes(HexFormat.of().parseHex(GENESIS)),
                PlutusData.bytes("asset-payments".getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes("mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes(filled(32, 0x44)), PlutusData.bytes(EXIT_POLICY),
                PlutusData.bytes("ap/forced/".getBytes(StandardCharsets.US_ASCII)), PlutusData.integer(600_000));
        INBOX_SCRIPT = JulcScriptAdapter.fromProgram(inbox);
        INBOX_HASH = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(inbox));
    }

    static final String INBOX = SettlementFixtures.enterprise(INBOX_HASH);
    static final String POLICY_HEX = HexFormat.of().formatHex(INBOX_HASH);

    static Map<String, String> settings() {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("type", AssetForcedWithdrawalObserverProvider.TYPE);
        settings.put("domain.address-network-id", "0");
        settings.put("domain.network-magic", "42");
        settings.put("domain.chain-id", CHAIN);
        settings.put("domain.genesis-id", GENESIS);
        settings.put("forced-inbox.policy-id", POLICY_HEX);
        return settings;
    }

    final Map<String, com.bloxbean.cardano.client.api.model.Utxo> l1 = new LinkedHashMap<>();

    // ------------------------------------------------------------------ real transactions

    static com.bloxbean.cardano.client.plutus.spec.PlutusData datum(Optional<BigInteger> amount, long postedAtMs) {
        ConstrPlutusData amountData = amount.map(value -> ConstrPlutusData.of(0, BigIntPlutusData.of(value)))
                .orElse(ConstrPlutusData.of(1));
        return ConstrPlutusData.of(0, BytesPlutusData.of(ACCOUNT), BytesPlutusData.of(VAULT.bytes()), amountData,
                BytesPlutusData.of(SettlementFixtures.raw(SettlementFixtures.ALICE)), BytesPlutusData.of(REQUESTER),
                BigIntPlutusData.of(BigInteger.valueOf(postedAtMs)));
    }

    com.bloxbean.cardano.client.api.model.Utxo utxo(String txHash, int index, String address, long lovelace,
                                                    List<com.bloxbean.cardano.client.api.model.Amount> assets,
                                                    String inlineDatum) {
        List<com.bloxbean.cardano.client.api.model.Amount> amounts = new ArrayList<>();
        amounts.add(com.bloxbean.cardano.client.api.model.Amount.lovelace(BigInteger.valueOf(lovelace)));
        amounts.addAll(assets);
        com.bloxbean.cardano.client.api.model.Utxo utxo = new com.bloxbean.cardano.client.api.model.Utxo();
        utxo.setTxHash(txHash);
        utxo.setOutputIndex(index);
        utxo.setAddress(address);
        utxo.setAmount(amounts);
        utxo.setInlineDatum(inlineDatum);
        l1.put(txHash + "#" + index, utxo);
        return utxo;
    }

    static ExUnits units() {
        return ExUnits.builder().mem(BigInteger.valueOf(10_000_000)).steps(BigInteger.valueOf(5_000_000_000L)).build();
    }

    static byte[] serialize(Transaction tx) {
        try {
            return tx.serialize();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Evaluates every script of {@code cbor} with the compiled inbox; throws unless all pass. */
    List<EvaluationResult> evaluate(byte[] cbor) {
        UtxoSupplier supplier = new UtxoSupplier() {
            @Override
            public List<com.bloxbean.cardano.client.api.model.Utxo> getPage(String address, Integer count,
                                                                            Integer page, OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<com.bloxbean.cardano.client.api.model.Utxo> getTxOutput(String txHash, int index) {
                return Optional.ofNullable(l1.get(txHash + "#" + index));
            }
        };
        ProtocolParamsSupplier params = AssetSettlementTasksTest::params;
        JulcTransactionEvaluator evaluator = new JulcTransactionEvaluator(supplier, params,
                hash -> hash.equals(POLICY_HEX) ? Optional.of(INBOX_SCRIPT) : Optional.empty(), SLOTS);
        try {
            Transaction tx = Transaction.deserialize(cbor);
            Set<com.bloxbean.cardano.client.api.model.Utxo> inputs = new HashSet<>();
            List<TransactionInput> all = new ArrayList<>(tx.getBody().getInputs());
            if (tx.getBody().getReferenceInputs() != null) all.addAll(tx.getBody().getReferenceInputs());
            if (tx.getBody().getCollateral() != null) all.addAll(tx.getBody().getCollateral());
            for (TransactionInput input : all) {
                supplier.getTxOutput(input.getTransactionId(), input.getIndex()).ifPresent(inputs::add);
            }
            Result<List<EvaluationResult>> result = evaluator.evaluateTx(cbor, inputs);
            if (!result.isSuccessful()) throw new IllegalStateException("phase 2: " + result.getResponse());
            return result.getValue();
        } catch (IllegalStateException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    record Minted(byte[] cbor, Hash32 txId, Hash32 requestId, ForcedWithdrawalDatumV1 datum, long inboxLovelace) {
    }

    /** A request mint (R1): the seed input names the token, one output at the inbox, signed by the requester. */
    Minted mint(int seedByte, Optional<BigInteger> amount) throws Exception {
        String seed = HexFormat.of().formatHex(filled(32, seedByte));
        utxo(seed, 0, REQUESTER_ADDRESS, 20_000_000, List.of(), null);
        Hash32 requestId = GatewayIds.forcedRequestId(Hash32.ofHex(seed), 0);
        long ttl = 1_000;
        long postedAtMs = ttl * 1_000; // SLOTS: slot 0 at time 0, one-second slots
        com.bloxbean.cardano.client.plutus.spec.PlutusData datum = datum(amount, postedAtMs);
        MultiAsset token = new MultiAsset(POLICY_HEX, List.of(new Asset("0x" + requestId.hex(), BigInteger.ONE)));
        long inboxLovelace = 2_000_000;
        TransactionOutput inbox = TransactionOutput.builder().address(INBOX)
                .value(Value.builder().coin(BigInteger.valueOf(inboxLovelace)).multiAssets(List.of(token)).build())
                .inlineDatum(datum).build();
        TransactionOutput change = TransactionOutput.builder().address(REQUESTER_ADDRESS)
                .value(Value.builder().coin(BigInteger.valueOf(17_000_000)).build()).build();
        TransactionBody body = TransactionBody.builder()
                .inputs(List.of(new TransactionInput(seed, 0)))
                .outputs(List.of(inbox, change))
                .fee(BigInteger.valueOf(1_000_000))
                .ttl(ttl)
                .validityStartInterval(ttl - 300)
                .mint(List.of(token))
                .collateral(List.of(new TransactionInput(seed, 0)))
                .requiredSigners(List.of(REQUESTER))
                .build();
        TransactionWitnessSet witnesses = new TransactionWitnessSet();
        witnesses.setRedeemers(List.of(Redeemer.builder().tag(RedeemerTag.Mint).index(BigInteger.ZERO)
                .data(ConstrPlutusData.of(0)).exUnits(units()).build()));
        Transaction tx = Transaction.builder().body(body).witnessSet(witnesses).isValid(true).build();
        byte[] cbor = serialize(tx);
        assertThat(evaluate(cbor)).as("the compiled inbox accepts the request mint").isNotEmpty();
        Hash32 txId = Hash32.ofHex(TransactionUtil.getTxHash(tx));
        utxo(txId.hex(), 0, INBOX, inboxLovelace, List.of(new com.bloxbean.cardano.client.api.model.Amount(
                POLICY_HEX + requestId.hex(), BigInteger.ONE)), HexFormat.of().formatHex(datum.serializeToBytes()));
        return new Minted(cbor, txId, requestId, ForcedWithdrawalDatumV1.decode(datum.serializeToBytes())
                .orElseThrow(), inboxLovelace);
    }

    /** The R2 exit-mode burn: spends the inbox output with the thread in EXIT, refunding the requester. */
    byte[] burnInExitMode(Minted minted) throws Exception {
        String thread = HexFormat.of().formatHex(filled(32, 0xe7));
        utxo(thread, 0, SettlementFixtures.enterprise(EXIT_HASH), 2_000_000, List.of(
                new com.bloxbean.cardano.client.api.model.Amount(HexFormat.of().formatHex(EXIT_POLICY)
                        + HexFormat.of().formatHex(EXIT_HASH), BigInteger.ONE)), HexFormat.of().formatHex(
                ConstrPlutusData.of(1, BytesPlutusData.of(filled(32, 0x5f)), BigIntPlutusData.of(3),
                        BigIntPlutusData.of(5)).serializeToBytes()));
        String fee = HexFormat.of().formatHex(filled(32, 0xfe));
        utxo(fee, 0, REQUESTER_ADDRESS, 5_000_000, List.of(), null);
        MultiAsset burn = new MultiAsset(POLICY_HEX, List.of(new Asset("0x" + minted.requestId().hex(),
                BigInteger.ONE.negate())));
        List<TransactionInput> inputs = new ArrayList<>(List.of(new TransactionInput(minted.txId().hex(), 0),
                new TransactionInput(fee, 0)));
        inputs.sort((a, b) -> a.getTransactionId().compareTo(b.getTransactionId()));
        int inboxIndex = inputs.get(0).getTransactionId().equals(minted.txId().hex()) ? 0 : 1;
        TransactionBody body = TransactionBody.builder()
                .inputs(inputs)
                .outputs(List.of(TransactionOutput.builder().address(REQUESTER_ADDRESS)
                        .value(Value.builder().coin(BigInteger.valueOf(6_000_000)).build()).build()))
                .fee(BigInteger.valueOf(1_000_000))
                .ttl(2_000)
                .validityStartInterval(1_900)
                .mint(List.of(burn))
                .referenceInputs(List.of(new TransactionInput(thread, 0)))
                .collateral(List.of(new TransactionInput(fee, 0)))
                .build();
        TransactionWitnessSet witnesses = new TransactionWitnessSet();
        witnesses.setRedeemers(List.of(
                Redeemer.builder().tag(RedeemerTag.Spend).index(BigInteger.valueOf(inboxIndex))
                        .data(ConstrPlutusData.of(1)).exUnits(units()).build(),
                Redeemer.builder().tag(RedeemerTag.Mint).index(BigInteger.ZERO)
                        .data(ConstrPlutusData.of(1)).exUnits(units()).build()));
        Transaction tx = Transaction.builder().body(body).witnessSet(witnesses).isValid(true).build();
        byte[] cbor = serialize(tx);
        assertThat(evaluate(cbor)).as("the compiled inbox accepts the exit-mode burn").isNotEmpty();
        return cbor;
    }

    @Test
    void aRealRequestMintAndItsBurnAreReportedFromParsedBlockBytes() throws Exception {
        Minted exact = mint(0x31, Optional.of(BigInteger.valueOf(40)));
        Minted all = mint(0x32, Optional.empty());
        byte[] burn = burnInExitMode(exact);
        Block block = L1BlockBytes.parse(L1BlockBytes.blockOf(77, SLOT, List.of(exact.cbor(), all.cbor(), burn)));
        AssetForcedWithdrawalObserver observer = new AssetForcedWithdrawalObserver("forced", settings());
        List<L1Observation> observations = observer.observe(SLOT, BLOCK_HASH, block);

        assertThat(observations).hasSize(3);
        ForcedWithdrawalObservationV1 first = ForcedWithdrawalObservationV1.decode(observations.get(0).claim());
        assertThat(first).isEqualTo(ForcedWithdrawalObservationV1.request(DOMAIN, exact.txId(), 0, SLOT,
                Hash32.of(BLOCK_HASH), exact.requestId(), Optional.of(exact.datum())));
        assertThat(first.request().orElseThrow().amount()).contains(BigInteger.valueOf(40));
        assertThat(first.request().orElseThrow().requesterKeyHash()).isEqualTo(REQUESTER);
        assertThat(observations.get(0).eventOrdinal()).isZero();
        assertThat(((L1Observation.TransactionAnchor) observations.get(0).anchor()).transactionHash())
                .isEqualTo(exact.txId().bytes());

        ForcedWithdrawalObservationV1 second = ForcedWithdrawalObservationV1.decode(observations.get(1).claim());
        assertThat(second.requestId()).isEqualTo(all.requestId());
        assertThat(second.request().orElseThrow().all()).isTrue();

        ForcedWithdrawalObservationV1 burned = ForcedWithdrawalObservationV1.decode(observations.get(2).claim());
        assertThat(burned.kind()).isEqualTo(ForcedWithdrawalObservationV1.Kind.BURN);
        assertThat(burned.requestId()).isEqualTo(exact.requestId());
        // One output: the burn's ordinal is past every output index.
        assertThat(observations.get(2).eventOrdinal()).isEqualTo(1);

        // Block-pure: the same block gives the same observations on every member, every time.
        assertThat(new AssetForcedWithdrawalObserver("forced", settings()).observe(SLOT, BLOCK_HASH, block))
                .isEqualTo(observations);
    }

    // ------------------------------------------------------------------ the model

    static com.bloxbean.cardano.yaci.core.model.Amount request(Hash32 requestId) {
        return token(POLICY_HEX, requestId.bytes(), 1);
    }

    static byte[] wellFormed() {
        return constr(0, bytes(ACCOUNT), bytes(VAULT.bytes()), constr(1), bytes(filled(29, 0x61)), bytes(REQUESTER),
                integer(7));
    }

    @Test
    void aMalformedRequestIsReportedWithoutARequestNeverSilently() {
        Hash32 id = Hash32.of(filled(32, 0x91));
        Witnesses none = Witnesses.builder().build();
        com.bloxbean.cardano.yaci.core.model.TransactionBody shortAccount = tx(0x61, List.of(), output(INBOX,
                constr(0, bytes(filled(27, 1)), bytes(VAULT.bytes()), constr(1), bytes(filled(29, 0x61)),
                        bytes(REQUESTER), integer(7)), lovelace(2_000_000), request(id)));
        com.bloxbean.cardano.yaci.core.model.TransactionBody noDatum = tx(0x62, List.of(), output(INBOX, null,
                lovelace(2_000_000), request(Hash32.of(filled(32, 0x92)))));
        com.bloxbean.cardano.yaci.core.model.TransactionBody good = tx(0x63, List.of(), output(SettlementFixtures.BOB,
                null, lovelace(1)), output(INBOX, wellFormed(), lovelace(2_000_000), request(Hash32.of(filled(32,
                0x93)))));
        List<L1Observation> observations = new AssetForcedWithdrawalObserver("forced", settings()).observe(SLOT,
                BLOCK_HASH, block(List.of(), List.of(shortAccount, noDatum, good), List.of(none, none, none)));
        assertThat(observations).hasSize(3);
        assertThat(ForcedWithdrawalObservationV1.decode(observations.get(0).claim()).request()).isEmpty();
        assertThat(ForcedWithdrawalObservationV1.decode(observations.get(0).claim()).requestId()).isEqualTo(id);
        assertThat(ForcedWithdrawalObservationV1.decode(observations.get(1).claim()).request()).isEmpty();
        ForcedWithdrawalObservationV1 third = ForcedWithdrawalObservationV1.decode(observations.get(2).claim());
        assertThat(third.request()).isPresent();
        assertThat(observations.get(2).eventOrdinal()).as("the inbox output's index").isEqualTo(1);
    }

    @Test
    void onlyTheInboxAddressTheRequestTokenAndValidTransactionsAreRead() {
        Witnesses none = Witnesses.builder().build();
        Hash32 id = Hash32.of(filled(32, 0x95));
        // A token of the policy elsewhere, a look-alike at the inbox without the token, another policy's token.
        com.bloxbean.cardano.yaci.core.model.TransactionBody elsewhere = tx(0x71, List.of(),
                output(SettlementFixtures.ALICE, wellFormed(), lovelace(2_000_000), request(id)));
        com.bloxbean.cardano.yaci.core.model.TransactionBody lookAlike = tx(0x72, List.of(),
                output(INBOX, wellFormed(), lovelace(2_000_000)));
        com.bloxbean.cardano.yaci.core.model.TransactionBody foreign = tx(0x73, List.of(),
                output(INBOX, wellFormed(), lovelace(2_000_000), token("ee".repeat(28), id.bytes(), 1)));
        // Two request tokens in one output, and a name that is not a request id.
        com.bloxbean.cardano.yaci.core.model.TransactionBody two = tx(0x74, List.of(), output(INBOX, wellFormed(),
                lovelace(2_000_000), request(id), request(Hash32.of(filled(32, 0x96)))));
        com.bloxbean.cardano.yaci.core.model.TransactionBody shortName = tx(0x75, List.of(), output(INBOX,
                wellFormed(), lovelace(2_000_000), token(POLICY_HEX, filled(31, 1), 1)));
        AssetForcedWithdrawalObserver observer = new AssetForcedWithdrawalObserver("forced", settings());
        assertThat(observer.observe(SLOT, BLOCK_HASH, block(List.of(), List.of(elsewhere, lookAlike, foreign, two,
                shortName), List.of(none, none, none, none, none)))).isEmpty();
        // A phase-2-invalid transaction's outputs and mint never exist.
        com.bloxbean.cardano.yaci.core.model.TransactionBody real = tx(0x76, List.of(token(POLICY_HEX, id.bytes(), -1)),
                output(INBOX, wellFormed(), lovelace(2_000_000), request(Hash32.of(filled(32, 0x97)))));
        assertThat(observer.observe(SLOT, BLOCK_HASH, block(List.of(0), List.of(real), List.of(none)))).isEmpty();
        assertThat(observer.observe(SLOT, BLOCK_HASH, block(List.of(), List.of(real), List.of(none)))).hasSize(2);
    }

    @Test
    void burnsAreReportedPerTokenInByteOrderPastTheOutputs() {
        Hash32 low = Hash32.of(filled(32, 0x10));
        Hash32 high = Hash32.of(filled(32, 0xf0));
        com.bloxbean.cardano.yaci.core.model.TransactionBody burn = tx(0x81, List.of(token(POLICY_HEX, high.bytes(),
                -1), token(POLICY_HEX, low.bytes(), -1), token("ee".repeat(28), low.bytes(), -1)),
                output(SettlementFixtures.ALICE, null, lovelace(4_000_000)),
                output(SettlementFixtures.BOB, null, lovelace(1_000_000)));
        List<L1Observation> observations = new AssetForcedWithdrawalObserver("forced", settings()).observe(SLOT,
                BLOCK_HASH, block(List.of(), List.of(burn), List.of(Witnesses.builder().build())));
        assertThat(observations).hasSize(2);
        assertThat(observations.get(0).eventOrdinal()).isEqualTo(2);
        assertThat(ForcedWithdrawalObservationV1.decode(observations.get(0).claim()).requestId()).isEqualTo(low);
        assertThat(observations.get(1).eventOrdinal()).isEqualTo(3);
        assertThat(ForcedWithdrawalObservationV1.decode(observations.get(1).claim()).requestId()).isEqualTo(high);
    }

    @Test
    void theIdentityPinsTheDomainAndTheInboxAndUnknownSettingsFailStartup() {
        AssetForcedWithdrawalObserverProvider provider = new AssetForcedWithdrawalObserverProvider();
        assertThat(provider.type()).isEqualTo("asset-forced-withdrawal-v1");
        byte[] identity = provider.consensusIdentity("forced", settings()).canonicalIdentityBytes();
        assertThat(provider.consensusIdentity("forced", settings()).claimSchema())
                .isEqualTo(ForcedWithdrawalObservationV1.CLAIM_SCHEMA);
        assertThat(provider.consensusIdentity("forced", settings()).canonicalIdentityBytes()).isEqualTo(identity);
        Map<String, String> other = settings();
        other.put("forced-inbox.policy-id", "ab".repeat(28));
        assertThat(provider.consensusIdentity("forced", other).canonicalIdentityBytes()).isNotEqualTo(identity);
        Map<String, String> chain = settings();
        chain.put("domain.chain-id", "payments-2");
        assertThat(provider.consensusIdentity("forced", chain).canonicalIdentityBytes()).isNotEqualTo(identity);
        Map<String, String> unknown = settings();
        unknown.put("forced-inbox.address", INBOX);
        assertThatThrownBy(() -> provider.create("forced", unknown)).isInstanceOf(IllegalArgumentException.class);
        Map<String, String> missing = settings();
        missing.remove("forced-inbox.policy-id");
        assertThatThrownBy(() -> provider.create("forced", missing)).isInstanceOf(IllegalArgumentException.class);
    }
}
