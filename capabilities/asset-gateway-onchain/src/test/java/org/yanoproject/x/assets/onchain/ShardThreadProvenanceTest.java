package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.Value;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Carrier-token provenance of the nullifier shards: the shard script is its own thread policy, mints the token
 * {@code [i] ‖ V} of shard {@code i} of vault {@code V} only at its own address with the empty root, and keeps it
 * there; the vault pins the shard script hash and counts only the shard tokens that name it.
 */
class ShardThreadProvenanceTest extends OpenVaultTestBase {

    private static Payout settle(List<ClaimFx> claims) {
        Payout payout = new Payout();
        payout.asset = TOKEN;
        payout.shard = 0;
        payout.shardTrie = new ShardTrie(0);
        payout.claims.addAll(claims);
        payout.vaultRedeemer = settleRedeemer(claims, 0);
        payout.anchor = anchorDatum(2, filled(0x55, 32), 120, MEMBERS, THRESHOLD, NOW - HOUR);
        return payout;
    }

    /** {@code tx} with the shard thread token of its shard input and of its shard continuation replaced. */
    private static Tx retokened(Tx tx, Value token) {
        for (int i = 0; i < tx.inputs.size(); i++) {
            Spent spent = tx.inputs.get(i);
            TxOut out = spent.input().resolved();
            if (out.address().equals(GatewayFixtures.scriptAddress(SHARD_HASH))) {
                tx.inputs.set(i, new Spent(new TxInInfo(spent.input().outRef(), new TxOut(out.address(),
                        lovelace(2_000_000).merge(token), out.datum(), Optional.empty())), spent.redeemer()));
            }
        }
        for (int i = 0; i < tx.outputs.size(); i++) {
            TxOut out = tx.outputs.get(i);
            if (out.address().equals(GatewayFixtures.scriptAddress(SHARD_HASH))) {
                tx.outputs.set(i, new TxOut(out.address(), lovelace(2_000_000).merge(token), out.datum(),
                        Optional.empty()));
            }
        }
        return tx;
    }

    /** The bootstrap's shard 0 is exactly the fresh shard a first payout spends, and both scripts accept it. */
    @Test
    void theMintedShardPaysItsFirstClaims() {
        Tx bootstrap = new Tx();
        bootstrap.spend(keyInput(ref(0x6e, 1), 30_000_000L), null);
        Value mint = Value.zero();
        for (int i = 0; i < 16; i++) {
            mint = mint.merge(token(SHARD_POLICY, shardName(i, VAULT_HASH), 1));
            bootstrap.output(out(GatewayFixtures.scriptAddress(SHARD_HASH), lovelace(2_000_000).merge(
                    token(SHARD_POLICY, shardName(i, VAULT_HASH), 1)), shardDatum(i, new byte[32])));
        }
        bootstrap.mint = mint;
        ok(shard(), bootstrap.minting(SHARD_POLICY, PlutusData.integer(0)));

        Scenario first = settle(List.of(userClaim(0, 1, TOKEN), userClaim(0, 2, TOKEN))).build();
        TxOut spentShard = first.tx().inputs.stream().filter(s -> s.input().outRef().equals(first.shardRef()))
                .findFirst().orElseThrow().input().resolved();
        assertThat(spentShard).isEqualTo(bootstrap.outputs.get(0));
        ok(vault(TOKEN), first.vault());
        ok(shard(), first.shard());
        ok(aikenShard(), first.shard());
    }

    /** A shard token naming another vault is not this vault's shard, on every vault script. */
    @Test
    void aShardTokenNamingAnotherVaultIsNotThisVaultsShard() {
        Value foreign = token(SHARD_POLICY, shardName(0, OTHER_VAULT_HASH), 1);
        Scenario honest = settle(List.of(userClaim(0, 3, TOKEN))).build();
        ok(vault(TOKEN), honest.vault());
        Scenario other = settle(List.of(userClaim(0, 3, TOKEN))).build();
        retokened(other.tx(), foreign);
        rejected(vault(TOKEN), other.vault());

        // The pre-provenance one-byte name.
        Scenario bare = settle(List.of(userClaim(0, 3, TOKEN))).build();
        retokened(bare.tx(), token(SHARD_POLICY, new byte[] {0}, 1));
        rejected(vault(TOKEN), bare.vault());

        OpenPayout open = settle();
        open.shard = 0;
        valid(open.tx());
        Tx openOther = retokened(open.tx(), foreign);
        List<Run> runs = runs(openOther);
        for (Backend backend : Backend.values()) {
            for (Run run : runs) {
                assertThat(eval(backend, run).isSuccess()).as("%s %s", backend, run.name()).isFalse();
            }
        }
    }

    /** The shard spend binds to the vault its token names: another vault's spend does not advance it. */
    @Test
    void aShardAdvancesOnlyWithTheVaultItsTokenNames() {
        Scenario scenario = settle(List.of(userClaim(0, 4, TOKEN))).build();
        ok(shard(), scenario.shard());
        Tx moved = scenario.tx();
        for (int i = 0; i < moved.inputs.size(); i++) {
            Spent spent = moved.inputs.get(i);
            if (spent.input().outRef().equals(VAULT_REF)) {
                TxOut out = spent.input().resolved();
                moved.inputs.set(i, new Spent(new TxInInfo(VAULT_REF, new TxOut(GatewayFixtures.scriptAddress(
                        OTHER_VAULT_HASH), out.value(), out.datum(), Optional.empty())), spent.redeemer()));
            }
        }
        rejected(shard(), moved.spending(scenario.shardRef()));
        rejected(aikenShard(), moved.spending(scenario.shardRef()));
    }
}
