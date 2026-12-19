package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitModeObservationV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.OpenDepositClaimV1;
import org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/** ADR-065 OV1 test fixture: a genesis with an open vault, and the observations and commands that drive it. */
final class OpenVaultFixture {
    static final String PAYOUTS = "payouts";
    static final String EXIT = "exitmode";
    static final String BOOTSTRAP = "bootstrap";
    static final String ANCHOR = "anchor";
    static final byte[] OPEN_HASH = filled(28, 0x0f);
    static final String OPEN_ADDRESS = enterprise(OPEN_HASH);
    static final String OPEN_SHARD_ADDRESS = enterprise(filled(28, 0x0e));
    static final String OPEN_SHARD_POLICY = "a9".repeat(28);
    static final Hash32 OPEN = GatewayIds.openVaultId(DOMAIN);
    static final AssetId NEWT = AssetId.ofHex("e1".repeat(28), "4e455754");
    static final AssetId TOKE = AssetId.ofHex("e2".repeat(28), "544f4b45");
    static final Hash32 NEWT_LANE = GatewayIds.laneId(DOMAIN, NEWT);
    static final Hash32 TOKE_LANE = GatewayIds.laneId(DOMAIN, TOKE);
    /** At least the last-holder continuation's min-UTxO, 2,314,470 lovelace at 6,465 per byte. */
    static final long FLOOR = 2_400_000;
    static final byte[] L1_BLOCK = filled(32, 0xb7);
    static final String EXIT_POLICY = "d1".repeat(28);
    static final String EXIT_SCRIPT = "31".repeat(28);
    /** The chain's pinned anchor identity, which the anchor observer watches (C2). */
    static final java.util.Map<String, String> ANCHOR_IDENTITY = java.util.Map.of(
            "thread-policy-id", "51".repeat(28),
            "thread-asset-name", "7061796d656e7473",
            "script-hash", "52".repeat(28),
            "genesis-id", "33".repeat(32),
            "application-id", "asset-payments",
            "commitment-profile", "mpf-blake2b256-v1",
            "format-fingerprint", "44".repeat(32));
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();

    private OpenVaultFixture() {
    }

    /**
     * {@code base} plus an open vault, the readiness observers ({@link #readiness}) and the open vault's pins in the
     * deposit, payout and shard-bootstrap observers.
     */
    static Map<String, String> openSettings(Map<String, String> base) {
        Map<String, String> settings = readiness(new LinkedHashMap<>(base));
        String m = "machines.asset-payments.";
        String payouts = settings.get(m + "payout-observer-id");
        settings.put(m + "open-vault.script-hash", HexFormat.of().formatHex(OPEN_HASH));
        settings.put(m + "open-vault.address", OPEN_ADDRESS);
        settings.put(m + "open-vault.shard-policy", OPEN_SHARD_POLICY);
        settings.put(m + "open-vault.shard-address", OPEN_SHARD_ADDRESS);
        settings.put(m + "open-vault.continuation-floor", String.valueOf(FLOOR));
        for (String observer : List.of(OBSERVER, payouts, BOOTSTRAP)) {
            String o = "observers." + observer + ".open-vault.";
            settings.put(o + "script-hash", HexFormat.of().formatHex(OPEN_HASH));
            settings.put(o + "address", OPEN_ADDRESS);
            settings.put(o + "shard-policy", OPEN_SHARD_POLICY);
            settings.put(o + "shard-address", OPEN_SHARD_ADDRESS);
            settings.put(o + "backend", "aiken");
        }
        return settings;
    }

