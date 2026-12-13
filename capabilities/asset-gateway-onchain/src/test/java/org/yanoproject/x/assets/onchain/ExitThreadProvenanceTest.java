package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.Address;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.Value;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.DomainStatusV1;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Carrier-token provenance of the exit-mode thread: the thread token is named with the hash of the script it is
 * minted into, and every script that reads the thread (the dedicated vault, the open vault and its exit delegate on
 * both backends, and the forced inbox) looks it up by that name at that script's enterprise address. A token minted
 * elsewhere and later moved to the thread address is not the thread.
 */
class ExitThreadProvenanceTest extends OpenVaultTestBase {
    private static final byte[] SEED_TX = filled(0x6d, 32);
    private static final byte[] HOLDER_KEY = filled(0xd1, 28);
    private static final byte[] HOLDER_ADDRESS = GatewayFixtures.enterpriseKeyAddress(HOLDER_KEY);
    private static final TxInInfo FEE = keyInput(ref(0x6c, 0), 10_000_000L);

    private static Program threadPolicy() {
        return program(ExitModeThreadPolicy.class, PlutusData.bytes(SEED_TX), PlutusData.integer(0));
    }

    private static Value threadToken(byte[] name) {
        return token(EXIT_POLICY, name, 1);
    }

    private static TxOut carrier(Address address, byte[] name, PlutusData datum) {
        return new TxOut(address, lovelace(2_000_000).merge(threadToken(name)),
                new OutputDatum.OutputDatumInline(datum), Optional.empty());
    }

    /** A seed-spending mint of the thread token named {@code name} into {@code carrier}. */
    private static Tx mint(byte[] name, TxOut carrier) {
        Tx tx = new Tx();
        tx.spend(keyInput(ref(0x6d, 0), 10_000_000L), null);
        tx.mint = threadToken(name);
        tx.output(carrier);
        return tx;
    }

    /** {@code tx} with its exit-mode thread reference replaced by {@code threads}. */
    private static Tx withThreads(Tx tx, TxOut... threads) {
        tx.references.removeIf(r -> r.outRef().equals(ref(0x64, 0)));
        for (int i = 0; i < threads.length; i++) {
            tx.reference(new TxInInfo(ref(0x64, i), threads[i]));
        }
        return tx;
    }

    /** A dedicated-vault EXIT-mode payout of one user claim, proved against {@code state}'s root. */
    private static Scenario dedicatedExit(StateTrie state, ClaimFx claim) {
        Payout payout = new Payout();
        payout.asset = TOKEN;
        payout.shard = 0;
        payout.shardTrie = new ShardTrie(0).seed(8);
        payout.claims.add(claim);
        payout.vaultRedeemer = exitRedeemer(List.of(claim), claimProofs(state, List.of(claim)),
                state.proof(STATUS_KEY), 0);
        payout.mode = exitMode(state.root());
        return payout.build();
    }

    private static byte[] active() {
        return statusLeaf(DomainStatusV1.Status.ACTIVE, NOW - 30 * DAY, EXIT_DELAY);
    }

    /** Every open-vault spend and exit-delegate withdrawal of {@code tx} rejects it, on both backends. */
    private void everyOpenScriptRejects(Tx tx) {
        List<Run> runs = runs(tx);
        assertThat(runs).isNotEmpty();
        for (Backend backend : Backend.values()) {
            for (Run run : runs) {
                assertThat(eval(backend, run).isSuccess()).as("%s %s", backend, run.name()).isFalse();
            }
        }
    }

    /** The placements of a thread token that are not the thread, each carrying {@code datum}. */
    private static List<TxOut> placements(PlutusData datum) {
        return List.of(
                // The token named for another script (minted there), moved to the thread address.
                carrier(GatewayFixtures.scriptAddress(EXIT_HASH), OTHER_SCRIPT, datum),
                // A token with the empty name at the thread address.
                carrier(GatewayFixtures.scriptAddress(EXIT_HASH), new byte[0], datum),
                // The right name at the wrong address: another script, a stake part, a key.
                carrier(GatewayFixtures.scriptAddress(OTHER_SCRIPT), EXIT_HASH, datum),
                carrier(GatewayFixtures.scriptAddressWithStake(EXIT_HASH, filled(0x99, 28)), EXIT_HASH, datum),
                carrier(GatewayFixtures.ledgerAddress(HOLDER_ADDRESS), EXIT_HASH, datum));
    }

