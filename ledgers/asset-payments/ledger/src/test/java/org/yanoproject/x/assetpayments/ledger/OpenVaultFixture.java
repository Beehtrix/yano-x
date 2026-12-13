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
     * {@code base} plus an open vault, a payout observer (a copy of the deposit observer's settings when {@code base}
     * has none) and the exit-mode, shard-bootstrap and anchor observers, every observer pinning the open vault.
     */
    static Map<String, String> openSettings(Map<String, String> base) {
        Map<String, String> settings = new LinkedHashMap<>(base);
        String m = "machines.asset-payments.";
        if (!settings.containsKey(m + "payout-observer-id")) {
            settings.put(m + "payout-observer-id", PAYOUTS);
            base.forEach((key, value) -> {
                String prefix = "observers." + OBSERVER + ".";
                if (key.startsWith(prefix) && !key.equals(prefix + "type")) {
                    settings.put("observers." + PAYOUTS + "." + key.substring(prefix.length()), value);
                }
            });
            settings.put("observers." + PAYOUTS + ".type", "asset-vault-payout-v1");
        }
        String payouts = settings.get(m + "payout-observer-id");
        settings.put(m + "open-vault.script-hash", HexFormat.of().formatHex(OPEN_HASH));
        settings.put(m + "open-vault.address", OPEN_ADDRESS);
        settings.put(m + "open-vault.shard-policy", OPEN_SHARD_POLICY);
        settings.put(m + "open-vault.shard-address", OPEN_SHARD_ADDRESS);
        settings.put(m + "open-vault.continuation-floor", String.valueOf(FLOOR));
        settings.put(m + "open-vault.shard-bootstrap-observer-id", BOOTSTRAP);
        settings.put(m + "open-vault.anchor-observer-id", ANCHOR);
        settings.put(m + "exit-mode-observer-id", EXIT);
        for (String observer : List.of(OBSERVER, payouts)) {
            String o = "observers." + observer + ".open-vault.";
            settings.put(o + "script-hash", HexFormat.of().formatHex(OPEN_HASH));
            settings.put(o + "address", OPEN_ADDRESS);
            settings.put(o + "shard-policy", OPEN_SHARD_POLICY);
            settings.put(o + "shard-address", OPEN_SHARD_ADDRESS);
            settings.put(o + "backend", "aiken");
        }
        settings.put("observers." + EXIT + ".type", "asset-exit-mode-v1");
        settings.put("observers." + EXIT + ".exit-mode.policy-id", EXIT_POLICY);
        settings.put("observers." + EXIT + ".exit-mode.script-hash", EXIT_SCRIPT);
        forcedInbox(settings);
        // The bootstrap observer watches this domain's vaults and the open vault's shards (O8).
        base.forEach((key, value) -> {
            String prefix = "observers." + OBSERVER + ".";
            if (key.startsWith(prefix) && !key.equals(prefix + "type") && !key.startsWith(prefix + "datum.")) {
                settings.put("observers." + BOOTSTRAP + "." + key.substring(prefix.length()), value);
            }
        });
        String b = "observers." + BOOTSTRAP + ".open-vault.";
        settings.put(b + "script-hash", HexFormat.of().formatHex(OPEN_HASH));
        settings.put(b + "address", OPEN_ADDRESS);
        settings.put(b + "shard-policy", OPEN_SHARD_POLICY);
        settings.put(b + "shard-address", OPEN_SHARD_ADDRESS);
        settings.put(b + "backend", "aiken");
        settings.put("observers." + BOOTSTRAP + ".type", "asset-shard-bootstrap-v1");
        settings.put("observers." + ANCHOR + ".type", "asset-anchor-v1");
        // C2 (O5): the anchor observer watches exactly the chain's pinned anchor.
        ANCHOR_IDENTITY.forEach((key, value) -> {
            settings.put("observers." + ANCHOR + ".anchor." + key, value);
            settings.put("anchor-profile.pinned." + key, value);
        });
        return settings;
    }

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

        /** The bootstrap anchors app height 5 and an advance height 6. */
        Message anchor(boolean minted, List<byte[]> members, int threshold) {
            return anchor(minted, minted ? 5 : 6, members, threshold);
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

        /** The open vault's shard bootstrap and the 059-D8b anchor gate (bootstrap at height 5, advance at 6). */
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