    /**
     * Gateway readiness gates: {@code settings} plus the observers every chain reads, each added only when absent: a
     * payout observer (a copy of the deposit observer's settings), the exit-mode observer and its forced inbox (FW2),
     * the shard-bootstrap observer (watching the deposit observer's vaults, O8) and the anchor observer of the chain's
     * pinned anchor (C2).
     */
    static Map<String, String> readiness(Map<String, String> settings) {
        String m = "machines.asset-payments.";
        Map<String, String> deposit = new LinkedHashMap<>();
        String prefix = "observers." + OBSERVER + ".";
        settings.forEach((key, value) -> {
            if (key.startsWith(prefix) && !key.equals(prefix + "type")) deposit.put(key.substring(prefix.length()),
                    value);
        });
        if (!settings.containsKey(m + "payout-observer-id")) {
            settings.put(m + "payout-observer-id", PAYOUTS);
            deposit.forEach((key, value) -> settings.put("observers." + PAYOUTS + "." + key, value));
            settings.put("observers." + PAYOUTS + ".type", "asset-vault-payout-v1");
        }
        if (!settings.containsKey(m + "exit-mode-observer-id")) {
            settings.put(m + "exit-mode-observer-id", EXIT);
            settings.put("observers." + EXIT + ".type", "asset-exit-mode-v1");
            settings.put("observers." + EXIT + ".exit-mode.policy-id", EXIT_POLICY);
            settings.put("observers." + EXIT + ".exit-mode.script-hash", EXIT_SCRIPT);
        }
        if (!settings.containsKey(m + "forced.observer-id")) forcedInbox(settings);
        if (!settings.containsKey(m + "shard-bootstrap-observer-id")) {
            settings.put(m + "shard-bootstrap-observer-id", BOOTSTRAP);
            deposit.forEach((key, value) -> {
                if (!key.startsWith("datum.")) settings.put("observers." + BOOTSTRAP + "." + key, value);
            });
            settings.put("observers." + BOOTSTRAP + ".type", "asset-shard-bootstrap-v1");
        }
        if (!settings.containsKey(m + "anchor-observer-id")) {
            settings.put(m + "anchor-observer-id", ANCHOR);
            settings.put("observers." + ANCHOR + ".type", "asset-anchor-v1");
            ANCHOR_IDENTITY.forEach((key, value) -> {
                settings.put("observers." + ANCHOR + ".anchor." + key, value);
                settings.put("anchor-profile.pinned." + key, value);
            });
        }
        return settings;
    }

    /**
     * The deposit observer's vault pins (custody included), copied into the readiness fixture's payout and
     * shard-bootstrap observers, which watch the same vaults (D3, O8), so a test that changes a vault after
     * {@link PaymentsHarness#settings()} need not repeat it for them. Other observers and settings are left alone.
     */
    static Map<String, String> mirror(Map<String, String> settings) {
        String m = "machines.asset-payments.";
        String prefix = "observers." + OBSERVER + ".";
        List<String> targets = new java.util.ArrayList<>();
        if (PAYOUTS.equals(settings.get(m + "payout-observer-id"))) targets.add(PAYOUTS);
        if (BOOTSTRAP.equals(settings.get(m + "shard-bootstrap-observer-id"))) targets.add(BOOTSTRAP);
        Map<String, String> copied = new LinkedHashMap<>();
        settings.forEach((key, value) -> {
            if (!key.startsWith(prefix)) return;
            String own = key.substring(prefix.length());
            if ((own.startsWith("vaults.") && !own.endsWith(".cip113.params-policy"))
                    || own.equals("programmable-backend")) {
                copied.put(own, value);
            }
        });
        for (String target : targets) {
            // The bootstrap observer follows the deposit observer's vaults; the payout observer only gains the pins
            // it lacks, so a test can still make it differ.
            copied.forEach((key, value) -> {
                String own = "observers." + target + "." + key;
                if (target.equals(BOOTSTRAP)) settings.put(own, value); else settings.putIfAbsent(own, value);
            });
        }
        return settings;
    }

    /**
     * Gateway readiness gates: the finalized L1 facts that make a chain with {@code settings} ready, as its observers
     * report them: the exit-mode thread's placement, each dedicated vault's shard bootstrap (and the open vault's),
     * and the anchor bootstrap with the genesis members ({@link PaymentsHarness#MEMBERS}, threshold 2) at height 0,
     * then an advance under them at height 1. For a chain driven by the framework's conformance runner, which cannot
     * be given committed state the way {@link PaymentsHarness} is.
     */
    static List<L1Observation> readinessFacts(Map<String, String> settings) {
        return readinessFacts(settings, MEMBERS, 2);
    }