    @Test
    void exitThreadMustOriginateAtValidator() {
        // The policy refuses a thread minted to a key address, under either name.
        for (byte[] name : new byte[][] {new byte[0], EXIT_HASH}) {
            rejected(threadPolicy(), mint(name, carrier(GatewayFixtures.ledgerAddress(HOLDER_ADDRESS), name,
                    normalMode())).minting(EXIT_POLICY, PlutusData.UNIT));
        }
        // A token minted under another script's name is valid at that script; moved to the thread address with an
        // EXIT datum, it is still not the thread for any vault or delegate.
        TxOut elsewhere = carrier(GatewayFixtures.scriptAddress(OTHER_SCRIPT), OTHER_SCRIPT, normalMode());
        ok(threadPolicy(), mint(OTHER_SCRIPT, elsewhere).minting(EXIT_POLICY, PlutusData.UNIT));

        ClaimFx claim = new ClaimFx(shardId(0, 40), 0, 900_000L, 1_500_000L, HOLDER_ADDRESS, 140, NOW - DAY);
        StateTrie state = stateWith(64, active(), TOKEN_VAULT, TOKEN, List.of(claim));
        TxOut real = carrier(GatewayFixtures.scriptAddress(EXIT_HASH), EXIT_HASH, exitMode(state.root()));

        Scenario honest = dedicatedExit(state, claim);
        withThreads(honest.tx(), real);
        ok(vault(TOKEN), honest.vault());
        for (TxOut placed : placements(exitMode(state.root()))) {
            Scenario scenario = dedicatedExit(state, claim);
            withThreads(scenario.tx(), placed);
            rejected(vault(TOKEN), scenario.vault());
        }

        valid(exitInExitMode().tx());
        OpenRefund refund = new OpenRefund();
        refund.kind = RefundKind.ABSENT;
        refund.absent = true;
        valid(refund.tx());
        for (TxOut placed : placements(exitMode(filled(0x55, 32)))) {
            Tx tx = exitInExitMode().tx();
            everyOpenScriptRejects(withThreads(tx, rethreaded(placed, threadOf(tx).datum())));
            Tx refundTx = refund.tx();
            everyOpenScriptRejects(withThreads(refundTx, rethreaded(placed, threadOf(refundTx).datum())));
        }
    }

    /** The thread {@code tx} references, as its builder laid it out. */
    private static TxOut threadOf(Tx tx) {
        return tx.references.stream().filter(r -> r.outRef().equals(ref(0x64, 0))).findFirst().orElseThrow()
                .resolved();
    }

    /** {@code placed} with {@code datum}. */
    private static TxOut rethreaded(TxOut placed, OutputDatum datum) {
        return new TxOut(placed.address(), placed.value(), datum, Optional.empty());
    }

    @Test
    void twoThreadReferencesAreRefused() {
        ClaimFx claim = userClaim(0, 41, TOKEN);
        StateTrie state = stateWith(64, active(), TOKEN_VAULT, TOKEN, List.of(claim));
        TxOut real = carrier(GatewayFixtures.scriptAddress(EXIT_HASH), EXIT_HASH, exitMode(state.root()));
        Scenario two = dedicatedExit(state, claim);
        withThreads(two.tx(), real, real);
        rejected(vault(TOKEN), two.vault());

        Tx tx = exitInExitMode().tx();
        TxOut thread = threadOf(tx);
        everyOpenScriptRejects(withThreads(tx, thread, thread));
    }

