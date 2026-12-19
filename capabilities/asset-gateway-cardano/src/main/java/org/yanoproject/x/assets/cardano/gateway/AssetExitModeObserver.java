package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import org.yanoproject.x.assets.cardano.support.ObserverIdentity;
import org.yanoproject.x.assets.cardano.support.ValidTransactions;
import org.yanoproject.x.assets.contracts.ExitModeObservationV1;
import org.yanoproject.x.assets.contracts.ExitThreadPlacementV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.api.appchain.l1view.L1ObserverConsensusIdentity;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;

/**
 * The exit-mode observer {@code asset-exit-mode-v1} (ADR-059 D8g §3, ADR-065 D5, D16). For every phase-2-valid
 * transaction that does not mint the pinned thread policy it reports each output that
 * <ul>
 *   <li>holds exactly one token of the pinned exit-mode thread policy, named with the pinned thread validator's
 *       hash, at quantity 1;</li>
 *   <li>sits at an enterprise address whose payment credential is the pinned thread validator;</li>
 *   <li>carries the inline datum {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)}, decoded strictly
 *       ({@code Constr 1} of exactly a 32-byte root and two unsigned integers).</li>
 * </ul>
 * The policy is one-shot, mints its token only at the enterprise address of the script the token's name names, and
 * the token never leaves the thread validator, whose only spend is {@code EnterExitMode} from {@code NORMAL}, so such
 * an output is the domain's freeze ({@link ExitModeObservationV1}); exit mode is terminal, and the consumer records
 * the first finalized one. A look-alike without the token, a token under another name, or a token elsewhere is never
 * reported.
 *
 * <p>Gateway readiness gates: in the transaction that mints the pinned thread policy it reports the thread's placement
 * ({@link ExitThreadPlacementV1}): the output holding exactly that one token, named with the pinned thread validator's
 * hash, at quantity 1, at that validator's enterprise address, with the inline datum exactly {@code NORMAL}. The payments
 * ledger credits no deposit before it. A thread minted under another name or elsewhere is never placed.
 * {@code eventOrdinal} is the thread output's index. It is a pure function of the block: it reads no ledger state
 * (I51) and never throws on L1 content.
 */
final class AssetExitModeObserver implements L1Observer {
    static final String IDENTITY_TAG = "yano-x-asset-exit-mode-observer-v2";
    private static final int ENTERPRISE_SCRIPT_TYPE = 7;

    private final String observerId;
    private final AssetExitModeSettings settings;
    private final ObserverCounters counters = new ObserverCounters();

    AssetExitModeObserver(String observerId, Map<String, String> settings) {
        if (observerId == null || observerId.isBlank()) throw new IllegalArgumentException("observer id is required");
        L1Observation.transaction(observerId, new byte[Hash32.BYTES], 0, 0, new byte[Hash32.BYTES], new byte[0]);
        this.observerId = observerId;
        this.settings = AssetExitModeSettings.parse(Objects.requireNonNull(settings, "settings"));
    }

    @Override
    public String observerId() {
        return observerId;
    }

    AssetExitModeSettings settings() {
        return settings;
    }

    L1ObserverConsensusIdentity consensusIdentity() {
        return new L1ObserverConsensusIdentity(ExitModeObservationV1.VERSION, ExitModeObservationV1.CLAIM_SCHEMA, 1,
                ObserverIdentity.encode(IDENTITY_TAG, settings.identityFields()));
    }