    /** {@link #readinessFacts} with the anchor carrying {@code members} and {@code threshold}. */
    static List<L1Observation> readinessFacts(Map<String, String> settings, List<byte[]> members, int threshold) {
        AssetPaymentsSettings parsed = AssetPaymentsSettings.parse(CHAIN, mirror(new LinkedHashMap<>(settings)));
        List<L1Observation> facts = new java.util.ArrayList<>();
        int[] tx = {0};
        java.util.function.Supplier<Hash32> next = () -> {
            byte[] id = filled(32, 0xc0);
            id[31] = (byte) tx[0]++;
            return Hash32.of(id);
        };
        java.util.function.BiFunction<String, Object[], L1Observation> fact = (observer, parts) ->
                new L1Observation(observer, new L1Observation.TransactionAnchor(((Hash32) parts[0]).bytes()),
                        (Long) parts[1], 1_000, L1_BLOCK, (byte[]) parts[2]);
        List<Long> outputs = new java.util.ArrayList<>();
        for (long i = 0; i < 16; i++) outputs.add(i);
        Hash32 thread = next.get();
        facts.add(fact.apply(EXIT, new Object[] {thread, 0L, new org.yanoproject.x.assets.contracts
                .ExitThreadPlacementV1(thread, 0, 1_000, Hash32.of(L1_BLOCK)).encode()}));
        for (int index = 0; index < parsed.vaults().size(); index++) {
            Hash32 id = next.get();
            facts.add(fact.apply(BOOTSTRAP, new Object[] {id, (long) index, new ShardBootstrapObservationV1(DOMAIN,
                    parsed.vaults().get(index).vaultId(), id, 1_000, Hash32.of(L1_BLOCK),
                    ShardBootstrapObservationV1.Reason.NONE, outputs).encode()}));
        }
        if (parsed.openVault().isPresent()) {
            Hash32 id = next.get();
            facts.add(fact.apply(BOOTSTRAP, new Object[] {id, AssetPaymentsContract.OPEN_VAULT_BOOTSTRAP_ORDINAL,
                    new ShardBootstrapObservationV1(DOMAIN, OPEN, id, 1_000, Hash32.of(L1_BLOCK),
                            ShardBootstrapObservationV1.Reason.NONE, outputs).encode()}));
        }
        List<Hash32> keys = members.stream().map(Hash32::of).sorted().toList();
        for (long height = 0; height < 2; height++) {
            Hash32 id = next.get();
            facts.add(fact.apply(ANCHOR, new Object[] {id, 0L, new AnchorObservationV1(id, 0, 1_000,
                    Hash32.of(L1_BLOCK), height == 0, Optional.of(new AnchorObservationV1.Anchored(height,
                    Hash32.of(filled(32, 0x55)), Hash32.of(filled(32, 0x56)), T0, threshold, keys))).encode()}));
        }
        return facts;
    }

    /** {@link #ready(Map, List, long)} at the conformance runner's default seed, 42. */
    static List<org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage> ready(
            Map<String, String> settings,
            List<org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage> first) {
        return ready(settings, first, 42);
    }

    /**
     * {@link #readinessFacts} ahead of {@code first}, as the first block of a conformance corpus run at {@code seed}:
     * the anchor carries the runner's one member (derived from the seed as the runner derives it), threshold 1.
     */
    static List<org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage> ready(
            Map<String, String> settings,
            List<org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage> first,
            long seed) {
        byte[] member = new byte[32];
        new java.util.Random(seed ^ 0x5EED).nextBytes(member);
        List<org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage> block =
                new java.util.ArrayList<>();
        readinessFacts(settings, List.of(member), 1).forEach(fact -> block.add(
                new org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage(fact.topic(),
                        fact.encode())));
        block.addAll(first);
        return block;
    }

    /** The most messages {@link #ready} puts ahead of a first block: the thread, 16 vaults, the open vault, 2. */
    static final int READY_MESSAGES = 20;

    static final String FORCED = "forced";
    static final String INBOX_POLICY = "f1".repeat(28);

    /** ADR-059 D8g (FW2): the forced inbox every chain with an exit-mode thread configures. */
    static Map<String, String> forcedInbox(Map<String, String> settings) {
        settings.put("machines.asset-payments.forced.observer-id", FORCED);
        String o = "observers." + FORCED + ".";
        settings.put(o + "type", "asset-forced-withdrawal-v1");
        settings.put(o + "domain.address-network-id", "0");
        settings.put(o + "domain.network-magic", String.valueOf(NETWORK_MAGIC));
        settings.put(o + "domain.chain-id", CHAIN);
        settings.put(o + "domain.genesis-id", GENESIS);
        settings.put(o + "min-stability-depth", "1");
        settings.put(o + "forced-inbox.policy-id", INBOX_POLICY);
        return settings;
    }

    static Map<String, String> openSettings() {
        return openSettings(PaymentsHarness.settings());
    }

    /** A chain under test with its own transaction counter, nonce and governance sequence. */
    static final class Chain {
        final PaymentsHarness ledger;
        int txByte = 0x20;
        int nonce;
        long governed;
        long time = T0;