    /** Mint at the validator, {@code EnterExitMode}, then a vault {@code Exit} under the frozen root. */
    @Test
    void theMintedThreadEntersExitModeAndPaysUnderTheFrozenRoot() {
        TxOut minted = carrier(GatewayFixtures.scriptAddress(EXIT_HASH), EXIT_HASH, normalMode());
        ok(threadPolicy(), mint(EXIT_HASH, minted).minting(EXIT_POLICY, PlutusData.UNIT));

        ClaimFx claim = userClaim(0, 42, TOKEN);
        StateTrie state = stateWith(64, active(), TOKEN_VAULT, TOKEN, List.of(claim));
        long updated = NOW - HEARTBEAT;
        Tx enter = new Tx();
        TxInInfo thread = new TxInInfo(ref(0x64, 0), minted);
        enter.spend(thread, PlutusData.constr(0));
        enter.spend(FEE, null);
        PlutusData frozen = PlutusData.constr(1, PlutusData.bytes(state.root()), PlutusData.integer(120),
                PlutusData.integer(updated));
        enter.output(out(GatewayFixtures.scriptAddress(EXIT_HASH), minted.value(), frozen));
        enter.reference(anchorInput(anchorDatum(2, state.root(), 120, MEMBERS, THRESHOLD, updated)));
        enter.range = range(NOW, NOW + 600_000);
        ok(exitModeValidator(), enter.spending(ref(0x64, 0)));

        Scenario exit = dedicatedExit(state, claim);
        withThreads(exit.tx(), enter.outputs.get(0));
        ok(vault(TOKEN), exit.vault());
        ok(shard(), exit.shard());
    }

    // ---- The forced inbox

    private static final byte[] REQUESTER = filled(0xa2, 28);

    private Tx inboxRefund(TxOut thread) {
        byte[] requestId = filled(0x77, 32);
        Tx tx = new Tx();
        PlutusData request = PlutusData.constr(0, PlutusData.bytes(filled(0xa1, 28)), PlutusData.bytes(
                TOKEN_VAULT.bytes()), PlutusData.constr(1), PlutusData.bytes(GatewayFixtures.enterpriseKeyAddress(
                REQUESTER)), PlutusData.bytes(REQUESTER), PlutusData.integer(NOW - DAY));
        tx.spend(new TxInInfo(ref(0x79, 0), new TxOut(GatewayFixtures.scriptAddress(INBOX_HASH),
                lovelace(2_000_000).merge(token(INBOX_HASH, requestId, 1)), new OutputDatum.OutputDatumInline(request),
                Optional.empty())), PlutusData.constr(1));
        tx.spend(keyInput(FEE_REF, 5_000_000L), null);
        tx.mint = token(INBOX_HASH, requestId, -1);
        tx.output(payTo(GatewayFixtures.enterpriseKeyAddress(REQUESTER), lovelace(2_000_000)));
        tx.reference(new TxInInfo(ref(0x64, 0), thread));
        return tx;
    }

    @Test
    void theInboxRefundsInExitModeOnlyAgainstTheThreadAtItsNamedScript() {
        PlutusData exit = exitMode(filled(0x55, 32));
        ok(inbox(), inboxRefund(carrier(GatewayFixtures.scriptAddress(EXIT_HASH), EXIT_HASH, exit))
                .spending(ref(0x79, 0)));
        // The inbox cannot pin the thread hash; it requires the token's own name to be its address's script.
        rejected(inbox(), inboxRefund(carrier(GatewayFixtures.scriptAddress(EXIT_HASH), OTHER_SCRIPT, exit))
                .spending(ref(0x79, 0)));
        rejected(inbox(), inboxRefund(carrier(GatewayFixtures.scriptAddress(EXIT_HASH), new byte[0], exit))
                .spending(ref(0x79, 0)));
        rejected(inbox(), inboxRefund(carrier(GatewayFixtures.scriptAddressWithStake(EXIT_HASH, filled(0x99, 28)),
                EXIT_HASH, exit)).spending(ref(0x79, 0)));
        rejected(inbox(), inboxRefund(carrier(GatewayFixtures.ledgerAddress(HOLDER_ADDRESS), EXIT_HASH, exit))
                .spending(ref(0x79, 0)));
        // Two tokens of the thread policy in one output are not the thread (the other name sorts after the thread's).
        TxOut doubled = new TxOut(GatewayFixtures.scriptAddress(EXIT_HASH), lovelace(2_000_000)
                .merge(threadToken(filled(0x7f, 28))).merge(threadToken(EXIT_HASH)),
                new OutputDatum.OutputDatumInline(exit), Optional.empty());
        rejected(inbox(), inboxRefund(doubled).spending(ref(0x79, 0)));
        rejected(inbox(), inboxRefund(carrier(GatewayFixtures.scriptAddress(EXIT_HASH), EXIT_HASH, normalMode()))
                .spending(ref(0x79, 0)));
    }
}