    @Override
    public List<L1Observation> observe(long slot, byte[] blockHash, Block block) {
        if (block == null || blockHash == null || blockHash.length != Hash32.BYTES || slot < 0) return List.of();
        counters.block(slot);
        Hash32 blockId = Hash32.of(blockHash);
        List<L1Observation> observations = new ArrayList<>();
        for (ValidTransactions.Indexed indexed : ValidTransactions.of(block)) {
            TransactionBody transaction = indexed.body();
            Hash32 txId = L1Tx.txId(transaction.getTxHash());
            if (txId == null || transaction.getOutputs() == null) continue;
            List<L1Tx.Token> minted = L1Tx.tokensOf(transaction.getMint(), settings.policyHex());
            if (minted == null) continue;
            boolean bootstrap = !minted.isEmpty(); // the bootstrap mints and places a NORMAL thread
            List<TransactionOutput> outputs = transaction.getOutputs();
            for (int index = 0; index < outputs.size(); index++) {
                byte[] claim;
                try {
                    claim = bootstrap ? placement(outputs.get(index), index, txId, slot, blockId)
                            : claim(outputs.get(index), index, txId, slot, blockId);
                } catch (RuntimeException unreadable) {
                    counters.count("unreadable");
                    continue; // deterministic on every member; never a halt (I2)
                }
                if (claim == null) continue;
                counters.count(bootstrap ? "placed" : "exit");
                observations.add(L1Observation.transaction(observerId, txId.bytes(), index, slot, blockHash, claim));
            }
        }
        return List.copyOf(observations);
    }

    private byte[] claim(TransactionOutput output, int index, Hash32 txId, long slot, Hash32 blockId) {
        if (!holdsThread(output)) return null;
        Optional<ExitDatum> exit = decodeExit(L1Tx.inlineDatum(output.getInlineDatum()));
        if (exit.isEmpty()) return null; // NORMAL, or anything that is not a well-formed EXIT
        return new ExitModeObservationV1(txId, index, slot, blockId, exit.get().frozenRoot(),
                exit.get().frozenHeight(), exit.get().frozenAtMs()).encode();
    }

    /** The placement of the thread a bootstrap mints: the thread output with exactly {@code NORMAL}. */
    private byte[] placement(TransactionOutput output, int index, Hash32 txId, long slot, Hash32 blockId) {
        if (!holdsThread(output)) return null;
        if (!org.yanoproject.x.assets.cardano.support.settlement.ExitModeDatums.isNormal(
                L1Tx.inlineDatum(output.getInlineDatum()))) {
            return null;
        }
        return new ExitThreadPlacementV1(txId, index, slot, blockId).encode();
    }

    /**
     * Exactly one token of the pinned policy, named with the pinned thread validator's hash, at quantity 1, at that
     * validator's enterprise address.
     */
    private boolean holdsThread(TransactionOutput output) {
        if (output == null || output.getAddress() == null) return false;
        List<L1Tx.Token> tokens = L1Tx.tokensOf(output.getAmounts(), settings.policyHex());
        if (tokens == null || tokens.size() != 1) return false;
        L1Tx.Token token = tokens.getFirst();
        if (!Arrays.equals(token.name(), settings.scriptHash()) || !BigInteger.ONE.equals(token.quantity())) {
            return false;
        }
        byte[] address = L1Tx.addressBytes(output.getAddress());
        return address != null && address.length == 29 && ((address[0] & 0xff) >>> 4) == ENTERPRISE_SCRIPT_TYPE
                && Arrays.equals(Arrays.copyOfRange(address, 1, 29), settings.scriptHash());
    }

    /** A strictly decoded {@code EXIT(frozenRoot, frozenHeight, frozenAtMs)} datum. */
    record ExitDatum(Hash32 frozenRoot, long frozenHeight, long frozenAtMs) {
    }

    /**
     * The one strict decoder of the exit-mode thread's {@code EXIT} datum ({@code ExitModeDatums.decodeExit}, shared
     * with the reconciliation's thread check and the user's exits, ADR-065 Q39): {@code Constr 1} of exactly a 32-byte
     * root and two unsigned integers below 2^63. Anything else, {@code NORMAL} included, is empty.
     */
    static Optional<ExitDatum> decodeExit(byte[] datum) {
        return org.yanoproject.x.assets.cardano.support.settlement.ExitModeDatums.decodeExit(datum)
                .map(exit -> new ExitDatum(exit.frozenRoot(), exit.frozenHeight(), exit.frozenAtMs()));
    }

    @Override
    public Map<String, Object> status() {
        return Map.of(
                "type", AssetExitModeObserverProvider.TYPE,
                "threadPolicyId", settings.policyHex(),
                "claimSchema", ExitModeObservationV1.CLAIM_SCHEMA,
                "observed", counters.snapshot());
    }
}
