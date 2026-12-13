package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import org.yanoproject.x.assets.cardano.support.ObserverIdentity;
import org.yanoproject.x.assets.cardano.support.ValidTransactions;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1;
import org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1.Reason;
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
 * The shard bootstrap observer {@code asset-shard-bootstrap-v1} (ADR-059 D8c, D8h §3). For every phase-2-valid
 * transaction that mints a configured vault's one-shot shard thread policy it reports whether the bootstrap is
 * verified: the mint is exactly the 16 names {@code [i] ‖ vaultScriptHash}, {@code i} in {@code 0x00..0x0F}, at +1,
 * every output holding a token of the policy holds exactly that one token at quantity 1 and no other native asset,
 * sits at the vault's pinned shard address and carries {@code ShardDatumV1(1, i, 32 zero bytes)} for its own index
 * {@code i} (judged on the decoded datum), and all 16 shards have their output. The shard script is its own thread
 * policy and enforces the address and the datum (carrier-token provenance); the observer also checks that the tokens
 * name this vault and that every shard has its output. A rejected bootstrap is reported, never silent. The policy is
 * one-shot, so the only authentic mint is the seed-spending one, and the minting transaction itself is the thread
 * authentication.
 *
 * <p>{@code eventOrdinal} is the vault's index in the settings. ADR-065: with an {@code open-vault} block it also
 * verifies the open vault's 16 shards, reported under {@code OpenVaultId} with {@code eventOrdinal}
 * {@link ShardBootstrapObservationV1#OPEN_VAULT_EVENT_ORDINAL} (16), which the payments ledger's credit gate reads. Pure, deterministic, and it never throws on L1
 * content.
 */
final class AssetShardBootstrapObserver implements L1Observer {
    static final String IDENTITY_TAG = "yano-x-asset-shard-bootstrap-observer-v1";

    private final String observerId;
    private final AssetVaultShardSettings settings;

    AssetShardBootstrapObserver(String observerId, Map<String, String> settings) {
        if (observerId == null || observerId.isBlank()) throw new IllegalArgumentException("observer id is required");
        L1Observation.transaction(observerId, new byte[Hash32.BYTES], 0, 0, new byte[Hash32.BYTES], new byte[0]);
        this.observerId = observerId;
        this.settings = AssetVaultShardSettings.parse(Objects.requireNonNull(settings, "settings"));
    }

    @Override
    public String observerId() {
        return observerId;
    }

    L1ObserverConsensusIdentity consensusIdentity() {
        return new L1ObserverConsensusIdentity(ShardBootstrapObservationV1.VERSION,
                ShardBootstrapObservationV1.CLAIM_SCHEMA, 1,
                ObserverIdentity.encode(IDENTITY_TAG, settings.identityFields()));
    }

    @Override
    public List<L1Observation> observe(long slot, byte[] blockHash, Block block) {
        if (block == null || blockHash == null || blockHash.length != Hash32.BYTES || slot < 0) return List.of();
        Hash32 blockId = Hash32.of(blockHash);
        List<L1Observation> observations = new ArrayList<>();
        for (ValidTransactions.Indexed indexed : ValidTransactions.of(block)) {
            TransactionBody transaction = indexed.body();
            Hash32 txId = L1Tx.txId(transaction.getTxHash());
            if (txId == null || transaction.getOutputs() == null) continue;
            for (AssetVaultShardSettings.Vault vault : settings.vaults()) {
                ShardBootstrapObservationV1 claim;
                try {
                    List<L1Tx.Token> minted = L1Tx.tokensOf(transaction.getMint(), vault.shardPolicyHex());
                    if (minted == null || minted.isEmpty()) continue;
                    claim = verify(vault.vaultId(), vault.shardPolicyHex(), vault.shardAddress(), vault.scriptHash(),
                            minted,
                            transaction.getOutputs(), txId, slot, blockId);
                } catch (RuntimeException unreadable) {
                    continue; // deterministic on every member; never a halt (I2)
                }
                observations.add(L1Observation.transaction(observerId, txId.bytes(), vault.index(), slot, blockHash,
                        claim.encode()));
            }
            if (settings.openVault().isPresent()) {
                // ADR-065 D6 (r4, F21): the open vault's 16 shards, under OpenVaultId and event ordinal 16.
                OpenVaultObserverSettings open = settings.openVault().get();
                ShardBootstrapObservationV1 claim;
                try {
                    List<L1Tx.Token> minted = L1Tx.tokensOf(transaction.getMint(), open.shardPolicyHex());
                    if (minted == null || minted.isEmpty()) continue;
                    claim = verify(open.openVaultId(), open.shardPolicyHex(), open.shardAddress(), open.scriptHash(),
                            minted,
                            transaction.getOutputs(), txId, slot, blockId);
                } catch (RuntimeException unreadable) {
                    continue;
                }
                observations.add(L1Observation.transaction(observerId, txId.bytes(),
                        ShardBootstrapObservationV1.OPEN_VAULT_EVENT_ORDINAL, slot, blockHash, claim.encode()));
            }
        }
        return List.copyOf(observations);
    }

    private ShardBootstrapObservationV1 verify(Hash32 vaultId, String shardPolicyHex, String shardAddress,
                                               byte[] vaultScriptHash, List<L1Tx.Token> minted,
                                               List<TransactionOutput> outputs, Hash32 txId, long slot,
                                               Hash32 blockId) {
        Reason reason = exactMint(minted, vaultScriptHash) ? Reason.NONE : Reason.MINT_NOT_EXACT;
        Long[] shards = new Long[ShardBootstrapObservationV1.SHARDS];
        for (int index = 0; index < outputs.size() && reason == Reason.NONE; index++) {
            TransactionOutput output = outputs.get(index);
            List<L1Tx.Token> tokens = output == null ? null
                    : L1Tx.tokensOf(output.getAmounts(), shardPolicyHex);
            if (tokens == null) {
                reason = Reason.NOT_ONE_TOKEN;
            } else if (!tokens.isEmpty()) {
                L1Tx.Token token = tokens.getFirst();
                int name = ShardBackend.shardIndexOf(token.name(), vaultScriptHash);
                Optional<GatewayDatums.ShardDatum> datum = GatewayDatums.shardDatum(
                        L1Tx.inlineDatum(output.getInlineDatum()));
                List<L1Tx.Token> all = L1Tx.tokens(output.getAmounts());
                // The shard holds its thread token and nothing else: a foreign token could only ever leave the shard
                // through a payout's change, which the settlement builders never balance (ADR-059 D8h §3).
                if (tokens.size() != 1 || all == null || all.size() != 1 || !BigInteger.ONE.equals(token.quantity())
                        || name < 0 || name > 15 || shards[name] != null) {
                    reason = Reason.NOT_ONE_TOKEN;
                } else if (!shardAddress.equals(output.getAddress())) {
                    reason = Reason.WRONG_ADDRESS;
                } else if (datum.isEmpty() || datum.get().shardIndex() != name || !datum.get().emptyRoot()) {
                    reason = Reason.BAD_DATUM;
                } else {
                    shards[name] = (long) index;
                }
            }
        }
        if (reason == Reason.NONE && Arrays.stream(shards).anyMatch(Objects::isNull)) reason = Reason.MISSING_SHARD;
        return new ShardBootstrapObservationV1(settings.domain().domainId(), vaultId, txId, slot, blockId,
                reason, reason == Reason.NONE ? List.of(shards) : List.of());
    }

    /** Exactly the names {@code [i] ‖ vaultScriptHash} for {@code i} in {@code 0..15}, each once, at +1. */
    private static boolean exactMint(List<L1Tx.Token> minted, byte[] vaultScriptHash) {
        boolean[] seen = new boolean[ShardBootstrapObservationV1.SHARDS];
        for (L1Tx.Token token : minted) {
            int name = ShardBackend.shardIndexOf(token.name(), vaultScriptHash);
            if (name < 0 || !BigInteger.ONE.equals(token.quantity())) return false;
            if (seen[name]) return false;
            seen[name] = true;
        }
        return minted.size() == ShardBootstrapObservationV1.SHARDS;
    }

    @Override
    public Map<String, Object> status() {
        return Map.of(
                "type", AssetShardBootstrapObserverProvider.TYPE,
                "domainId", settings.domain().domainId().hex(),
                "vaults", settings.vaults().size(),
                "claimSchema", ShardBootstrapObservationV1.CLAIM_SCHEMA);
    }
}
