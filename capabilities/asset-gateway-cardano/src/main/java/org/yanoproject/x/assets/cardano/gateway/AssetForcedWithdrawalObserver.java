package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import org.yanoproject.x.assets.cardano.support.ObserverIdentity;
import org.yanoproject.x.assets.cardano.support.ValidTransactions;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalObservationV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.api.appchain.l1view.L1ObserverConsensusIdentity;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The forced-withdrawal observer {@code asset-forced-withdrawal-v1} (ADR-059 D8g R1, R4; ADR-065 D18). For every
 * phase-2-valid transaction it reports, as {@link ForcedWithdrawalObservationV1}:
 * <ul>
 *   <li>each output at the exact pinned inbox address (the enterprise address of the inbox hash on the domain
 *       network) carrying exactly one token of the pinned inbox policy, with a 32-byte name and quantity 1: the
 *       request {@code requestId = token name}, with its decoded {@code ForcedWithdrawalV1} inline datum, or with no
 *       request when the datum is missing or not well formed, so the consumer records {@code MALFORMED} rather than
 *       nothing. {@code eventOrdinal} is the output index;</li>
 *   <li>each token of the policy the transaction burns (a negative mint entry with a 32-byte name): R4 pruning.
 *       {@code eventOrdinal} is the output count plus the token's position among the burned names.</li>
 * </ul>
 * The inbox's mint purpose puts each new token in one output at the inbox address and its spend purpose only burns,
 * so a token of the policy exists only at the inbox; an output holding two of them, or a token elsewhere, cannot
 * occur and is counted, not reported. The observer is a pure function of the block: it reads no ledger state and
 * never throws on L1 content (I2); its claims are bounded by the transaction's size.
 */
final class AssetForcedWithdrawalObserver implements L1Observer {
    static final String IDENTITY_TAG = "yano-x-asset-forced-withdrawal-observer-v1";

    private final String observerId;
    private final AssetForcedWithdrawalSettings settings;
    private final byte[] inboxAddress;
    private final ObserverCounters counters = new ObserverCounters();

    AssetForcedWithdrawalObserver(String observerId, Map<String, String> settings) {
        if (observerId == null || observerId.isBlank()) throw new IllegalArgumentException("observer id is required");
        L1Observation.transaction(observerId, new byte[Hash32.BYTES], 0, 0, new byte[Hash32.BYTES], new byte[0]);
        this.observerId = observerId;
        this.settings = AssetForcedWithdrawalSettings.parse(Objects.requireNonNull(settings, "settings"));
        this.inboxAddress = this.settings.inboxAddress();
    }

    @Override
    public String observerId() {
        return observerId;
    }

    AssetForcedWithdrawalSettings settings() {
        return settings;
    }

    L1ObserverConsensusIdentity consensusIdentity() {
        return new L1ObserverConsensusIdentity(ForcedWithdrawalObservationV1.VERSION,
                ForcedWithdrawalObservationV1.CLAIM_SCHEMA, 1,
                ObserverIdentity.encode(IDENTITY_TAG, settings.identityFields()));
    }

    @Override
    public List<L1Observation> observe(long slot, byte[] blockHash, Block block) {
        if (block == null || blockHash == null || blockHash.length != Hash32.BYTES || slot < 0) return List.of();
        counters.block(slot);
        Hash32 blockId = Hash32.of(blockHash);
        Hash32 domain = settings.domain().domainId();
        List<L1Observation> observations = new ArrayList<>();
        for (ValidTransactions.Indexed indexed : ValidTransactions.of(block)) {
            TransactionBody transaction = indexed.body();
            Hash32 txId = L1Tx.txId(transaction.getTxHash());
            if (txId == null || transaction.getOutputs() == null) continue;
            List<TransactionOutput> outputs = transaction.getOutputs();
            List<ForcedWithdrawalObservationV1> claims = new ArrayList<>();
            try {
                for (int index = 0; index < outputs.size(); index++) {
                    request(outputs.get(index), index, txId, slot, blockId, domain).ifPresent(claims::add);
                }
                burns(transaction, outputs.size(), txId, slot, blockId, domain, claims);
            } catch (RuntimeException unreadable) {
                counters.count("unreadable");
                continue; // deterministic on every member; never a halt (I2)
            }
            for (ForcedWithdrawalObservationV1 claim : claims) {
                counters.count(claim.kind() == ForcedWithdrawalObservationV1.Kind.BURN ? "burn"
                        : claim.request().isPresent() ? "request" : "malformed");
                observations.add(L1Observation.transaction(observerId, txId.bytes(), claim.eventOrdinal(), slot,
                        blockHash, claim.encode()));
            }
        }
        return List.copyOf(observations);
    }

    private Optional<ForcedWithdrawalObservationV1> request(TransactionOutput output, int index, Hash32 txId,
                                                            long slot, Hash32 blockId, Hash32 domain) {
        if (output == null) return Optional.empty();
        List<L1Tx.Token> tokens = L1Tx.tokensOf(output.getAmounts(), settings.policyHex());
        if (tokens == null) {
            counters.count("unreadableOutput");
            return Optional.empty();
        }
        if (tokens.isEmpty()) return Optional.empty();
        if (!Arrays.equals(L1Tx.addressBytes(output.getAddress()), inboxAddress)) {
            counters.count("tokenOutsideInbox");
            return Optional.empty();
        }
        if (tokens.size() != 1 || tokens.getFirst().name().length != Hash32.BYTES
                || !BigInteger.ONE.equals(tokens.getFirst().quantity())) {
            counters.count("notOneRequestToken");
            return Optional.empty();
        }
        Optional<ForcedWithdrawalDatumV1> datum = Optional.ofNullable(L1Tx.inlineDatum(output.getInlineDatum()))
                .flatMap(ForcedWithdrawalDatumV1::decode);
        return Optional.of(ForcedWithdrawalObservationV1.request(domain, txId, index, slot, blockId,
                Hash32.of(tokens.getFirst().name()), datum));
    }

    private void burns(TransactionBody transaction, int outputCount, Hash32 txId, long slot, Hash32 blockId,
                       Hash32 domain, List<ForcedWithdrawalObservationV1> claims) {
        List<L1Tx.Token> minted = L1Tx.tokensOf(transaction.getMint(), settings.policyHex());
        if (minted == null) throw new IllegalStateException("unreadable mint");
        List<Hash32> burned = minted.stream()
                .filter(token -> token.quantity().signum() < 0 && token.name().length == Hash32.BYTES)
                .map(token -> Hash32.of(token.name())).distinct().sorted().toList();
        for (int position = 0; position < burned.size(); position++) {
            claims.add(ForcedWithdrawalObservationV1.burn(domain, txId, (long) outputCount + position, slot, blockId,
                    burned.get(position)));
        }
    }

    @Override
    public Map<String, Object> status() {
        return Map.of(
                "type", AssetForcedWithdrawalObserverProvider.TYPE,
                "inboxPolicyId", settings.policyHex(),
                "claimSchema", ForcedWithdrawalObservationV1.CLAIM_SCHEMA,
                "observed", counters.snapshot());
    }
}