        Chain(PaymentsHarness ledger) {
            this.ledger = ledger;
        }

        void block(Message... messages) {
            time += 1_000;
            ledger.block(time, messages);
        }

        Hash32 nextTx() {
            byte[] tx = filled(32, txByte++ & 0xff);
            tx[0] = (byte) (txByte >>> 8);
            return Hash32.of(tx);
        }

        IntentEnvelopeV1 env(TestWallet wallet, String action, byte[] body) {
            return envelope(wallet.accountId(), action, OWNER, ++nonce, time + 600_000, body);
        }

        Message owner(TestWallet wallet, IntentEnvelopeV1 envelope) {
            return intent(PaymentsHarness.owner(wallet, envelope));
        }

        Message register(TestWallet wallet) {
            return owner(wallet, env(wallet, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
        }

        IntentEnvelopeV1 claim(TestWallet wallet, Hash32 depositId) {
            return env(wallet, AssetPaymentsContract.CLAIM_DEPOSIT,
                    new PaymentsBodies.DepositRef(depositId).encode());
        }

        IntentEnvelopeV1 release(TestWallet wallet, Hash32 depositId) {
            return env(wallet, AssetPaymentsContract.RELEASE_DEPOSIT,
                    new PaymentsBodies.DepositRef(depositId).encode());
        }

        /** One output at the open address, as the deposit observer would report it. */
        Observed output(VaultOutputShape shape, Optional<Hash32> datumLane, OpenDepositClaimV1.Beneficiary who,
                        long lovelace, Map<AssetId, BigInteger> assets) {
            Hash32 tx = nextTx();
            OpenDepositClaimV1 claim = OpenDepositClaimV1.of(DOMAIN, tx, 0, 1_000, Hash32.of(L1_BLOCK), shape,
                    datumLane, who, BigInteger.valueOf(lovelace), assets);
            return new Observed(PaymentsHarness.deposit(new L1Observation(OBSERVER,
                    new L1Observation.TransactionAnchor(tx.bytes()), 0, 1_000, L1_BLOCK, claim.encode())), claim);
        }

        Observed deposit(TestWallet beneficiary, Map<AssetId, BigInteger> assets) {
            return deposit(beneficiary, beneficiary.address(), assets);
        }

        Observed deposit(TestWallet beneficiary, byte[] refund, Map<AssetId, BigInteger> assets) {
            return output(VaultOutputShape.DEPOSIT, Optional.empty(), new OpenDepositClaimV1.Datum(
                    new DepositDatumV1(beneficiary.accountId(), refund, beneficiary.keyHash())), 1_500_000, assets);
        }

        Observed topUp(Hash32 laneId, long lovelace) {
            return output(VaultOutputShape.LANE_TOP_UP, Optional.of(laneId), new OpenDepositClaimV1.NotApplicable(),
                    lovelace, Map.of());
        }

        Message shardBootstrap() {
            Hash32 tx = nextTx();
            List<Long> outputs = new java.util.ArrayList<>();
            for (long i = 0; i < 16; i++) outputs.add(i);
            ShardBootstrapObservationV1 claim = new ShardBootstrapObservationV1(DOMAIN, OPEN, tx, 1_000,
                    Hash32.of(L1_BLOCK), ShardBootstrapObservationV1.Reason.NONE, outputs);
            return l1(BOOTSTRAP, tx, AssetPaymentsContract.OPEN_VAULT_BOOTSTRAP_ORDINAL, claim.encode());
        }

        /**
         * The 059-D8b anchor gate's bootstrap and advance when it is not open yet (an open-vault chain's harness
         * leaves it to the test), so a dedicated vault of the chain credits; nothing when it is open.
         */
        Message[] anchorIfNeeded() {
            boolean open = ledger.get(AssetPaymentsContract.openVaultGateKey())
                    .map(PaymentsRecords.OpenVaultGateV1::decode).map(PaymentsRecords.OpenVaultGateV1::anchored)
                    .orElse(false);
            return open ? new Message[0] : new Message[] {anchor(true, MEMBERS, 2), anchor(false, MEMBERS, 2)};
        }

        /** A verified shard bootstrap of dedicated vault {@code index} (its event ordinal). */
        Message shardBootstrap(int index, Hash32 vaultId) {
            Hash32 tx = nextTx();
            List<Long> outputs = new java.util.ArrayList<>();
            for (long i = 0; i < 16; i++) outputs.add(i);
            ShardBootstrapObservationV1 claim = new ShardBootstrapObservationV1(DOMAIN, vaultId, tx, 1_000,
                    Hash32.of(L1_BLOCK), ShardBootstrapObservationV1.Reason.NONE, outputs);
            return l1(BOOTSTRAP, tx, index, claim.encode());
        }

        /** The exit-mode thread's placement, as the exit-mode observer reports its bootstrap. */
        Message threadPlaced() {
            Hash32 tx = nextTx();
            return l1(EXIT, tx, 0, new org.yanoproject.x.assets.contracts.ExitThreadPlacementV1(tx, 0, 1_000,
                    Hash32.of(L1_BLOCK)).encode());
        }

        /** The bootstrap anchors app height 1 and an advance height 2. */
        Message anchor(boolean minted, List<byte[]> members, int threshold) {
            return anchor(minted, minted ? 1 : 2, members, threshold);
        }

        Message anchor(boolean minted, long anchoredHeight, List<byte[]> members, int threshold) {
            Hash32 tx = nextTx();
            List<Hash32> keys = members.stream().map(Hash32::of).sorted().toList();
            AnchorObservationV1 claim = new AnchorObservationV1(tx, 0, 1_000, Hash32.of(L1_BLOCK), minted,
                    Optional.of(new AnchorObservationV1.Anchored(anchoredHeight, Hash32.of(filled(32, 0x55)),
                            Hash32.of(filled(32, 0x56)), T0, threshold, keys)));
            return l1(ANCHOR, tx, 0, claim.encode());
        }

        Message exitMode() {
            Hash32 tx = nextTx();
            return l1(EXIT, tx, 0, new ExitModeObservationV1(tx, 0, 1_000, Hash32.of(L1_BLOCK),
                    Hash32.of(filled(32, 0x5f)), 3, T0).encode());
        }

        static Message l1(String observer, Hash32 tx, long ordinal, byte[] claim) {
            L1Observation observation = new L1Observation(observer, new L1Observation.TransactionAnchor(tx.bytes()),
                    ordinal, 1_000, L1_BLOCK, claim);
            return new Message(observation.topic(), observation.encode());
        }

        /**
         * The open vault's shard bootstrap and the 059-D8b anchor gate (bootstrap at height 1, advance at 2); the
         * harness has the exit-mode thread placed and the dedicated vaults' shards verified already.
         */
        void openGate() {
            block(shardBootstrap(), anchor(true, MEMBERS, 2), anchor(false, MEMBERS, 2));
        }

        /** Two of the three members decide a governed command; returns its decision. */
        PaymentsGovernanceV1.DecisionV1 govern(PaymentsGovernanceV1.Action action) {
            PaymentsGovernanceV1.Command command = new PaymentsGovernanceV1.Command(governed, action);
            block(governance(0, command), governance(1, command));
            return ledger.get(AssetPaymentsContract.governanceHistoryKey(governed++))
                    .map(PaymentsGovernanceV1.DecisionV1::decode).orElseThrow();
        }

        PaymentsGovernanceV1.DecisionV1 list(AssetId asset, String ticker) {
            return govern(new PaymentsGovernanceV1.AssetRegister(asset, ticker, 6));
        }

        /** Lists, funds and gates a lane so it is creditable. */
        void creditable(AssetId asset, String ticker) {
            list(asset, ticker);
            block(topUp(GatewayIds.laneId(DOMAIN, asset), FLOOR).message());
            if (!PaymentsRecords.OpenVaultGateV1.decode(ledger.get(AssetPaymentsContract.openVaultGateKey())
                    .orElse(PaymentsRecords.OpenVaultGateV1.NONE.encode())).anchored()) {
                openGate();
            }
        }

        DepositRecordV1 record(Hash32 depositId) {
            return ledger.depositRecord(depositId).orElseThrow();
        }

        List<PaymentsRecords.HeldEntry> held(TestWallet wallet) {
            return ledger.get(AssetPaymentsContract.heldKey(wallet.accountId())).map(PaymentsRecords::decodeHeld)
                    .orElse(List.of());
        }

        String reason(IntentEnvelopeV1 envelope) {
            return ledger.receipt(envelope).map(PaymentsRecords.ReceiptV1::reason).orElse("<no receipt>");
        }
    }

    record Observed(Message message, OpenDepositClaimV1 claim) {
        Hash32 depositId() {
            return claim.depositId();
        }
    }
}
