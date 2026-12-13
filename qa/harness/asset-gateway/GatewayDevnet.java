import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.SecretKey;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.quicktx.AbstractTx;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.ScriptTx;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptPubkey;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.DedicatedUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.StateProof;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.Checkpoints;
import org.yanoproject.x.framework.publication.DisclosedValues;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PrehashedTrie;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.RebuildClient;
import org.yanoproject.x.framework.publication.UnixFsCid;
import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ADR-059 M4 devnet drill tool (QA only, not shipped): derives the gateway's scripts and node settings from the
 * deployment's one-shot seeds, builds and submits the L1 transactions an operator or a user makes (funding,
 * reference scripts, shard and exit-mode bootstraps, floor top-ups, deposits), signs CIP-30-style wallet intents for
 * the asset-payments ledger, and reads the ledger's committed records over the node REST API.
 *
 * <p>Every key here is a public, fixed devnet key. State lives in {@code $GW_DIR/deploy.properties}. Environment:
 * {@code GW_DIR}, {@code GW_L1} (a node's {@code /api/v1/} base used for L1 queries and submission) and
 * {@code GW_APP} (a node's {@code /api/v1/app-chain/} base). Run {@code GatewayDevnet help} for the commands.
 */
public final class GatewayDevnet {
    static final HexFormat HEX = HexFormat.of();
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    static final String API_KEY = System.getenv().getOrDefault("GW_APIKEY", "regression-admin-key");
    static final long NETWORK_MAGIC = 42;
    static final int NETWORK_ID = 0;
    static final String APPLICATION = "asset-payments";
    static final String PROFILE_ID = "anchored-claim-vault-v1";
    static final String COMMITMENT_PROFILE = "mpf-blake2b256-v1";
    static final String FPRINT = "91ee14091200f1e24659112d640e877e9177779dcc81dd06117f013e9190082b";
    static final String GENID = "c2b9c92a865dfa7c218a1a6e49f1dd88163372e40466009876458c01609d0d70";
    static final long HOUR = 3_600_000L;
    static final long DAY = 24 * HOUR;
    static final long FLOOR = 2_000_000L;
    static final long EXIT_DELAY_FLOOR = 6 * HOUR;
    static final long EXIT_DELAY_CEILING = 30 * DAY;
    /**
     * The escape hatch's timeouts (ADR-059 D8g §8), script parameters with on-chain bounds: [72 h, 30 d], [24 h, 30 d]
     * and [24 h, 30 d]. {@code derive} takes them from {@code GW_MAX_PAUSE_MS}, {@code GW_HEARTBEAT_MS} and
     * {@code GW_FORCED_DEADLINE_MS} (defaults 7 d, 72 h, 72 h) and records them in the deployment, which every later
     * command reads back ({@link #loadTimings}).
     */
    static long MAX_PAUSE = 7 * DAY;
    static long HEARTBEAT = 72 * HOUR;
    static long FORCED_DEADLINE = 72 * HOUR;

    static void loadTimings() {
        MAX_PAUSE = Long.parseLong(state.getProperty("timing.max-pause-ms", Long.toString(7 * DAY)));
        HEARTBEAT = Long.parseLong(state.getProperty("timing.heartbeat-timeout-ms", Long.toString(72 * HOUR)));
        FORCED_DEADLINE = Long.parseLong(state.getProperty("timing.forced-deadline-ms", Long.toString(72 * HOUR)));
    }
    static final long MINT_WINDOW = 10 * 60_000L;
    static final long ANCHOR_MAX_WINDOW = 600_000L;
    /**
     * The deployment's one key layout (ADR-066 D8, {@link ProofKeyLayout}): standalone, or the payments component's
     * of a composite deployment ({@code component-id} in the deployment record, {@code GW_COMPOSITE} at derive). Every
     * script parameter, physical state key and ledger query path of this tool comes from it.
     */
    static ProofKeyLayout layout() {
        String id = state.getProperty("component-id");
        return id == null ? ProofKeyLayout.standalone() : ProofKeyLayout.composite(id);
    }

    static byte[] claimPrefix() {
        return layout().claimKeyPrefix();
    }

    static byte[] depositPrefix() {
        return layout().depositKeyPrefix();
    }

    static byte[] exitPrefix() {
        return layout().exitKeyPrefix();
    }

    static byte[] forcedPrefix() {
        return layout().forcedKeyPrefix();
    }

    static byte[] statusKey() {
        return layout().domainStatusKey();
    }

    static boolean composite() {
        return layout().isComposite();
    }

    /**
     * The application id the chain's anchor datum carries, which the anchor, vault, inbox and exit-mode scripts pin:
     * the chain's state machine id, {@code asset-payments} standalone and {@code declarative-composite} on a composite
     * chain. The payments domain id keeps the ledger's own application id ({@link #APPLICATION}) either way.
     */
    static String anchorApplication() {
        return composite() ? "declarative-composite" : APPLICATION;
    }
    /** A 32-byte asset name: the longest a Cardano asset name can be (production-length vault parameter). */
    static final String TOKEN_NAME = "M4-DRILL-TOKEN-USDM-32-BYTE-NAME";

    /** Fixed public devnet wallets: name -> seed byte (32 x that byte). */
    static final int USERS = Math.max(12, Math.min(64, Integer.parseInt(System.getenv().getOrDefault("GW_USERS",
            "12"))));
    static final Map<String, Integer> WALLETS = new LinkedHashMap<>();
    /** The ADR-066 controls drill's wallets, added to {@link #WALLETS} only for a CIP-113 deployment. */
    static final Map<String, Integer> CONTROL_WALLETS = new LinkedHashMap<>();

    static {
        WALLETS.put("hub", 0x31);
        WALLETS.put("exitseed", 0x32);
        WALLETS.put("shardseed0", 0x33);
        WALLETS.put("shardseed1", 0x34);
        WALLETS.put("issuer", 0x35);
        WALLETS.put("refs", 0x36);
        WALLETS.put("ownerfee", 0x37);
        WALLETS.put("relayfee", 0x38);
        WALLETS.put("thirdparty", 0x39);
        WALLETS.put("floor", 0x3a);
        WALLETS.put("refstore", 0x3b);
        WALLETS.put("shardseed2", 0x3c);
        WALLETS.put("ovissuer", 0x3d);
        WALLETS.put("anchor", 0x03);
        WALLETS.put("memberA", 0x01);
        WALLETS.put("memberB", 0x02);
        WALLETS.put("memberC", 0x05);
        for (int i = 1; i <= 12; i++) WALLETS.put("user" + i, 0x40 + i);
        // GW_USERS (12 to 64) adds user13 and up, for the exit-mode drill's mass exit (ADR-059 M4a drill 9).
        for (int i = 13; i <= USERS; i++) WALLETS.put("user" + i, 0x60 + i - 13);
        // ADR-066 controls drill: the CIP-113 deployment's keys, the issuer admin and role holders, a KYC verifier.
        // Registered only for a CIP-113 deployment (GW_CIP113_VAULT=1, or one already derived), so the other demos'
        // `wallets` listings are unchanged.
        CONTROL_WALLETS.put("cissuer", 0x50);
        CONTROL_WALLETS.put("cparams", 0x51);
        CONTROL_WALLETS.put("creg", 0x52);
        CONTROL_WALLETS.put("shardseed3", 0x53);
        CONTROL_WALLETS.put("admin1", 0x54);
        CONTROL_WALLETS.put("admin2", 0x55);
        CONTROL_WALLETS.put("admin3", 0x56);
        CONTROL_WALLETS.put("admin4", 0x57);
        CONTROL_WALLETS.put("admin5", 0x58);
        CONTROL_WALLETS.put("enforcer1", 0x59);
        CONTROL_WALLETS.put("enforcer2", 0x5a);
        CONTROL_WALLETS.put("freezer", 0x5b);
        CONTROL_WALLETS.put("verifier", 0x5c);
        CONTROL_WALLETS.put("verifier2", 0x5d);
    }

    static Path dir;
    static Properties state = new Properties();

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("help")) {
            System.out.println("""
                    commands: wallets | seed <wallet> | fund-plan | distribute <hubTx#idx>
                              derive <chainId> <genesisTimeMs> <julc|aiken> | args <node:a|b|c>
                              mint-token <qty> | send-token <qty> <user>... | publish-refs
                              boot-shards <vault> | boot-exit | floor-topup <vault> <lovelace>
                              deposit <user> <vault> <qty> [lovelace] | register <user>
                              withdraw <user> <vault> <amount> <vaultLovelace> [recipientWallet] [base]
                              transfer <fromUser> <toUser> <vault> <amount>
                              transfer-many <fromUser> <toUser> <vault> <amount> <count> [intervalMs]
                              pointer <txHash>   (the label-7015 publication pointer of a transaction, from GW_INDEXER)
                              cip30-wallet <wallet>   (the exit app's build request wallet: CIP-30 UTxOs and change)
                              l1-proxy <port> <upstreamApiBase> <n2nHost:port>   (a devnet L1 API that also serves
                                              txs/{h}/metadata/cbor, read from blocks over node-to-node)
                              receipt <intentId>   (verified outcome proof; rootL1Matched when proved under the L1
                                              anchor's root) | claims | claim <claimId> | balance <user> <vault>
                              deposit-record <vault> <tx> <idx> | wait-tx <tx> [timeoutS] | utxos <address>
                              address <wallet|vault:N|shard:N|exit> | vault-sizes [publish]
                              third-party-exit <vault> [submit]   (a proof Exit built from public data only)
                    open vault (ADR-065; GW_OPEN_VAULT=1 at distribute and derive, GW_KEYSET for a second deployment):
                              publish-open-refs | boot-open-shards | register-delegate
                              mint-new <name> <qty> | send-new <name|unit> <qty> <user>... | unit <name> | lane-id <name>
                              deposit-open <user> <lovelace> [<name|unit> <qty>]... | lane-topup <name|unit> <lovelace>
                              gov-register <name|unit> <ticker> <decimals> <appBase>...
                              claim-deposit <user> <depositId> | release-deposit <user> <depositId>
                              open-deposit <depositId> | lane-balance <user> <name|unit> | account-id <user>
                              withdraw-lane <user> <name|unit> <amount> <vaultLovelace> [recipientWallet]
                              transfer-lane <fromUser> <toUser> <name|unit> <amount>
                              refund-released <tx#index> [submit]
                    the user's trustless way out (any node's proofs: GW_PROOFS=<node>/api/v1/app-chain/, or a saved
                    snapshot: GW_PROOFS=file:<path>; shard sets are rebuilt from L1 history):
                              exit-mode | enter-exit-mode stale|paused|censored <tx#index> <feeWallet> [submit]
                              exit-claim <claimId> <feeWallet> [submit]
                              balance-exit <name|unit|vaultIndex> <user> [holderAccountIdHex] [submit]
                              accept-proved <name|unit|vaultIndex> <feeWallet> [submit]   (CREDITED deposits into
                                            custody)
                              consolidate <name|unit|vaultIndex> <feeWallet> [maxInputs] [submit]   (EXIT: merge)
                              (a vaultIndex, 0 or 1, names a dedicated vault; a claim or deposit finds its own)
                              refund-uncredited <tx#index> [submit] | refund-absent <tx#index> [submit]
                              frozen-snapshot <file> <user>[=<accountIdHex>][,...]
                                  <name|unit|vault:0|vault:1|request:tx#ix>...
                              shard-set <shard> [maxSteps]   (the open shard's paid ids, rebuilt from L1 alone;
                              GW_SHARD_MAX_STEPS bounds the walk of every exit command, default 100000)
                    forced requests (ADR-059 D8g R1-R4, ADR-065 D18; signed and funded by the requester):
                              forced-withdraw <holder>[=<accountIdHex>] <0|1|name|unit> <amount|ALL>
                                              [requesterWallet] [payoutWallet] [submit]
                              forced-release <deposit tx#index> [requesterWallet] [submit]
                              forced-status <requestId> | forced-burn <requestId> [feeWallet] [submit]
                    published state (ADR-059 D8g §7; pointers from GW_INDEXER txs/{h}/cbor or metadata; stores
                    --store file:<dir> | http(s)://<base>/ | ipfs:<gatewayUrl>, repeatable, or GW_PUBLICATION_STORES):
                              publication verify [<dir>] [--store ...] [--checkpoint-interval K]   (rebuild the anchored
                                              or frozen root from L1 pointers and the stores)
                              publication fetch <dir> --store ...   (copy every object L1 names, checked, then verify)
                              publication cleanup [--keep-checkpoints 2] [--min-retrievable 2] [--yes] --store ...
                                              (dry run unless --yes; deletes from file stores only; never in exit mode)
                              publication self-test   (the rules, and a synthetic published chain in scratch stores)
                                              verify and fetch exit 1 when the rebuild does not verify
                    the exit app (examples/exit-app):
                              exit-manifest <file>   (the deployment's yano-x-exit-manifest/v1; no secrets;
                                              GW_CIP113_MANIFEST names CIP-113 vault entries to include)
                    a chain set up with the standard commands (ADR-072 D10, devkit-demo.sh):
                              token-asset   (the drill token as <policy>.<name hex>, for appchain new --gateway)
                              import-manifest <file>   (records the chain from a gateway manifest file)
                    ADR-066 controls demo (GW_CIP113_VAULT=1 at distribute and derive; DEVKIT_CONTROLS_DEMO.md):
                              cip-deploy | cip-boot-shards | cip-floor-topup <lovelace>
                              cip-deposit <user> <qty> [lovelace] | cip-listing | cip-tokens <user> | cip-smart <wallet>
                              (vault index 2 is the CIP-113 vault: transfer, withdraw ... smart, forced-withdraw 2,
                              payout smart:<wallet>)
                              cose <wallet> <payloadHex>   (CIP-30 signData of an issuer body or a KYC attestation)
                              issuer-raw <bodyHex> <wallet>... | kyc-raw <bodyHex> <wallet>   (submit without the
                                              domain API's pre-check)
                              gov hold <user|account> <reasonHex> | resume <user|account> | relax <vault> <powers>
                                  <appBase>...   (members' governance) | gov-history <count>
                              test-key <wallet>   (a fixed devnet key as the live UI specs' injected test wallet)""");
            return;
        }
        dir = Path.of(Objects.requireNonNull(System.getenv("GW_DIR"), "GW_DIR"));
        Files.createDirectories(dir);
        Path file = dir.resolve("deploy.properties");
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file)) {
                state.load(reader);
            }
        }
        if (cip113Requested()) WALLETS.putAll(CONTROL_WALLETS);
        loadTimings();
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        Properties before = (Properties) state.clone();
        try {
            run(args[0], rest);
        } finally {
            // Only a command that changed the deployment rewrites it, so concurrent readers never see a partial file.
            if (!state.equals(before)) store(file, before);
        }
    }

    /**
     * Writes this command's changes to the deployment record under an exclusive lock: the file is re-read, only the
     * keys this command added, changed or removed are applied, and it is replaced atomically. Concurrent commands
     * (deposits by several users at once) then never lose each other's keys or collide on the temporary file.
     */
    static void store(Path file, Properties before) throws IOException {
        Path lock = dir.resolve("deploy.properties.lock");
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock ignored = channel.lock()) {
            Properties current = new Properties();
            if (Files.exists(file)) {
                try (Reader reader = Files.newBufferedReader(file)) {
                    current.load(reader);
                }
            }
            for (String key : before.stringPropertyNames()) {
                if (!state.containsKey(key)) current.remove(key);
            }
            for (String key : state.stringPropertyNames()) {
                String value = state.getProperty(key);
                if (!value.equals(before.getProperty(key))) current.setProperty(key, value);
            }
            Path temporary = Files.createTempFile(dir, "deploy.properties.", ".tmp");
            try (Writer writer = Files.newBufferedWriter(temporary)) {
                current.store(writer, "ADR-059 M4 devnet deployment");
            }
            Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }
    }

    static void run(String command, String[] rest) throws Exception {
        switch (command) {
            case "wallets" -> wallets();
            case "seed" -> System.out.println(HEX.formatHex(seed(rest[0])));
            case "pub" -> System.out.println(HEX.formatHex(pub(rest[0])));
            case "address" -> System.out.println(address(rest[0]));
            case "distribute" -> distribute(rest[0]);
            case "derive" -> derive(rest[0], Long.parseLong(rest[1]), rest[2]);
            case "args" -> nodeArgs(rest[0]);
            case "composite-doc" -> compositeDoc(Path.of(rest[0]), Path.of(rest[1]));
            case "sign-tx" -> signTx(rest[0], HEX.parseHex(rest[1]));
            case "mint-token" -> mintToken(Long.parseLong(rest[0]));
            case "send-token" -> sendToken(Long.parseLong(rest[0]), Arrays.copyOfRange(rest, 1, rest.length));
            case "publish-refs" -> publishRefs();
            case "boot-shards" -> bootShards(Integer.parseInt(rest[0]));
            case "boot-exit" -> bootExit();
            case "floor-topup" -> floorTopUp(Integer.parseInt(rest[0]), Long.parseLong(rest[1]),
                    rest.length > 2 ? Integer.parseInt(rest[2]) : 1);
            case "deposit-many" -> depositMany(rest[0], Integer.parseInt(rest[1]), Integer.parseInt(rest[2]),
                    new BigInteger(rest[3]), rest.length > 4 ? Long.parseLong(rest[4]) : 2_000_000L);
            case "gov-domain" -> govDomain(rest);
            case "pay-many" -> payMany(rest[0], rest[1], Integer.parseInt(rest[2]), Long.parseLong(rest[3]));
            case "settle-probe" -> settleProbe(Integer.parseInt(rest[0]), Hash32.ofHex(rest[1]));
            case "escape-shard" -> System.out.println(DedicatedUserExits.balanceExitShard(
                    vaultPins(Integer.parseInt(rest[0])), accountId(rest[1])));
            case "mass-exit" -> massExit(Integer.parseInt(rest[0]), Arrays.copyOfRange(rest, 1, rest.length));
            case "deposit" -> deposit(rest[0], Integer.parseInt(rest[1]), new BigInteger(rest[2]),
                    rest.length > 3 ? Long.parseLong(rest[3]) : 2_000_000L);
            case "register" -> System.out.println(submitIntent(rest[0], "REGISTER_ACCOUNT",
                    PaymentsBodies.REGISTER_ACCOUNT).toString());
            case "withdraw" -> withdraw(rest);
            case "withdraw-many" -> withdrawMany(rest);
            case "measure" -> measure(Long.parseLong(rest[0]), Integer.parseInt(rest[1]),
                    rest.length > 2 ? Integer.parseInt(rest[2]) : 1800);
            case "transfer-many" -> transferMany(rest[0], rest[1], Integer.parseInt(rest[2]), new BigInteger(rest[3]),
                    Integer.parseInt(rest[4]), rest.length > 5 ? Long.parseLong(rest[5]) : 250);
            case "l1-proxy" -> l1Proxy(Integer.parseInt(rest[0]), rest[1], rest[2]);
            case "cip30-wallet" -> cip30Wallet(rest[0]);
            case "pointer" -> System.out.println(pointerJson(rest[0]));
            case "transfer" -> System.out.println(submitIntent(rest[0], AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(asset(Integer.parseInt(rest[2])), accountId(rest[1]),
                            new BigInteger(rest[3])).encode()).toString());
            case "receipt" -> System.out.println(receipt(Hash32.ofHex(rest[0])));
            case "tp" -> ThroughputPilot.run(rest);
            case "claims" -> System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(claims()));
            case "claim" -> System.out.println(claim(Hash32.ofHex(rest[0])));
            case "balance" -> System.out.println(balance(rest[0], Integer.parseInt(rest[1])));
            case "deposit-record" -> System.out.println(depositRecord(Integer.parseInt(rest[0]), rest[1],
                    Integer.parseInt(rest[2])));
            case "wait-tx" -> System.out.println(waitTx(rest[0], rest.length > 1 ? Integer.parseInt(rest[1]) : 60));
            case "utxos" -> System.out.println(get(l1() + "addresses/" + address(rest[0]) + "/utxos?count=100"));
            case "third-party-exit" -> thirdPartyExit(Integer.parseInt(rest[0]), rest.length > 1 && rest[1].equals("submit"));
            case "vault-sizes" -> vaultSizes(rest.length > 0 && rest[0].equals("publish"));
            case "publish-open-refs" -> publishOpenRefs();
            case "boot-open-shards" -> bootOpenShards();
            case "register-delegate" -> registerDelegate();
            case "mint-new" -> mintNew(rest[0], Long.parseLong(rest[1]));
            case "send-new" -> sendNew(rest[0], Long.parseLong(rest[1]), Arrays.copyOfRange(rest, 2, rest.length));
            case "deposit-open" -> depositOpen(rest);
            case "lane-topup" -> laneTopUp(rest[0], Long.parseLong(rest[1]));
            case "lane-id" -> System.out.println(laneId(unit(tokenUnit(rest[0]))).hex());
            case "unit" -> System.out.println(tokenUnit(rest[0]));
            case "gov-register" -> govRegister(rest);
            case "claim-deposit" -> openIntent(rest[0], AssetPaymentsContract.CLAIM_DEPOSIT, rest[1]);
            case "release-deposit" -> openIntent(rest[0], AssetPaymentsContract.RELEASE_DEPOSIT, rest[1]);
            case "open-deposit" -> System.out.println(depositRecordById(null, rest[0]));
            case "lane-balance" -> System.out.println(laneBalance(rest[0], rest[1]));
            case "withdraw-lane" -> System.out.println(submitIntent(rest[0], AssetPaymentsContract.REQUEST_WITHDRAWAL,
                    new PaymentsBodies.RequestWithdrawal(laneId(unit(tokenUnit(rest[1]))), rawAddress(
                            rest.length > 4 ? rest[4] : rest[0]), new BigInteger(rest[2]), new BigInteger(rest[3]))
                            .encode()));
            case "transfer-lane" -> System.out.println(submitIntent(rest[0], AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(unit(tokenUnit(rest[2])), accountId(rest[1]), new BigInteger(rest[3]))
                            .encode()));
            case "account-id" -> System.out.println(HEX.formatHex(accountId(rest[0])));
            case "refund-released" -> refusing(() -> refundReleased(rest[0],
                    rest.length > 1 && rest[1].equals("submit")));
            case "exit-claim" -> exitClaim(Hash32.ofHex(rest[0]), rest[1], rest.length > 2 && rest[2].equals("submit"));
            case "balance-exit" -> balanceExit(rest[0], rest[1], Arrays.stream(rest).skip(2)
                    .filter(arg -> !arg.equals("submit")).findFirst().map(GatewayDevnet::holderAccount),
                    Arrays.asList(rest).subList(2, rest.length).contains("submit"));
            case "accept-proved" -> acceptProved(rest[0], rest[1], rest.length > 2 && rest[2].equals("submit"));
            case "consolidate" -> consolidate(rest[0], rest[1], Arrays.stream(rest).skip(2)
                    .filter(arg -> !arg.equals("submit")).findFirst().map(Integer::parseInt).orElse(8),
                    Arrays.asList(rest).subList(2, rest.length).contains("submit"));
            case "refund-uncredited" -> refundExitMode(rest[0], false, rest.length > 1 && rest[1].equals("submit"));
            case "refund-absent" -> refundExitMode(rest[0], true, rest.length > 1 && rest[1].equals("submit"));
            case "exit-mode" -> exitModeStatus();
            case "enter-exit-mode" -> enterExitMode(rest);
            case "frozen-snapshot" -> refusing(() -> frozenSnapshot(Path.of(rest[0]), rest[1].split(","),
                    Arrays.copyOfRange(rest, 2, rest.length)));
            case "shard-set" -> refusing(() -> shardSet(Integer.parseInt(rest[0]),
                    rest.length > 1 ? Integer.parseInt(rest[1]) : maxShardSteps()));
            case "forced-withdraw" -> refusing(() -> forcedWithdraw(rest));
            case "forced-release" -> refusing(() -> forcedRelease(rest));
            case "forced-status" -> System.out.println(get(plugin() + "payments/forced/"
                    + Hash32.ofHex(rest[0]).hex()));
            case "forced-burn" -> refusing(() -> forcedBurn(rest));
            case "exit-manifest" -> exitManifest(Path.of(rest[0]));
            case "import-manifest" -> importManifest(Path.of(rest[0]));
            case "token-asset" -> System.out.println(tokenAsset());
            case "publication" -> publication(rest);
            case "cip-deploy" -> cipDeploy();
            case "cip-boot-shards" -> cipBootShards();
            case "cip-floor-topup" -> cipFloorTopUp(Long.parseLong(rest[0]));
            case "cip-deposit" -> cipDeposit(rest[0], new BigInteger(rest[1]),
                    rest.length > 2 ? Long.parseLong(rest[2]) : 2_500_000L);
            case "cip-listing" -> cipListing();
            case "cip-smart" -> System.out.println(new Address(smartWallet(rest[0])).toBech32());
            case "cip-tokens" -> cipTokens(rest[0]);
            case "cose" -> cose(rest[0], HEX.parseHex(rest[1]));
            case "gov" -> gov(rest);
            case "test-key" -> System.out.println("{\"seed\":\"" + HEX.formatHex(seed(rest[0])) + "\",\"publicKey\":\""
                    + HEX.formatHex(pub(rest[0])) + "\",\"keyHash\":\"" + HEX.formatHex(keyHash(rest[0]))
                    + "\",\"address\":\"" + HEX.formatHex(rawAddress(rest[0])) + "\"}");
            case "issuer-raw" -> issuerRaw(rest[0], Arrays.copyOfRange(rest, 1, rest.length));
            case "kyc-raw" -> kycRaw(rest[0], rest[1]);
            case "gov-history" -> {
                for (long q = 0; q < Long.parseLong(rest[0]); q++) {
                    Optional<byte[]> bytes = entry(AssetPaymentsContract.governanceHistoryKey(q));
                    if (bytes.isEmpty()) continue;
                    PaymentsGovernanceV1.DecisionV1 d = PaymentsGovernanceV1.DecisionV1.decode(bytes.get());
                    System.out.println("{\"sequence\":" + d.sequence() + ",\"command\":\"" + HEX.formatHex(d.command())
                            + "\",\"height\":" + d.height() + ",\"approvers\":" + d.approvers().size() + ",\"from\":"
                            + d.from() + ",\"to\":" + d.to() + ",\"outcome\":\"" + d.outcome() + "\",\"reason\":\""
                            + d.reason() + "\"}");
                }
            }
            default -> throw new IllegalArgumentException("unknown command " + command);
        }
    }

    // ------------------------------------------------------------------ wallets

    /**
     * {@code GW_KEYSET} (default 0): XORed into every wallet's seed byte, so a second deployment on the same L1 (a
     * shared Yaci DevKit) has its own wallets, anchor key and member keys and never spends another deployment's UTxOs.
     */
    static final int KEYSET = Integer.decode(System.getenv().getOrDefault("GW_KEYSET", "0")) & 0xff;

    /**
     * {@code GW_SEED_SALT} (a hex byte, default 0: none): XORed into the last byte of every wallet's seed. The
     * controls demo sets it, so its wallets differ from every deployment of repeated-byte seeds on a shared DevKit.
     */
    static final int SEED_SALT = Integer.parseInt(System.getenv().getOrDefault("GW_SEED_SALT", "0"), 16) & 0xff;

    static byte[] seed(String name) {
        Integer fill = WALLETS.get(name);
        if (fill == null) throw new IllegalArgumentException("unknown wallet " + name);
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) (fill ^ KEYSET));
        // GW_SEED_SALT: no seed of this deployment is then a repeated byte, so it shares no key with any deployment
        // of repeated-byte seeds on the same L1, whatever their GW_KEYSET.
        seed[31] ^= (byte) SEED_SALT;
        return seed;
    }

    static byte[] pub(String name) {
        return KeyGenUtil.getPublicKeyFromPrivateKey(seed(name));
    }

    static byte[] keyHash(String name) {
        return Blake2bUtil.blake2bHash224(pub(name));
    }

    static String walletAddress(String name) {
        return AddressProvider.getEntAddress(Credential.fromKey(keyHash(name)), Networks.testnet()).getAddress();
    }

    static byte[] rawAddress(String name) {
        return new Address(walletAddress(name)).getBytes();
    }

    /** A base address of {@code name}'s payment key with the {@code floor} wallet's key as stake part (57 bytes). */
    static String baseAddress(String name) {
        return AddressProvider.getBaseAddress(Credential.fromKey(keyHash(name)), Credential.fromKey(keyHash("floor")),
                Networks.testnet()).getAddress();
    }

    static String address(String name) {
        if (name.startsWith("addr")) return name;
        if (name.startsWith("vault:")) return need("vault." + name.substring(6) + ".address");
        if (name.startsWith("shard:")) return need("vault." + name.substring(6) + ".shard-address");
        if (name.equals("exit")) return need("exit.address");
        return walletAddress(name);
    }

    static SecretKey secret(String name) throws Exception {
        return SecretKey.create(seed(name));
    }

    static byte[] accountId(String user) {
        return WalletAuthorizer.accountId(CardanoCredential.fromAddress(rawAddress(user)));
    }

    static void wallets() {
        for (String name : WALLETS.keySet()) {
            System.out.println(name + " " + walletAddress(name) + " keyhash=" + HEX.formatHex(keyHash(name)));
        }
    }

    // ------------------------------------------------------------------ L1 transactions

    static String l1() {
        String base = System.getenv().getOrDefault("GW_L1", "http://localhost:7371/api/v1/");
        return base.endsWith("/") ? base : base + "/";
    }

    /**
     * The node that serves state proofs ({@code GW_PROOFS}, an {@code /api/v1/app-chain/} base; default
     * {@code GW_APP}), or {@code GW_PROOFS=file:<path>}, a {@code frozen-snapshot} file ({@link #proofEnvelope}).
     * Any node will do for the user's exits: the scripts check every proof against the anchored or frozen root.
     */
    static String proofNode() {
        String base = System.getenv().getOrDefault("GW_PROOFS", app());
        return base.endsWith("/") ? base : base + "/";
    }

    static String app() {
        String base = System.getenv().getOrDefault("GW_APP", "http://localhost:7371/api/v1/app-chain/");
        return base.endsWith("/") ? base : base + "/";
    }

    static QuickTxBuilder builder() {
        return new QuickTxBuilder(new BFBackendService(l1(), "yano-devnet"));
    }

    /** Builds, signs and submits; returns the tx hash and records the serialized size under {@code key}. */
    static String submit(String key, QuickTxBuilder.TxContext context) throws Exception {
        Transaction tx = context.buildAndSign();
        byte[] cbor = tx.serialize();
        String hash = TransactionUtil.getTxHash(cbor);
        String response = null;
        for (int attempt = 0; response == null; attempt++) {
            try {
                response = post(l1() + "tx/submit", cbor, "application/cbor");
            } catch (IllegalStateException busy) {
                // A devnet mempool briefly answers 503 CATCHING_UP after a block; retry, anything else is fatal.
                if (attempt >= 20 || !busy.getMessage().contains("CATCHING_UP")) throw busy;
                Thread.sleep(1000);
            }
        }
        if (!response.replace("\"", "").trim().equalsIgnoreCase(hash)) {
            throw new IllegalStateException("submission of " + key + " failed: " + response);
        }
        state.setProperty("tx." + key, hash);
        state.setProperty("txsize." + key, Integer.toString(cbor.length));
        System.out.println(key + " tx=" + hash + " bytes=" + cbor.length);
        List<TransactionOutput> outputs = tx.getBody().getOutputs();
        for (int i = 0; i < outputs.size(); i++) {
            state.setProperty("txout." + key + "." + i, outputs.get(i).getAddress());
        }
        if (!waitTx(hash, 90)) throw new IllegalStateException(key + " not confirmed: " + hash);
        return hash;
    }

    static boolean waitTx(String hash, int seconds) throws Exception {
        for (int i = 0; i < seconds; i++) {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "txs/" + hash))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return true;
            Thread.sleep(1000);
        }
        return false;
    }

    static Utxo utxo(String txHash, int index) throws Exception {
        JsonNode node = JSON.readTree(get(l1() + "utxos/" + txHash + "/" + index));
        Utxo utxo = new Utxo();
        utxo.setTxHash(txHash);
        utxo.setOutputIndex(index);
        utxo.setAddress(node.path("address").asText());
        List<Amount> amounts = new ArrayList<>();
        for (JsonNode amount : node.path("amount")) {
            amounts.add(new Amount(amount.path("unit").asText(), new BigInteger(amount.path("quantity").asText())));
        }
        utxo.setAmount(amounts);
        return utxo;
    }

    /** One real L1 transaction from the faucet-funded hub UTxO to every drill wallet, so every node sees them. */
    static void distribute(String hubOutpoint) throws Exception {
        String recorded = state.getProperty("tx.distribute");
        if (recorded != null) {
            // A recorded distribution is never resubmitted (it spent the hub UTxO): reconcile it and its seeds.
            reconcileDistribution(recorded);
            return;
        }
        String[] parts = hubOutpoint.split("#");
        Utxo hub = utxo(parts[0], Integer.parseInt(parts[1]));
        List<String[]> plan = new ArrayList<>();
        // The anchor's seed must be the anchor wallet's largest pure-ADA UTxO; on an L1 that an earlier deployment
        // left change on (a reused Yaci DevKit), GW_ANCHOR_ADA raises it above that change.
        plan.add(new String[] {"anchor", System.getenv().getOrDefault("GW_ANCHOR_ADA", "500")});
        plan.add(new String[] {"exitseed", "20"});
        plan.add(new String[] {"shardseed0", "60"});
        plan.add(new String[] {"shardseed1", "60"});
        // The issuer pays 3 ADA with each user's tokens (send-token).
        plan.add(new String[] {"issuer", Integer.toString(Math.max(100, 40 + 4 * USERS))});
        if (cip113Requested()) {
            // ADR-066 controls demo: the CIP-113 deployment's keys and its vault's one-shot shard seed.
            plan.add(new String[] {"cissuer", "100"});
            plan.add(new String[] {"cparams", "20"});
            plan.add(new String[] {"creg", "20"});
            plan.add(new String[] {"shardseed3", "60"});
        }
        plan.add(new String[] {"refs", "250"});
        plan.add(new String[] {"refs", "250"});
        plan.add(new String[] {"floor", "200"});
        for (int i = 0; i < 12; i++) plan.add(new String[] {"ownerfee", "50"});
        for (int i = 0; i < 6; i++) plan.add(new String[] {"relayfee", "50"});
        for (int i = 0; i < 4; i++) plan.add(new String[] {"thirdparty", "50"});
        for (int u = 1; u <= 12; u++) {
            plan.add(new String[] {"user" + u, "300"});
            plan.add(new String[] {"user" + u, "100"});
        }
        for (int u = 13; u <= USERS; u++) {
            plan.add(new String[] {"user" + u, "60"});
            plan.add(new String[] {"user" + u, "20"});
        }
        if (openVaultRequested()) {
            // ADR-065: the open vault's own one-shot shard seed and the issuer of the tokens minted after genesis.
            plan.add(new String[] {"shardseed2", "60"});
            plan.add(new String[] {"ovissuer", "100"});
        }
        Tx tx = new Tx().collectFrom(List.of(hub)).from(walletAddress("hub"));
        for (String[] entry : plan) tx.payToAddress(walletAddress(entry[0]), Amount.ada(Long.parseLong(entry[1])));
        String hash = submit("distribute", builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("hub"))));
        recordSeeds(hash);
    }

    /**
     * Resumes a distribution whose transaction is recorded but whose seed outpoints may not be (a command that failed
     * after submitting): waits for the transaction on L1, recovers its outputs from L1 when they were not recorded,
     * and records the seeds.
     */
    static void reconcileDistribution(String hash) throws Exception {
        if (!waitTx(hash, 90)) {
            throw new IllegalStateException("the recorded distribute transaction " + hash + " is not on L1 yet; it"
                    + " may still be in a mempool: retry later, or reset the deployment");
        }
        if (state.getProperty("txout.distribute.0") == null) {
            JsonNode tx = JSON.readTree(get(l1() + "txs/" + hash + "/utxos"));
            for (JsonNode output : tx.path("outputs")) {
                state.setProperty("txout.distribute." + output.path("output_index").asInt(),
                        output.path("address").asText());
            }
        }
        recordSeeds(hash);
        System.out.println("distribute reconciled tx=" + hash);
    }

    static void recordSeeds(String hash) {
        // The one-shot seeds: the first output of each seed wallet.
        List<String> seeds = new ArrayList<>(List.of("exitseed", "shardseed0", "shardseed1", "anchor"));
        if (cip113Requested()) seeds.add("shardseed3");
        if (openVaultRequested()) seeds.add("shardseed2");
        for (String name : seeds) {
            for (int i = 0; ; i++) {
                String out = state.getProperty("txout.distribute." + i);
                if (out == null) throw new IllegalStateException("no output for " + name);
                if (out.equals(walletAddress(name))) {
                    state.setProperty("seed." + name, hash + "#" + i);
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------ derivation (ADR-059 D4 order)

    static String need(String key) {
        String value = state.getProperty(key);
        if (value == null) throw new IllegalStateException("deploy.properties has no " + key);
        return value;
    }

    static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    static Program template(String resource) throws IOException {
        try (InputStream in = Objects.requireNonNull(GatewayDevnet.class.getResourceAsStream(resource), resource)) {
            Matcher matcher = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"")
                    .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return JulcScriptAdapter.toProgram(matcher.group(1));
        }
    }

    static Program gateway(String name, PlutusData... params) throws IOException {
        return template("/META-INF/plutus/" + name + ".plutus.json").applyParams(params);
    }

    static PlutusData seedTx(String outpoint) {
        return PlutusData.bytes(HEX.parseHex(outpoint.split("#")[0]));
    }

    static PlutusData seedIndex(String outpoint) {
        return PlutusData.integer(Long.parseLong(outpoint.split("#")[1]));
    }

    /**
     * The shard script of a vault from its seed outpoint (carrier-token provenance: the shard script is its own
     * one-shot
     * thread policy, so its hash is the shard policy id and the shard address), the native shard or the CIP-113
     * binding variant, of the deployment's shard backend.
     */
    static Program shardScript(String seed, String backend, boolean programmable) throws IOException {
        String name = (programmable ? "ProgrammableShardValidator" : "AssetShardValidator")
                .concat(backend.equals("aiken") ? "Aiken" : "");
        return gateway(name, seedTx(seed), seedIndex(seed));
    }

    /** The thread token name of shard {@code shard} of the vault {@code vaultHashHex}: {@code [shard] ‖ vault}. */
    static String shardTokenHex(int shard, String vaultHashHex) {
        return HEX.formatHex(ShardBackend.shardTokenName(shard, HEX.parseHex(vaultHashHex)));
    }

    static String hash(Program program) {
        return JulcScriptAdapter.scriptHash(program);
    }

    static String scriptAddress(String scriptHash) {
        return AddressProvider.getEntAddress(Credential.fromScript(HEX.parseHex(scriptHash)), Networks.testnet())
                .getAddress();
    }

    static int scriptBytes(Program program) {
        return HEX.parseHex(JulcScriptAdapter.fromProgram(program).getCborHex()).length;
    }

    /**
     * The app ledger's effective state genesis id, which the anchor datum carries: the configured
     * {@code state.genesis-id} with the framework's application profiles mixed in (AppLedgerRuntime), as
     * {@code GET /app-chain/state/identity} reports it. The vault, exit-mode and inbox scripts pin it, and the
     * GatewayDomain uses it as the domain's genesis id.
     */
    static String chainGenesis() {
        return state.getProperty("chain-genesis-id", GENID);
    }

    static Hash32 domain() {
        return GatewayIds.domainId(NETWORK_ID, NETWORK_MAGIC, need("chain-id"), Hash32.ofHex(chainGenesis()), APPLICATION,
                PROFILE_ID, 1);
    }

    static AssetId asset(int vault) {
        if (vault == 2) return ctoken();
        return vault == 0 ? AssetId.ADA : AssetId.of(HEX.parseHex(need("token.policy")), ascii(TOKEN_NAME));
    }

    static Hash32 vaultId(int vault) {
        return GatewayIds.vaultId(domain(), asset(vault), 0);
    }

    static void derive(String chainId, long genesisTimeMs, String backend) throws Exception {
        if (chainId.getBytes(StandardCharsets.UTF_8).length > 32) throw new IllegalArgumentException("chain id > 32");
        state.setProperty("chain-id", chainId);
        // ADR-066 D8: GW_COMPOSITE=<componentId> deploys the ledger as that component of a declarative composite; every
        // script below then takes the component's key layout (ProofKeyLayout refuses an id longer than 21 characters).
        String component = System.getenv("GW_COMPOSITE");
        if (component != null && !component.isBlank()) {
            state.setProperty("component-id", ProofKeyLayout.composite(component.trim()).componentId().orElseThrow());
        }
        state.setProperty("chain-genesis-id", System.getenv().getOrDefault("GW_CHAIN_GENESIS", GENID));
        state.setProperty("genesis-time-ms", Long.toString(genesisTimeMs));
        state.setProperty("timing.max-pause-ms", System.getenv().getOrDefault("GW_MAX_PAUSE_MS",
                Long.toString(7 * DAY)));
        state.setProperty("timing.heartbeat-timeout-ms", System.getenv().getOrDefault("GW_HEARTBEAT_MS",
                Long.toString(72 * HOUR)));
        state.setProperty("timing.forced-deadline-ms", System.getenv().getOrDefault("GW_FORCED_DEADLINE_MS",
                Long.toString(72 * HOUR)));
        loadTimings();
        state.setProperty("shard-backend", backend);
        state.setProperty("stability-depth", System.getenv().getOrDefault("GW_DEPTH", "4"));
        // The L1 slot length: 200 ms on a Yano devnet, 1000 ms on Yaci DevKit.
        state.setProperty("slot-length-ms", System.getenv().getOrDefault("GW_SLOT_MS", "200"));
        String window = System.getenv("GW_VALIDITY_SLOTS");
        if (window != null && !window.isBlank()) state.setProperty("validity-window-slots", window.trim());
        byte[] anchorName = chainId.getBytes(StandardCharsets.UTF_8);
        // Anchor v2 identity from the anchor wallet's only UTxO (ScriptAnchorService picks the largest pure-ADA one).
        String anchorSeed = need("seed.anchor");
        Program anchorPolicy = template("/META-INF/plutus/AnchorThreadPolicy.plutus.json")
                .applyParams(seedTx(anchorSeed), seedIndex(anchorSeed));
        String anchorPolicyId = hash(anchorPolicy);
        Program anchorValidator = template("/META-INF/plutus/AnchorValidatorV2.plutus.json")
                .applyParams(PlutusData.bytes(HEX.parseHex(anchorPolicyId)), PlutusData.integer(ANCHOR_MAX_WINDOW));
        String anchorHash = hash(anchorValidator);
        state.setProperty("anchor.policy-id", anchorPolicyId);
        state.setProperty("anchor.script-hash", anchorHash);
        state.setProperty("anchor.asset-name", HEX.formatHex(anchorName));
        PlutusData[] anchor = {PlutusData.bytes(HEX.parseHex(anchorPolicyId)), PlutusData.bytes(anchorName),
                PlutusData.bytes(HEX.parseHex(anchorHash)), PlutusData.bytes(HEX.parseHex(chainGenesis())),
                PlutusData.bytes(ascii(anchorApplication())), PlutusData.bytes(ascii(COMMITMENT_PROFILE)),
                PlutusData.bytes(HEX.parseHex(FPRINT))};
        // Native token: a single-key native script of the issuer.
        ScriptPubkey policy = new ScriptPubkey(HEX.formatHex(keyHash("issuer")));
        state.setProperty("token.policy", policy.getPolicyId());
        state.setProperty("token.name-hex", HEX.formatHex(ascii(TOKEN_NAME)));
        Hash32 domain = domain();
        state.setProperty("domain-id", domain.hex());
        // D4 step 3: exit-mode policy, inbox, exit-mode validator.
        String exitSeed = need("seed.exitseed");
        Program exitPolicy = gateway("ExitModeThreadPolicy", seedTx(exitSeed), seedIndex(exitSeed));
        String exitPolicyId = hash(exitPolicy);
        List<PlutusData> inboxParams = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes())));
        inboxParams.addAll(List.of(anchor));
        inboxParams.addAll(List.of(PlutusData.bytes(HEX.parseHex(exitPolicyId)), PlutusData.bytes(forcedPrefix()),
                PlutusData.integer(MINT_WINDOW)));
        Program inbox = gateway("ForcedInboxValidator", inboxParams.toArray(PlutusData[]::new));
        String inboxPolicy = hash(inbox);
        List<PlutusData> exitParams = new ArrayList<>(List.of(PlutusData.bytes(HEX.parseHex(exitPolicyId))));
        exitParams.addAll(List.of(anchor));
        exitParams.addAll(List.of(PlutusData.bytes(HEX.parseHex(inboxPolicy)), PlutusData.integer(HEARTBEAT),
                PlutusData.integer(FORCED_DEADLINE), PlutusData.integer(MAX_PAUSE), PlutusData.bytes(forcedPrefix()),
                PlutusData.bytes(statusKey())));
        Program exitValidator = gateway("ExitModeThreadValidator", exitParams.toArray(PlutusData[]::new));
        String exitHash = hash(exitValidator);
        state.setProperty("exit.policy-id", exitPolicyId);
        state.setProperty("exit.script-hash", exitHash);
        state.setProperty("exit.address", scriptAddress(exitHash));
        state.setProperty("inbox.policy-id", inboxPolicy);
        // D4 steps 4-5 per vault: the shard (its own thread policy) from its seed, then the vault.
        ShardBackend shardBackend = ShardBackend.parse(backend);
        for (int v = 0; v < 2; v++) {
            AssetId asset = asset(v);
            String shardSeed = need("seed.shardseed" + v);
            Program shard = shardScript(shardSeed, backend, false);
            String shardHash = hash(shard);
            String shardPolicyId = shardHash;
            Program vault = gateway("AssetVaultValidator", vaultParams(domain, asset, anchor, shardPolicyId, exitPolicyId,
                    exitHash));
            String vaultHash = hash(vault);
            String derived = HEX.formatHex(shardBackend.derive(HEX.parseHex(shardSeed.split("#")[0]),
                    Long.parseLong(shardSeed.split("#")[1]), NETWORK_ID).scriptHash());
            if (!derived.equals(shardHash)) throw new IllegalStateException("ShardBackend.derive disagrees with julc");
            String p = "vault." + v + ".";
            state.setProperty(p + "asset", asset.isAda() ? "lovelace" : asset.toString());
            state.setProperty(p + "vault-id", GatewayIds.vaultId(domain, asset, 0).hex());
            state.setProperty(p + "script-hash", vaultHash);
            state.setProperty(p + "address", scriptAddress(vaultHash));
            state.setProperty(p + "script-bytes", Integer.toString(scriptBytes(vault)));
            state.setProperty(p + "shard-policy-id", shardPolicyId);
            state.setProperty(p + "shard-script-hash", shardHash);
            state.setProperty(p + "shard-address", scriptAddress(shardHash));
            state.setProperty(p + "shard-seed", shardSeed);
            state.setProperty(p + "shard-script-bytes", Integer.toString(scriptBytes(shard)));
            System.out.println("vault " + v + " " + state.getProperty(p + "asset") + " hash=" + vaultHash + " bytes="
                    + scriptBytes(vault) + " shard=" + shardHash + " (" + backend + ", " + scriptBytes(shard) + " bytes)");
        }
        System.out.println("anchor policy=" + anchorPolicyId + " script=" + anchorHash);
        System.out.println("exit-mode policy=" + exitPolicyId + " script=" + exitHash + " inbox=" + inboxPolicy);
        if (openVaultRequested()) deriveOpenVault(shardBackend);
        if (cip113Requested()) deriveCip113();
    }

    // ------------------------------------------------------------------ ADR-066 controls drill: the CIP-113 vault

    static final String CTOKEN_NAME = "CUSD";
    static final int CBOUND = 1024;
    static final Map<String, PlutusV3Script> CSCRIPTS = new LinkedHashMap<>();

    record CWorld(byte[] plb, byte[] dispatcher, byte[] transfer, byte[] thirdParty, byte[] hook,
                  org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend.Custody custody,
                  ShardBackend.ShardScript shard,
                  org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler.Deployment
                          deployment,
                  org.yanoproject.x.assets.contracts.Cip113Wiring.ApprovedTuple tuple, AssetId token, Hash32 vaultId) {
    }

    /** {@code GW_CIP113_VAULT=1}: the deployment adds the controlled CIP-113 vault (persisted by {@code derive}). */
    static boolean cip113Requested() {
        return "1".equals(System.getenv("GW_CIP113_VAULT")) || cip113Vault();
    }

    static boolean cip113Vault() {
        return state.getProperty("cvault.script-hash") != null;
    }

    static ScriptPubkey keyPolicy(String wallet) {
        return new ScriptPubkey(HEX.formatHex(keyHash(wallet)));
    }

    static byte[] keyPolicyId(String wallet) {
        try {
            return HEX.parseHex(keyPolicy(wallet).getPolicyId());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    static AssetId ctoken() {
        return AssetId.of(keyPolicyId("cissuer"), ascii(CTOKEN_NAME));
    }

    static String ctokenUnit() {
        return HEX.formatHex(keyPolicyId("cissuer")) + HEX.formatHex(ascii(CTOKEN_NAME));
    }

    /** The key smart wallet of {@code wallet} under the drill deployment's PLB: where its CUSD lives on L1. */
    static byte[] smartWallet(String wallet) {
        return org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend.keySmartWallet(
                HEX.parseHex(need("cvault.plb")), keyHash(wallet), NETWORK_ID);
    }

    static String blueprint() throws Exception {
        Path file = Path.of(System.getenv().getOrDefault("GW_CIP113_BLUEPRINT",
                "capabilities/asset-gateway-onchain/src/test/resources/cip113/plutus.json"));
        byte[] bytes = Files.readAllBytes(file);
        String sha = HEX.formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!sha.equals("b6c8cb096a15e02f1b9c719fb8c617b624c1aa7719f2258d45faa3e8f144e7b9")) {
            throw new IllegalStateException("not the pinned CIP-113 blueprint");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static Program applied(String text, String title, PlutusData... params) {
        int at = text.indexOf("\"title\": \"" + title + "\"");
        Matcher code = Pattern.compile("\"compiledCode\"\\s*:\\s*\"([0-9a-f]+)\"").matcher(text);
        if (at < 0 || !code.find(at)) throw new IllegalArgumentException(title);
        byte[] single = HEX.parseHex(code.group(1));
        byte[] head = single.length < 256 ? new byte[] {0x58, (byte) single.length}
                : new byte[] {0x59, (byte) (single.length >> 8), (byte) single.length};
        return JulcScriptAdapter.toProgram(HEX.formatHex(head) + code.group(1)).applyParams(params);
    }

    static byte[] cregister(Program program) {
        byte[] hash = HEX.parseHex(JulcScriptAdapter.scriptHash(program));
        CSCRIPTS.put(HEX.formatHex(hash), JulcScriptAdapter.fromProgram(program));
        return hash;
    }

    static byte[] cborBytes(byte[] value) {
        int n = value.length;
        byte[] head = n < 24 ? new byte[] {(byte) (0x40 | n)} : n < 256 ? new byte[] {0x58, (byte) n}
                : new byte[] {0x59, (byte) (n >> 8), (byte) n};
        byte[] out = Arrays.copyOf(head, head.length + n);
        System.arraycopy(value, 0, out, head.length, n);
        return out;
    }

    /** The exact flat program as a reference script, without re-encoding it. */
    static PlutusV3Script flatRef(byte[] flat) {
        return PlutusV3Script.builder().type("PlutusScriptV3").cborHex(HEX.formatHex(cborBytes(cborBytes(flat))))
                .build();
    }

    static CWorld cworld() throws Exception {
        String text = blueprint();
        byte[] params = keyPolicyId("cparams");
        byte[] registry = keyPolicyId("creg");
        byte[] plb = cregister(applied(text, "programmable_logic_base.programmable_logic_base.spend",
                PlutusData.bytes(params)));
        PlutusData cred = PlutusData.constr(1, PlutusData.bytes(plb));
        byte[] transfer = cregister(applied(text, "transfer.transfer.withdraw", cred, PlutusData.bytes(registry),
                PlutusData.integer(CBOUND)));
        byte[] thirdParty = cregister(applied(text, "third_party.third_party.withdraw", cred,
                PlutusData.bytes(registry), PlutusData.integer(CBOUND)));
        byte[] dispatcher = cregister(applied(text,
                "programmable_logic_global.programmable_logic_global.withdraw", PlutusData.bytes(transfer),
                PlutusData.bytes(thirdParty), PlutusData.bytes(new byte[28])));
        // The token's transfer hook: always succeeds; salted with this deployment's own value (the params policy, which
        // the salted cparams key makes unique), so a second demo on the same DevKit registers a different credential.
        // A deployment derived before the salt existed keeps its recorded (legacy) salt.
        String salt = state.getProperty("cvault.hook-salt", state.getProperty("cvault.hook") != null
                ? "ctl-drill-hook" : "ctl-drill-hook-" + HEX.formatHex(params));
        state.setProperty("cvault.hook-salt", salt);
        byte[] hook = cregister(Program.plutusV3(org.julclang.core.Term.lam("salt", org.julclang.core.Term.lam("ctx",
                org.julclang.core.Term.const_(org.julclang.core.Constant.unit()))))
                .applyParams(PlutusData.bytes(ascii(salt))));
        AssetId token = ctoken();
        byte[] shardPolicy = HEX.parseHex(need("cvault.shard-policy-id"));
        var parameters = new org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend.Parameters(
                domain(), token, 0, NETWORK_ID, anchorPins(), shardPolicy, HEX.parseHex(need("exit.policy-id")),
                HEX.parseHex(need("exit.script-hash")), claimPrefix(), depositPrefix(),
                exitPrefix(), statusKey(), 16, 8, BigInteger.valueOf(FLOOR), EXIT_DELAY_FLOOR,
                EXIT_DELAY_CEILING, MAX_PAUSE, plb, CBOUND);
        var custody = org.yanoproject.x.assets.cardano.support.settlement.ProgrammableBackend.JULC.derive(parameters);
        CSCRIPTS.put(HEX.formatHex(custody.custodyHash()), flatRef(custody.custodyFlat()));
        CSCRIPTS.put(HEX.formatHex(custody.exitDelegateHash()), flatRef(custody.exitDelegateFlat()));
        String shardSeed = need("seed.shardseed3");
        ShardBackend.ShardScript shard = ShardBackend.parse(need("shard-backend")).deriveProgrammable(
                HEX.parseHex(shardSeed.split("#")[0]), Long.parseLong(shardSeed.split("#")[1]), NETWORK_ID);
        if (!Arrays.equals(shard.scriptHash(), shardPolicy)) throw new IllegalStateException("shard policy drift");
        CSCRIPTS.put(HEX.formatHex(shard.scriptHash()), flatRef(shard.flat()));
        byte[] issuance = new byte[28];
        Arrays.fill(issuance, (byte) 0xd1);
        var fields = new org.yanoproject.x.assets.contracts.Cip113WiringClaimV1.Fields(dispatcher, issuance, transfer,
                thirdParty);
        return new CWorld(plb, dispatcher, transfer, thirdParty, hook, custody, shard,
                new org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler.Deployment(plb,
                        params, registry, NETWORK_ID, CBOUND),
                new org.yanoproject.x.assets.contracts.Cip113Wiring.ApprovedTuple(fields, transfer, thirdParty,
                        new byte[28]), token, GatewayIds.vaultId(domain(), token, 0));
    }

    /** Part of {@code derive}: the CIP-113 vault's shard (its own thread policy), then its custody h and e. */
    static void deriveCip113() throws Exception {
        String seed = need("seed.shardseed3");
        state.setProperty("cvault.shard-policy-id", hash(shardScript(seed, need("shard-backend"), true)));
        state.setProperty("cvault.shard-seed", seed);
        CWorld w = cworld();
        String p = "cvault.";
        state.setProperty(p + "asset", w.token().toString());
        state.setProperty(p + "unit", ctokenUnit());
        state.setProperty(p + "vault-id", w.vaultId().hex());
        state.setProperty(p + "script-hash", HEX.formatHex(w.custody().custodyHash()));
        state.setProperty(p + "exit-delegate-hash", HEX.formatHex(w.custody().exitDelegateHash()));
        state.setProperty(p + "address", new Address(w.custody().smartWallet()).toBech32());
        state.setProperty(p + "shard-script-hash", HEX.formatHex(w.shard().scriptHash()));
        state.setProperty(p + "shard-address", new Address(w.shard().address()).toBech32());
        state.setProperty(p + "plb", HEX.formatHex(w.plb()));
        state.setProperty(p + "params-policy", HEX.formatHex(w.deployment().paramsPolicy()));
        state.setProperty(p + "registry-policy", HEX.formatHex(w.deployment().registryNodePolicy()));
        state.setProperty(p + "dispatcher", HEX.formatHex(w.dispatcher()));
        state.setProperty(p + "transfer", HEX.formatHex(w.transfer()));
        state.setProperty(p + "third-party", HEX.formatHex(w.thirdParty()));
        state.setProperty(p + "hook", HEX.formatHex(w.hook()));
        state.setProperty(p + "issuance", HEX.formatHex(w.tuple().fields().issuanceLogic()));
        state.setProperty(p + "store-address", walletAddress("creg"));
        System.out.println("cip113 vault " + w.vaultId().hex() + " h=" + need(p + "script-hash") + " e="
                + need(p + "exit-delegate-hash") + " address=" + need(p + "address") + " shard="
                + need(p + "shard-script-hash"));
    }

    /**
     * {@code cip-deploy}: the deployment on L1 (reference scripts, the stake registrations of the withdraw-zero
     * scripts, then one transaction with the params UTxO, the registry origin and the controlled token's node, and the
     * CUSD mint to user1-user6's smart wallets). The token's node permissions its third-party logic to the
     * {@code cissuer} key (ADR-066 D1, the controlled variant).
     */
    static void cipDeploy() throws Exception {
        CWorld w = cworld();
        Map<String, byte[]> refs = new LinkedHashMap<>();
        refs.put("plb", w.plb());
        refs.put("dispatcher", w.dispatcher());
        refs.put("transfer", w.transfer());
        refs.put("hook", w.hook());
        refs.put("h", w.custody().custodyHash());
        refs.put("e", w.custody().exitDelegateHash());
        refs.put("shard", w.shard().scriptHash());
        for (Map.Entry<String, byte[]> ref : refs.entrySet()) {
            if (state.containsKey("ref.c." + ref.getKey())) continue;
            PlutusV3Script script = CSCRIPTS.get(HEX.formatHex(ref.getValue()));
            int bytes = HEX.parseHex(script.getCborHex()).length;
            Tx tx = new Tx().payToAddress(walletAddress("refstore"), List.of(Amount.lovelace(BigInteger.valueOf(
                    (bytes + 400L) * 4_310L + 1_000_000L))), script).from(walletAddress("hub"));
            String hash = submit("ref-c-" + ref.getKey(), builder().compose(tx).mergeOutputs(false)
                    .additionalSignersCount(1).withSigner(SignerProviders.signerFrom(secret("hub"))));
            state.setProperty("ref.c." + ref.getKey(), hash + "#0");
        }
        if (!state.containsKey("cvault.registered")) {
            Tx tx = new Tx().from(walletAddress("hub"));
            for (byte[] hash : List.of(w.dispatcher(), w.transfer(), w.hook(), w.custody().custodyHash(),
                    w.custody().exitDelegateHash())) {
                tx.registerStakeAddress(AddressProvider.getRewardAddress(Credential.fromScript(hash),
                        Networks.testnet()).toBech32());
            }
            state.setProperty("cvault.registered", submit("cip-register", builder().compose(tx)
                    .additionalSignersCount(1).withSigner(SignerProviders.signerFrom(secret("hub")))));
        }
        if (!state.containsKey("cvault.fixtures")) {
            byte[] tokenPolicy = w.token().policyId();
            ConstrPlutusData none = ConstrPlutusData.of(0, com.bloxbean.cardano.client.plutus.spec.BytesPlutusData.of(
                    new byte[0]));
            ConstrPlutusData paramsDatum = ConstrPlutusData.of(0, scriptCredential(w.dispatcher()),
                    scriptCredential(w.tuple().fields().issuanceLogic()), scriptCredential(w.transfer()),
                    scriptCredential(w.thirdParty()), scriptCredential(filled(28, 0xc9)), ConstrPlutusData.of(1));
            ConstrPlutusData origin = ConstrPlutusData.of(0, bytesData(new byte[0]), bytesData(tokenPolicy), none,
                    none, none, none, bytesData(new byte[0]));
            // ADR-066 D1: the controlled variant permissions the token's third-party logic to the issuer's key.
            ConstrPlutusData thirdPartyLogic = ConstrPlutusData.of(0, bytesData(keyHash("cissuer")));
            ConstrPlutusData node = ConstrPlutusData.of(0, bytesData(tokenPolicy), bytesData(filled(30, 0xff)), none,
                    scriptCredential(w.hook()), thirdPartyLogic, none, bytesData(new byte[0]));
            String store = walletAddress("creg");
            Tx tx = new Tx()
                    .mintAssets(keyPolicy("cparams"), assetOf(protocolParamsName(), 1))
                    .mintAssets(keyPolicy("creg"), List.of(assetOf(new byte[0], 1), assetOf(tokenPolicy, 1)))
                    .mintAssets(keyPolicy("cissuer"), assetOf(ascii(CTOKEN_NAME), 6_000_000_000L))
                    .payToContract(store, List.of(Amount.ada(3), Amount.asset(HEX.formatHex(keyPolicyId("cparams"))
                            + HEX.formatHex(protocolParamsName()), BigInteger.ONE)), paramsDatum)
                    .payToContract(store, List.of(Amount.ada(3), Amount.asset(HEX.formatHex(keyPolicyId("creg")),
                            BigInteger.ONE)), origin)
                    .payToContract(store, List.of(Amount.ada(3), Amount.asset(HEX.formatHex(keyPolicyId("creg"))
                            + HEX.formatHex(tokenPolicy), BigInteger.ONE)), node);
            for (int u = 1; u <= 6; u++) {
                tx.payToAddress(new Address(smartWallet("user" + u)).toBech32(), List.of(Amount.ada(5),
                        Amount.asset(ctokenUnit(), BigInteger.valueOf(1_000_000_000L))));
            }
            tx.from(walletAddress("hub"));
            String hash = submit("cip-fixtures", builder().compose(tx).mergeOutputs(false).additionalSignersCount(4)
                    .withSigner(SignerProviders.signerFrom(secret("hub")))
                    .withSigner(SignerProviders.signerFrom(secret("cparams")))
                    .withSigner(SignerProviders.signerFrom(secret("creg")))
                    .withSigner(SignerProviders.signerFrom(secret("cissuer"))));
            state.setProperty("cvault.fixtures", hash);
        }
    }

    static byte[] protocolParamsName() {
        return org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler.PROTOCOL_PARAMS_NAME;
    }

    static ConstrPlutusData scriptCredential(byte[] hash) {
        return ConstrPlutusData.of(1, bytesData(hash));
    }

    static com.bloxbean.cardano.client.plutus.spec.BytesPlutusData bytesData(byte[] value) {
        return com.bloxbean.cardano.client.plutus.spec.BytesPlutusData.of(value);
    }

    static Asset assetOf(byte[] name, long quantity) {
        return Asset.builder().name("0x" + HEX.formatHex(name)).value(BigInteger.valueOf(quantity)).build();
    }

    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    /** The CIP-113 vault's 16 shards, minted by the shard script itself at its own address ({@code [i] ‖ h}). */
    static void cipBootShards() throws Exception {
        String seed = need("seed.shardseed3");
        String[] parts = seed.split("#");
        Program program = shardScript(seed, need("shard-backend"), true);
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("cvault.shard-policy-id"))) throw new IllegalStateException("policy drift");
        String custody = need("cvault.script-hash");
        List<Asset> tokens = new ArrayList<>();
        for (int i = 0; i < 16; i++) tokens.add(assetOf(HEX.parseHex(shardTokenHex(i, custody)), 1));
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, tokens, BigIntPlutusData.of(0));
        for (int i = 0; i < 16; i++) {
            tx.payToContract(need("cvault.shard-address"), List.of(Amount.ada(2),
                    Amount.asset(policyId + shardTokenHex(i, custody), 1)),
                    GatewayPlutus.shardDatum(i, new byte[32]));
        }
        tx.withChangeAddress(walletAddress("shardseed3"), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("cip-boot-shards", builder().compose(tx).feePayer(walletAddress("shardseed3"))
                .collateralPayer(walletAddress("shardseed3")).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("shardseed3"))));
    }

    /** A FloorTopUpV1 (lovelace only) at the CIP-113 vault's smart wallet. */
    static void cipFloorTopUp(long lovelace) throws Exception {
        Tx tx = new Tx().payToContract(need("cvault.address"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                ConstrPlutusData.of(2)).from(walletAddress("floor"));
        submit("cip-floor-" + System.currentTimeMillis(), builder().compose(tx)
                .withSigner(SignerProviders.signerFrom(secret("floor"))));
    }

    static List<ResolvedOutput> cipRefs(String... names) throws Exception {
        List<ResolvedOutput> refs = new ArrayList<>();
        for (String name : names) refs.add(output(need("ref.c." + name)));
        return refs;
    }

    /** The builder's L1 view of the deployment: the live params UTxO and the registry at the store address. */
    static List<ResolvedOutput> cipStore() throws Exception {
        return outputs(need("cvault.store-address"));
    }

    static org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler.L1 cipL1(
            List<ResolvedOutput> store, CWorld w) {
        return org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.l1(store,
                w.deployment().registryNodePolicy(), outpoint -> {
                    try {
                        return Optional.of(output(outpoint.txIdHex() + "#" + outpoint.index()));
                    } catch (Exception missing) {
                        return Optional.empty();
                    }
                });
    }

    /**
     * {@code cip-deposit <user> <qty> [lovelace]}: a ProgrammableDepositBuilder deposit of CUSD from the user's smart
     * wallet to the vault, credited to the user's account, funded and signed by the user's own key.
     */
    static void cipDeposit(String user, BigInteger quantity, long lovelace) throws Exception {
        CWorld w = cworld();
        List<ResolvedOutput> store = cipStore();
        ResolvedOutput params = org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.params(store,
                w.deployment().paramsPolicy()).orElseThrow(() -> new IllegalStateException("no live params UTxO"));
        var wiring = org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler.LiveWiring.of(
                w.deployment(), params, List.of(w.tuple()));
        List<ResolvedOutput> mine = outputs(new Address(smartWallet(user)).toBech32()).stream()
                .filter(out -> out.quantityOf(w.token()).signum() > 0).toList();
        if (mine.isEmpty()) throw new IllegalStateException(user + " holds no CUSD in its smart wallet");
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        Window win = window();
        var request = new org.yanoproject.x.assets.cardano.support.settlement.ProgrammableDepositBuilder.Request(mine,
                keyHash(user), w.custody().smartWallet(), w.token(), quantity, BigInteger.valueOf(lovelace),
                accountId(user), keyHash(user), userFunding(user), cipRefs("plb", "dispatcher", "transfer", "hook"),
                win.validFrom(), win.ttl());
        var built = org.yanoproject.x.assets.cardano.support.settlement.ProgrammableDepositBuilder.build(
                w.deployment(), wiring, cipL1(store, w),
                org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.adapter(
                        org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.TEST_SUBSTANDARD,
                        w.token().policyId()), hash -> BigInteger.ZERO, w.vaultId(), request, pp, evaluator(backend));
        Transaction tx = built.assembled().transaction();
        byte[] cbor = tx.serialize();
        String txId = TransactionUtil.getTxHash(cbor);
        signAndSubmit("cip-deposit", cbor, Hash32.ofHex(txId), user, true);
        System.out.println("{\"tx\":\"" + txId + "\",\"depositId\":\"" + built.depositId().hex() + "\"}");
    }

    /** {@code cip-listing}: the ADR-066 listing check, as the member doctor runs it, on the live registry node. */
    static void cipListing() throws Exception {
        CWorld w = cworld();
        List<ResolvedOutput> store = cipStore();
        ResolvedOutput node = store.stream().filter(out ->
                org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.registryNode(out,
                        w.deployment().registryNodePolicy()).filter(found -> Arrays.equals(found.key(),
                        w.token().policyId())).isPresent()).findFirst()
                .orElseThrow(() -> new IllegalStateException("the token's registry node is not live"));
        Optional<String> refusal = org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.controlsListingRefusal(
                org.yanoproject.x.assets.cardano.support.settlement.Cip113L1.TEST_SUBSTANDARD, w.token().policyId(),
                node, w.deployment().registryNodePolicy(), List.of());
        System.out.println("{\"controlsListing\":\"" + refusal.orElse("PASS") + "\",\"node\":\""
                + node.outpoint() + "\",\"thirdPartyLogicKey\":\"" + HEX.formatHex(keyHash("cissuer")) + "\"}");
    }

    static void cipTokens(String user) throws Exception {
        BigInteger total = BigInteger.ZERO;
        for (ResolvedOutput out : outputs(new Address(smartWallet(user)).toBech32())) {
            total = total.add(out.quantityOf(ctoken()));
        }
        System.out.println("{\"user\":\"" + user + "\",\"smartWallet\":\"" + new Address(smartWallet(user)).toBech32()
                + "\",\"cusd\":\"" + total + "\"}");
    }

    /** {@code cose <wallet> <payloadHex>}: a CIP-30 signData by the wallet's key (enterprise address header). */
    static void cose(String wallet, byte[] payload) {
        byte[][] cose = signData(wallet, payload);
        System.out.println("{\"keyHash\":\"" + HEX.formatHex(keyHash(wallet)) + "\",\"coseSign1Hex\":\""
                + HEX.formatHex(cose[0]) + "\",\"coseKeyHex\":\"" + HEX.formatHex(cose[1]) + "\"}");
    }

    /**
     * {@code gov <hold <user|accountHex> <reasonHex> | resume <user|accountHex> | relax <vaultIndex> <powers>>
     * <appBase>...}: a members' threshold governance command, signed by each named node's member key.
     */
    static void gov(String[] args) throws Exception {
        JsonNode status = JSON.readTree(get(plugin() + "payments-governance"));
        long sequence = status.path("sequence").asLong();
        PaymentsGovernanceV1.Action action;
        int next;
        switch (args[0]) {
            case "hold" -> {
                action = new PaymentsGovernanceV1.AccountHold(accountOf(args[1]), Hash32.ofHex(args[2]));
                next = 3;
            }
            case "resume" -> {
                action = new PaymentsGovernanceV1.AccountResume(accountOf(args[1]));
                next = 2;
            }
            case "relax" -> {
                action = new PaymentsGovernanceV1.AssetControlsRelax(vaultId(Integer.parseInt(args[1])),
                        Integer.parseInt(args[2]));
                next = 3;
            }
            default -> throw new IllegalArgumentException("hold | resume | relax");
        }
        byte[] command = new PaymentsGovernanceV1.Command(sequence, action).encode();
        System.out.println("{\"sequence\":" + sequence + ",\"commandHex\":\"" + HEX.formatHex(command) + "\"}");
        for (int i = next; i < args.length; i++) {
            String base = args[i].endsWith("/") ? args[i] : args[i] + "/";
            String url = base.replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/"
                    + need("chain-id") + "/") + "payments-governance/commands";
            System.out.println(post(url, command, "application/octet-stream"));
        }
    }

    static byte[] accountOf(String userOrHex) {
        return WALLETS.containsKey(userOrHex) ? accountId(userOrHex) : HEX.parseHex(userOrHex);
    }

    /**
     * The CIP-113 vault (index 2) in the ledger with its ADR-066 controls, the deposit, payout, shard-bootstrap and
     * wiring observers, and the executor.
     */
    static void cip113Args(List<String> args, String m, String x) {
        String c = "cvault.";
        String key = "vaults.2.";
        String depth = need("stability-depth");
        args.add(m + key + "asset=" + need(c + "asset"));
        args.add(m + key + "script-hash=" + need(c + "script-hash"));
        args.add(m + key + "address=" + need(c + "address"));
        args.add(m + key + "ticker=CUSD");
        args.add(m + key + "decimals=6");
        args.add(m + key + "custody=cip113");
        String p = m + key + "cip113.";
        args.add(p + "bootstrap-tx=" + need("cvault.fixtures"));
        args.add(p + "params-policy=" + need(c + "params-policy"));
        args.add(p + "plb-hash=" + need(c + "plb"));
        args.add(p + "registry-node-policy=" + need(c + "registry-policy"));
        args.add(p + "exit-delegate-hash=" + need(c + "exit-delegate-hash"));
        args.add(p + "substandard=yano-x-test");
        args.add(p + "params-outpoint=" + need("cvault.fixtures") + "#0");
        args.add(p + "dispatcher=" + need(c + "dispatcher"));
        args.add(p + "issuance-logic=" + need(c + "issuance"));
        args.add(p + "transfer=" + need(c + "transfer"));
        args.add(p + "third-party=" + need(c + "third-party"));
        args.add(p + "transfer-delegate=" + need(c + "transfer"));
        args.add(p + "third-party-delegate=" + need(c + "third-party"));
        args.add(p + "baseline-transfer-logic=" + need(c + "hook"));
        args.add(m + "cip113.wiring-observer-id=awiring");
        // ADR-066: FREEZE, FORCED_TRANSFER, PAUSE and KYC; a 2-of-3 admin; forcedTransfer 2-of-2; one verifier.
        String k = m + key + "controls.";
        args.add(k + "powers=FREEZE,FORCED_TRANSFER,PAUSE,KYC");
        args.add(k + "admin.threshold=2");
        args.add(k + "admin.keys=" + sortedKeys("admin1", "admin2", "admin3"));
        args.add(k + "roles.forced-transfer.threshold=2");
        args.add(k + "roles.forced-transfer.keys=" + sortedKeys("enforcer1", "enforcer2"));
        args.add(k + "kyc.require-sender=false");
        args.add(k + "kyc.require-receiver=false");
        args.add(k + "kyc.verifiers=" + sortedKeys("verifier"));
        for (String observer : List.of("deposits", "payouts", "shardboot")) {
            String o = "-Dyano.app-chain.observers." + observer + "." + key;
            args.add(o + "asset=" + need(c + "asset"));
            args.add(o + "script-hash=" + need(c + "script-hash"));
            args.add(o + "address=" + need(c + "address"));
            args.add(o + "custody=cip113");
            args.add(o + "cip113.plb-hash=" + need(c + "plb"));
            args.add(o + "cip113.exit-delegate-hash=" + need(c + "exit-delegate-hash"));
            if (observer.equals("deposits")) {
                args.add(o + "cip113.params-policy=" + need(c + "params-policy"));
            } else {
                args.add(o + "shard-policy-id=" + need(c + "shard-policy-id"));
                args.add(o + "shard-script-hash=" + need(c + "shard-script-hash"));
                args.add(o + "shard-address=" + need(c + "shard-address"));
                args.add(o + "shard-seed=" + need(c + "shard-seed"));
            }
        }
        String wiring = "-Dyano.app-chain.observers.awiring.";
        args.add(wiring + "type=asset-cip113-wiring-v1");
        args.add(wiring + "params-policy=" + need(c + "params-policy"));
        args.add(wiring + "domain.address-network-id=" + NETWORK_ID);
        args.add(wiring + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(wiring + "domain.chain-id=" + need("chain-id"));
        args.add(wiring + "domain.genesis-id=" + chainGenesis());
        args.add(wiring + "min-stability-depth=" + depth);
        String e = x + key;
        args.add(e + "asset=" + need(c + "asset"));
        args.add(e + "script-hash=" + need(c + "script-hash"));
        args.add(e + "address=" + need(c + "address"));
        args.add(e + "custody=cip113");
        args.add(e + "cip113.plb-hash=" + need(c + "plb"));
        args.add(e + "cip113.exit-delegate-hash=" + need(c + "exit-delegate-hash"));
        args.add(e + "shard-policy-id=" + need(c + "shard-policy-id"));
        args.add(e + "shard-script-hash=" + need(c + "shard-script-hash"));
        args.add(e + "shard-address=" + need(c + "shard-address"));
        args.add(e + "shard-seed=" + need(c + "shard-seed"));
        args.add(e + "script-ref=" + need("ref.c.h"));
        args.add(e + "shard-script-ref=" + need("ref.c.shard"));
        args.add(e + "cip113.params-policy=" + need(c + "params-policy"));
        args.add(e + "cip113.registry-node-policy=" + need(c + "registry-policy"));
        args.add(e + "cip113.params-address=" + need(c + "store-address"));
        args.add(e + "cip113.registry-address=" + need(c + "store-address"));
        args.add(e + "cip113.reference-scripts=" + need("ref.c.plb") + "," + need("ref.c.dispatcher") + ","
                + need("ref.c.transfer") + "," + need("ref.c.hook"));
        args.add(e + "cip113.substandard=yano-x-test");
    }


    /**
     * {@code issuer-raw <bodyHex> <wallet>...}: signs the issuer body with each wallet, assembles IssuerCommandV1
     * without the domain API's pre-check, and submits it on asset-payments.issuer (to show what the ledger itself
     * does with a command the pre-check would refuse).
     */
    static void issuerRaw(String bodyHex, String[] wallets) throws Exception {
        byte[] body = HEX.parseHex(bodyHex);
        List<org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.Signature> signatures = new ArrayList<>();
        for (String wallet : wallets) {
            byte[][] cose = signData(wallet, body);
            signatures.add(org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.signature(cose[0], cose[1]));
        }
        byte[] message = org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.assemble(
                org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.Body.decode(body), signatures).encode();
        ObjectNode request = JSON.createObjectNode();
        request.put("topic", "asset-payments.issuer");
        request.put("bodyHex", HEX.formatHex(message));
        System.out.println(post(app() + "messages", JSON.writeValueAsBytes(request), "application/json"));
    }

    /** {@code kyc-raw <bodyHex> <wallet>}: the verifier's signed attestation, submitted without the pre-check. */
    static void kycRaw(String bodyHex, String wallet) throws Exception {
        byte[] body = HEX.parseHex(bodyHex);
        byte[][] cose = signData(wallet, body);
        byte[] message = org.yanoproject.x.assetpayments.contracts.KycAttestationV1.assemble(
                org.yanoproject.x.assetpayments.contracts.KycAttestationV1.Body.decode(body), cose[0], cose[1])
                .encode();
        ObjectNode request = JSON.createObjectNode();
        request.put("topic", org.yanoproject.x.assetpayments.contracts.KycAttestationV1.TOPIC);
        request.put("bodyHex", HEX.formatHex(message));
        System.out.println(post(app() + "messages", JSON.writeValueAsBytes(request), "application/json"));
    }

    static String sortedKeys(String... wallets) {
        return String.join(",", Arrays.stream(wallets).map(w -> HEX.formatHex(keyHash(w))).sorted().toList());
    }


    // ------------------------------------------------------------------ the ADR-065 open vault

    /** {@code GW_OPEN_VAULT=1}: the deployment adds the ADR-065 open vault (persisted by {@code derive}). */
    static boolean openVaultRequested() {
        return "1".equals(System.getenv("GW_OPEN_VAULT")) || state.getProperty("open.script-hash") != null;
    }

    static boolean openVault() {
        return state.getProperty("open.script-hash") != null;
    }

    static VaultPins.Anchor anchorPins() {
        return new VaultPins.Anchor(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")),
                HEX.parseHex(need("anchor.script-hash")), HEX.parseHex(chainGenesis()), ascii(anchorApplication()),
                ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
    }

    /** The open vault's parameters (ADR-065 D3), exactly as the settlement executor derives them at startup. */
    static OpenVaultBackend.Parameters openParameters() {
        return new OpenVaultBackend.Parameters(domain(), NETWORK_ID, anchorPins(),
                HEX.parseHex(need("open.shard-policy-id")), HEX.parseHex(need("exit.policy-id")),
                HEX.parseHex(need("exit.script-hash")), claimPrefix(), depositPrefix(), exitPrefix(),
                statusKey(), 16, 8, BigInteger.valueOf(Long.parseLong(need("open.continuation-floor"))),
                EXIT_DELAY_FLOOR, EXIT_DELAY_CEILING, MAX_PAUSE);
    }

    static OpenVaultBackend.Scripts openScripts() {
        OpenVaultBackend.Scripts scripts = OpenVaultBackend.parse(need("open.backend")).derive(openParameters());
        if (!HEX.formatHex(scripts.vaultHash()).equals(need("open.script-hash"))) {
            throw new IllegalStateException("open vault drift");
        }
        return scripts;
    }

    /** D1 steps 4-5: the open vault's shard (its own thread policy), then {@code e} and the open vault. */
    static void deriveOpenVault(ShardBackend shardBackend) throws Exception {
        String seed = need("seed.shardseed2");
        String shardPolicyId = hash(shardScript(seed, shardBackend.id(), false));
        state.setProperty("open.shard-policy-id", shardPolicyId);
        state.setProperty("open.backend", System.getenv().getOrDefault("GW_OPEN_BACKEND", "aiken"));
        state.setProperty("open.continuation-floor", System.getenv().getOrDefault("GW_OPEN_FLOOR", "2500000"));
        OpenVaultBackend.Scripts scripts = OpenVaultBackend.parse(need("open.backend")).derive(openParameters());
        OpenVaultBackend.requireWithinGuard(scripts);
        String vaultHash = HEX.formatHex(scripts.vaultHash());
        state.setProperty("open.script-hash", vaultHash);
        state.setProperty("open.address", scriptAddress(vaultHash));
        state.setProperty("open.exit-delegate-hash", HEX.formatHex(scripts.exitDelegateHash()));
        state.setProperty("open.vault-id", GatewayIds.openVaultId(domain()).hex());
        state.setProperty("open.script-bytes", Integer.toString(scripts.vaultFlat().length));
        state.setProperty("open.exit-delegate-bytes", Integer.toString(scripts.exitDelegateFlat().length));
        String shardHash = HEX.formatHex(shardBackend.derive(HEX.parseHex(seed.split("#")[0]),
                Long.parseLong(seed.split("#")[1]), NETWORK_ID).scriptHash());
        if (!shardHash.equals(shardPolicyId)) {
            throw new IllegalStateException("ShardBackend.derive disagrees with julc");
        }
        state.setProperty("open.shard-script-hash", shardHash);
        state.setProperty("open.shard-address", scriptAddress(shardHash));
        state.setProperty("open.shard-seed", seed);
        System.out.println("open vault (" + need("open.backend") + ") hash=" + vaultHash + " bytes="
                + scripts.vaultFlat().length + " e=" + need("open.exit-delegate-hash") + " ("
                + scripts.exitDelegateFlat().length + " bytes) shard=" + shardHash + " id=" + need("open.vault-id"));
    }

    /** The exact flat program as a Plutus V3 reference script, without re-encoding it. */
    static PlutusV3Script flatScript(byte[] flat) {
        return PlutusV3Script.builder().type("PlutusScriptV3").cborHex(HEX.formatHex(cbor(cbor(flat)))).build();
    }

    static byte[] cbor(byte[] value) {
        return cat(bstrHead(value.length), value);
    }

    static AssetId unit(String unit) {
        if (unit.equals("usdm")) return asset(1);
        if (unit.contains(".")) return AssetId.ofHex(unit.substring(0, unit.indexOf('.')), unit.substring(unit.indexOf('.') + 1));
        return AssetId.ofHex(unit.substring(0, 56), unit.substring(56));
    }

    static String unitString(AssetId asset) {
        return HEX.formatHex(asset.policyId()) + HEX.formatHex(asset.assetName());
    }

    static Hash32 laneId(AssetId asset) {
        return GatewayIds.laneId(domain(), asset);
    }

    static OpenVaultPins openPins() {
        return new OpenVaultPins(new VaultPins.Open(domain(), HEX.parseHex(need("open.exit-delegate-hash")),
                OpenVaultBackend.parse(need("open.backend"))), NETWORK_ID, HEX.parseHex(need("open.script-hash")),
                new Address(need("open.address")).getBytes(), HEX.parseHex(need("open.shard-policy-id")),
                HEX.parseHex(need("open.shard-script-hash")), new Address(need("open.shard-address")).getBytes(),
                ShardBackend.parseSeed(need("open.shard-seed"), "open.shard-seed"), anchorPins(),
                HEX.parseHex(need("exit.policy-id")), HEX.parseHex(need("exit.script-hash")),
                claimPrefix(), depositPrefix(), exitPrefix(), statusKey(),
                BigInteger.valueOf(Long.parseLong(need("open.continuation-floor"))), 16, 8, MAX_PAUSE,
                ShardBackend.parse(need("shard-backend")));
    }

    /** The open vault's, its shard's and {@code e}'s reference scripts, each in its own transaction. */
    static void publishOpenRefs() throws Exception {
        OpenVaultBackend.Scripts scripts = openScripts();
        Program shard = shardScript(need("seed.shardseed2"), need("shard-backend"), false);
        if (!hash(shard).equals(need("open.shard-script-hash"))) throw new IllegalStateException("open shard drift");
        Map<String, PlutusV3Script> refs = new LinkedHashMap<>();
        refs.put("vault", flatScript(scripts.vaultFlat()));
        refs.put("delegate", flatScript(scripts.exitDelegateFlat()));
        refs.put("shard", JulcScriptAdapter.fromProgram(shard));
        for (Map.Entry<String, PlutusV3Script> ref : refs.entrySet()) {
            PlutusV3Script script = ref.getValue();
            int bytes = HEX.parseHex(script.getCborHex()).length;
            long lovelace = (bytes + 400L) * 4_310L + 1_000_000L;
            Tx tx = new Tx().payToAddress(walletAddress("refstore"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                    script).from(walletAddress("hub"));
            String key = "ref-open-" + ref.getKey();
            String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                    .withSigner(SignerProviders.signerFrom(secret("hub"))));
            state.setProperty("ref.open." + ref.getKey(), hash + "#0");
            state.setProperty("ref.open." + ref.getKey() + ".script-bytes", Integer.toString(bytes));
            String onChain = JSON.readTree(get(l1() + "utxos/" + hash + "/0")).path("reference_script_hash").asText();
            String expected = switch (ref.getKey()) {
                case "vault" -> need("open.script-hash");
                case "delegate" -> need("open.exit-delegate-hash");
                default -> need("open.shard-script-hash");
            };
            if (!onChain.isEmpty() && !onChain.equals(expected)) {
                throw new IllegalStateException("reference script " + key + " has hash " + onChain + ", not " + expected);
            }
        }
    }

    /** The open vault's 16 shard threads at its own shard address (059-D8c, ADR-065 D1). */
    static void bootOpenShards() throws Exception {
        String seed = need("seed.shardseed2");
        String[] parts = seed.split("#");
        Program program = shardScript(seed, need("shard-backend"), false);
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("open.shard-policy-id"))) throw new IllegalStateException("policy drift");
        String vaultHash = need("open.script-hash");
        List<Asset> tokens = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            tokens.add(Asset.builder().name("0x" + shardTokenHex(i, vaultHash)).value(BigInteger.ONE).build());
        }
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, tokens, BigIntPlutusData.of(0));
        for (int i = 0; i < 16; i++) {
            tx.payToContract(need("open.shard-address"), List.of(Amount.ada(2),
                    Amount.asset(policyId + shardTokenHex(i, vaultHash), 1)),
                    GatewayPlutus.shardDatum(i, new byte[32]));
        }
        tx.withChangeAddress(walletAddress("shardseed2"), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("boot-open-shards", builder().compose(tx).feePayer(walletAddress("shardseed2"))
                .collateralPayer(walletAddress("shardseed2")).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("shardseed2"))));
    }

    /**
     * Registers the exit delegate's reward credential {@code Script(e)} (the bootstrap runbook step): every EXIT-only
     * action withdraws from it and fails on L1 until it is registered.
     */
    /**
     * The exit delegate's withdrawable reward balance, read from the user's L1 node ({@code accounts/<stake address>},
     * {@code withdrawable_amount}). Conway withdraws a reward account whole, so every delegated EXIT action
     * (balance-exit, consolidate, refund-uncredited, refund-absent) withdraws exactly this; a positive balance, such
     * as a returned governance deposit, would otherwise block them. Refuses when the node cannot tell.
     */
    static BigInteger delegateRewardBalance() throws Exception {
        String reward = AddressProvider.getRewardAddress(Credential.fromScript(
                HEX.parseHex(need("open.exit-delegate-hash"))), Networks.testnet()).getAddress();
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "accounts/" + reward))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new UserExits.Refused("the L1 node cannot read the exit delegate's reward account " + reward
                    + " (HTTP " + response.statusCode() + "); a delegated exit-mode action must withdraw its whole"
                    + " balance (is it registered? see register-delegate)");
        }
        String amount = JSON.readTree(response.body()).path("withdrawable_amount").asText("");
        if (!amount.matches("\\d+")) {
            throw new UserExits.Refused("the L1 node reports no withdrawable amount for " + reward);
        }
        return new BigInteger(amount);
    }

    static void registerDelegate() throws Exception {
        String reward = AddressProvider.getRewardAddress(Credential.fromScript(HEX.parseHex(need("open.exit-delegate-hash"))),
                Networks.testnet()).getAddress();
        Tx tx = new Tx().registerStakeAddress(reward).from(walletAddress("hub"));
        submit("register-exit-delegate", builder().compose(tx)
                .withSigner(SignerProviders.signerFrom(secret("hub"))));
        System.out.println("registered " + reward);
    }

    /** A new native token after genesis: {@code ovissuer}'s single-key policy, the given ASCII asset name. */
    static void mintNew(String name, long quantity) throws Exception {
        ScriptPubkey policy = new ScriptPubkey(HEX.formatHex(keyHash("ovissuer")));
        Asset asset = Asset.builder().name("0x" + HEX.formatHex(ascii(name))).value(BigInteger.valueOf(quantity)).build();
        Tx tx = new Tx().mintAssets(policy, asset, walletAddress("ovissuer")).from(walletAddress("ovissuer"));
        submit("mint-" + name, builder().compose(tx).withSigner(SignerProviders.signerFrom(secret("ovissuer"))));
        String unit = policy.getPolicyId() + HEX.formatHex(ascii(name));
        state.setProperty("newtoken." + name, unit);
        System.out.println("{\"unit\":\"" + unit + "\",\"laneId\":\"" + laneId(unit(unit)).hex() + "\"}");
    }

    static String tokenUnit(String nameOrUnit) {
        String known = state.getProperty("newtoken." + nameOrUnit);
        if (known != null) return known;
        if (nameOrUnit.equals("usdm")) return tokenUnit();
        return nameOrUnit;
    }

    /** {@code send-new <name|unit> <qty> <user>...}: from {@code ovissuer}, 3 ADA each. */
    static void sendNew(String token, long quantity, String[] users) throws Exception {
        Tx tx = new Tx().from(walletAddress("ovissuer"));
        for (String user : users) {
            tx.payToAddress(address(user), List.of(Amount.ada(3), Amount.asset(tokenUnit(token),
                    BigInteger.valueOf(quantity))));
        }
        submit("send-" + token + "-" + users[0], builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("ovissuer"))));
    }

    /**
     * {@code deposit-open <user> <lovelace> [<token> <qty>]...}: a deposit to the open vault (D7) with the user's
     * {@code DepositDatumV1}; its id is {@code DepositId(laneOf(value), tx, 0)}.
     */
    static void depositOpen(String[] args) throws Exception {
        String user = args[0];
        DepositDatumV1 datum = new DepositDatumV1(accountId(user), rawAddress(user), keyHash(user));
        com.bloxbean.cardano.client.plutus.spec.PlutusData plutus =
                com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum.encode());
        List<Amount> amounts = new ArrayList<>(List.of(Amount.lovelace(new BigInteger(args[1]))));
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        for (int i = 2; i + 1 < args.length; i += 2) {
            String unit = tokenUnit(args[i]);
            amounts.add(Amount.asset(unit, new BigInteger(args[i + 1])));
            assets.put(unit(unit), new BigInteger(args[i + 1]));
        }
        Tx tx = new Tx().payToContract(need("open.address"), amounts, plutus).from(walletAddress(user));
        String key = "deposit-open-" + user + "-" + System.currentTimeMillis();
        String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(user))));
        Hash32 scope = GatewayIds.laneOf(domain(), assets);
        Hash32 depositId = GatewayIds.depositId(scope, Hash32.ofHex(hash), 0);
        System.out.println("{\"tx\":\"" + hash + "\",\"index\":0,\"scope\":\"" + scope.hex()
                + "\",\"depositId\":\"" + depositId.hex() + "\"}");
    }

    /** {@code lane-topup <token> <lovelace>}: one lovelace-only {@code LaneTopUpV1(laneId)} from the floor wallet. */
    static void laneTopUp(String token, long lovelace) throws Exception {
        Hash32 lane = laneId(unit(tokenUnit(token)));
        Tx tx = new Tx().payToContract(need("open.address"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                OpenVaultPlutus.laneTopUp(lane)).from(walletAddress("floor"));
        submit("lane-topup-" + token + "-" + System.currentTimeMillis(), builder().compose(tx)
                .withSigner(SignerProviders.signerFrom(secret("floor"))));
        System.out.println("{\"laneId\":\"" + lane.hex() + "\"}");
    }

    static String plugin() {
        return app().replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/" + need("chain-id") + "/");
    }

    /**
     * {@code gov-register <token> <ticker> <decimals> <appBase>...}: the members' threshold {@code ASSET_REGISTER}
     * (ADR-065 D6). Each listed node signs the same command bytes as its member key through the privileged
     * payments-governance route; the sequence is the committed {@code ap/gov-seq}.
     */
    static void govRegister(String[] args) throws Exception {
        AssetId asset = unit(tokenUnit(args[0]));
        JsonNode status = JSON.readTree(get(plugin() + "payments-governance"));
        long sequence = status.path("sequence").asLong();
        byte[] command = new PaymentsGovernanceV1.Command(sequence,
                new PaymentsGovernanceV1.AssetRegister(asset, args[1], Long.parseLong(args[2]))).encode();
        for (int i = 3; i < args.length; i++) {
            String base = args[i].endsWith("/") ? args[i] : args[i] + "/";
            String url = base.replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/"
                    + need("chain-id") + "/") + "payments-governance/commands";
            System.out.println(post(url, command, "application/octet-stream"));
        }
    }

    static void openIntent(String user, String action, String depositId) throws Exception {
        System.out.println(submitIntent(user, action, new PaymentsBodies.DepositRef(Hash32.ofHex(depositId)).encode()));
    }

    static String depositRecordById(String scope, String depositId) throws Exception {
        Hash32 id = Hash32.ofHex(depositId);
        Optional<DepositRecordV1> record = SettlementQueries.decodeDeposit(id, query(SettlementQueries.DEPOSIT,
                id.bytes()));
        ObjectNode out = JSON.createObjectNode();
        out.put("depositId", id.hex());
        record.ifPresent(r -> {
            out.put("status", r.status().name());
            out.put("reason", r.reason().name());
            out.put("shape", r.shape().name());
            out.put("height", r.height());
            out.put("creditedAmount", r.creditedAmount().toString());
            out.put("creditedLovelace", r.creditedLovelace().toString());
        });
        return out.toString();
    }

    static String laneBalance(String user, String token) throws Exception {
        AssetAccounts keys = new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public void put(byte[] key, byte[] value) { }
            @Override public void delete(byte[] key) { }
        });
        Optional<byte[]> bytes = entry(keys.exitLeafKey(laneId(unit(tokenUnit(token))), accountId(user)));
        ObjectNode out = JSON.createObjectNode();
        out.put("user", user);
        out.put("token", token);
        if (bytes.isPresent()) {
            ExitLeafV1 leaf = ExitLeafV1.decode(bytes.get());
            out.put("amount", leaf.amount().toString());
            out.put("vaultLovelace", leaf.vaultLovelace().toString());
        } else {
            out.put("amount", "0");
            out.put("vaultLovelace", "0");
        }
        return out.toString();
    }

    /**
     * {@code refund-released <tx#index> [submit]}: the depositor's {@code RefundReleased} (V22) of an
     * {@code UNCREDITED(RELEASED)} open-vault deposit, proved under the live anchor's root, signed by the deposit's
     * refund key (a drill wallet) which also pays the fee.
     */
    static void refundReleased(String outpoint, boolean submit) throws Exception {
        OpenVaultPins pins = openPins();
        ResolvedOutput deposit = output(outpoint);
        OpenVaultTxBuilder.RefundPins refund = OpenVaultTxBuilder.refundPins(deposit.inlineDatum().orElseThrow());
        String wallet = WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name), refund.refundKeyHash()))
                .findFirst().orElseThrow(() -> new IllegalStateException("the refund key is no drill wallet"));
        byte[] genesis = HEX.parseHex(chainGenesis());
        ResolvedOutput anchorOut = null;
        org.yanoproject.x.assets.contracts.AnchorObservationV1.Anchored anchored = null;
        for (var out : outputs(scriptAddress(need("anchor.script-hash")))) {
            AssetId thread = AssetId.of(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")));
            if (!out.quantityOf(thread).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(),
                    genesis, ascii(anchorApplication()), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
            if (datum.isPresent()) {
                anchorOut = out;
                anchored = datum.get();
            }
        }
        if (anchored == null) throw new IllegalStateException("no live anchor");
        var proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(anchored.height(),
                anchored.stateRoot().bytes(), GatewayDevnet::restProof);
        var exitMode = outputs(need("exit.address")).stream()
                .filter(out -> out.quantityOf(AssetId.of(HEX.parseHex(need("exit.policy-id")),
                        HEX.parseHex(need("exit.script-hash"))))
                        .equals(BigInteger.ONE)).findFirst().orElseThrow();
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        com.bloxbean.cardano.client.api.TransactionEvaluator evaluator = (cbor, utxos) ->
                backend.getTransactionService().evaluateTx(cbor);
        var funding = outputs(walletAddress(wallet)).stream().filter(out -> out.assets().isEmpty()
                && out.referenceScript().isEmpty()).sorted((a, b) -> b.lovelace().compareTo(a.lovelace())).limit(2)
                .toList();
        long now = System.currentTimeMillis();
        long slot = nowSlot();
        var context = new OpenVaultTxBuilder.Context(pins, exitMode, Optional.of(anchorOut),
                List.of(output(need("ref.open.vault"))), new PayoutTxBuilder.Funding(funding, rawAddress(wallet)),
                slot - 30, slot + Math.min(600, 120_000 / slotLengthMs()), pp, BigInteger.ZERO);
        var built = OpenVaultTxBuilder.refundReleased(context, deposit, proofs, evaluator);
        Transaction tx = Transaction.deserialize(built.cbor());
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(built.txId().bytes(), seed(wallet));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub(wallet), signature)));
        byte[] signed = tx.serialize();
        System.out.println("{\"txId\":\"" + built.txId().hex() + "\",\"anchorHeight\":" + anchored.height()
                + ",\"refundTo\":\"" + walletAddress(wallet) + "\",\"fee\":" + built.fee() + ",\"bytes\":"
                + signed.length + "}");
        if (!submit) return;
        String response = post(l1() + "tx/submit", signed, "application/cbor");
        state.setProperty("tx.refund-released-" + now, built.txId().hex());
        System.out.println("{\"submitted\":" + response + "}");
        if (!waitTx(built.txId().hex(), 90)) throw new IllegalStateException("refund not confirmed");
        System.out.println("{\"confirmed\":\"" + built.txId().hex() + "\"}");
    }

    static PlutusData[] vaultParams(Hash32 domain, AssetId asset, PlutusData[] anchor, String shardPolicyId,
                                    String exitPolicyId, String exitHash) {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes()),
                PlutusData.bytes(asset.policyId()), PlutusData.bytes(asset.assetName()), PlutusData.integer(0),
                PlutusData.integer(NETWORK_ID)));
        params.addAll(List.of(anchor));
        params.addAll(List.of(PlutusData.bytes(HEX.parseHex(shardPolicyId)), PlutusData.bytes(HEX.parseHex(exitPolicyId)),
                PlutusData.bytes(HEX.parseHex(exitHash)), PlutusData.bytes(claimPrefix()),
                PlutusData.bytes(depositPrefix()), PlutusData.bytes(exitPrefix()),
                PlutusData.bytes(statusKey()), PlutusData.integer(16), PlutusData.integer(8),
                PlutusData.integer(FLOOR), PlutusData.integer(EXIT_DELAY_FLOOR), PlutusData.integer(EXIT_DELAY_CEILING),
                PlutusData.integer(MAX_PAUSE)));
        return params.toArray(PlutusData[]::new);
    }

    static Program vaultProgram(int v) throws IOException {
        byte[] anchorName = HEX.parseHex(need("anchor.asset-name"));
        PlutusData[] anchor = {PlutusData.bytes(HEX.parseHex(need("anchor.policy-id"))), PlutusData.bytes(anchorName),
                PlutusData.bytes(HEX.parseHex(need("anchor.script-hash"))),
                PlutusData.bytes(HEX.parseHex(chainGenesis())),
                PlutusData.bytes(ascii(anchorApplication())), PlutusData.bytes(ascii(COMMITMENT_PROFILE)),
                PlutusData.bytes(HEX.parseHex(FPRINT))};
        Program vault = gateway("AssetVaultValidator", vaultParams(domain(), asset(v), anchor,
                need("vault." + v + ".shard-policy-id"), need("exit.policy-id"), need("exit.script-hash")));
        if (!hash(vault).equals(need("vault." + v + ".script-hash"))) throw new IllegalStateException("vault drift");
        return vault;
    }

    static Program shardProgram(int v) throws IOException {
        Program shard = shardScript(need("seed.shardseed" + v), need("shard-backend"), false);
        if (!hash(shard).equals(need("vault." + v + ".shard-script-hash"))) throw new IllegalStateException("drift");
        return shard;
    }

    /**
     * The applied vault's size with production-length parameters: a 32-byte asset name, a 32-byte chain id as the
     * anchor's thread name, and the longest claim, deposit, exit and status keys a composite component can have.
     */
    static void vaultSizes(boolean publish) throws Exception {
        PlutusData[] anchor = {PlutusData.bytes(new byte[28]), PlutusData.bytes(new byte[32]),
                PlutusData.bytes(new byte[28]), PlutusData.bytes(new byte[32]), PlutusData.bytes(new byte[64]),
                PlutusData.bytes(ascii(COMMITMENT_PROFILE)), PlutusData.bytes(new byte[32])};
        AssetId token = AssetId.of(new byte[28], new byte[32]);
        for (int prefix : new int[] {9, 32, 64}) {
            byte[] p = new byte[prefix];
            Arrays.fill(p, (byte) 'k');
            List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(new byte[32]),
                    PlutusData.bytes(token.policyId()), PlutusData.bytes(token.assetName()), PlutusData.integer(0),
                    PlutusData.integer(1)));
            params.addAll(List.of(anchor));
            params.addAll(List.of(PlutusData.bytes(new byte[28]), PlutusData.bytes(new byte[28]),
                    PlutusData.bytes(new byte[28]), PlutusData.bytes(p), PlutusData.bytes(p), PlutusData.bytes(p),
                    PlutusData.bytes(p), PlutusData.integer(16), PlutusData.integer(8), PlutusData.integer(FLOOR),
                    PlutusData.integer(EXIT_DELAY_FLOOR), PlutusData.integer(EXIT_DELAY_CEILING),
                    PlutusData.integer(MAX_PAUSE)));
            Program vault = gateway("AssetVaultValidator", params.toArray(PlutusData[]::new));
            System.out.println("vault, 32-byte asset name, 32-byte anchor name, 64-byte application id, key prefixes of "
                    + prefix + " bytes: " + scriptBytes(vault) + " bytes");
            if (publish && prefix == 64) {
                PlutusV3Script script = JulcScriptAdapter.fromProgram(vault);
                long lovelace = (scriptBytes(vault) + 400L) * 4_310L + 1_000_000L;
                Tx tx = new Tx().payToAddress(walletAddress("refstore"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                        script).from(walletAddress("hub"));
                submit("ref-vault-longest-params", builder().compose(tx).mergeOutputs(false)
                        .withSigner(SignerProviders.signerFrom(secret("hub"))));
            }
        }
    }

    // ------------------------------------------------------------------ node settings

    static void nodeArgs(String node) throws IOException {
        List<String> args = standaloneArgs(node);
        if (composite()) args = compositeArgs(args);
        args.forEach(System.out::println);
    }

    static final String LEDGER_ARG = "-Dyano.app-chain.machines.asset-payments.";

    /**
     * ADR-066 D8: a composite deployment's node settings. The ledger's {@code machines.asset-payments.*} settings are
     * not node settings there: they are the payments component's committed configuration inside the compiled binding
     * IR ({@code composite-doc}, then {@code yano.sh appchain bindings compile} into {@code $GW_DIR/composite.ir}).
     * Observers and the executor stay chain-level settings, which the composite forwards to the component; the
     * executor names the component. Without an open vault no component owns {@code ~l1/shardboot}, so that observer
     * is left out.
     */
    static List<String> compositeArgs(List<String> standalone) throws IOException {
        Path ir = dir.resolve("composite.ir");
        if (!Files.exists(ir)) {
            throw new IllegalStateException(ir + " is missing: run composite-doc and compile it"
                    + " (DEVKIT_COMPOSITE_DEMO.md)");
        }
        List<String> args = new ArrayList<>();
        args.add("-Dyano.app-chain.state-machine=declarative-composite");
        args.add("-Dyano.app-chain.machines.composite.binding-ir=" + Files.readString(ir).trim());
        for (String arg : standalone) {
            if (arg.startsWith("-Dyano.app-chain.state-machine=") || arg.startsWith(LEDGER_ARG)) continue;
            if (!openVault() && arg.startsWith("-Dyano.app-chain.observers.shardboot.")) continue;
            args.add(arg);
        }
        args.add("-Dyano.app-chain.effects.executors.asset-settlement.component-id=" + need("component-id"));
        return args;
    }

    /**
     * {@code composite-doc <yaml> <context.json>}: the composite document of a composite deployment (the payments
     * component with the ledger's settings as its committed configuration, its owned topics, and the KYC-tier rule;
     * a {@code kv-registry} test registry; an {@code ordered-log} of deposit marks; a source binding from
     * {@code transfer.accepted} to a registry write and an after-commit binding on {@code deposit.recorded}), and the
     * explicit context the compiler checks it against.
     */
    static void compositeDoc(Path yaml, Path context) throws Exception {
        String id = need("component-id");
        Map<String, String> ledger = new TreeMap<>();
        Map<String, String> chainLevel = new TreeMap<>();
        for (String arg : standaloneArgs("a")) {
            String setting = arg.substring("-Dyano.app-chain.".length());
            String key = setting.substring(0, setting.indexOf('='));
            String value = setting.substring(setting.indexOf('=') + 1);
            if (key.startsWith("machines.asset-payments.")) ledger.put(key, value);
            else if (key.startsWith("observers.") && !(key.startsWith("observers.shardboot.") && !openVault())
                    || key.startsWith("effects.executors.")) chainLevel.put(key, value);
        }
        chainLevel.put("effects.executors.asset-settlement.component-id", id);
        // The ledger's own projection of its settings into the component configuration (package-private).
        var method = Class.forName("org.yanoproject.x.assetpayments.ledger.AssetPaymentsSettings")
                .getDeclaredMethod("componentConfigurationOf", Map.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> configuration = (Map<String, Object>) method.invoke(null, ledger);
        StringBuilder config = new StringBuilder();
        for (Map.Entry<String, Object> entry : new TreeMap<>(configuration).entrySet()) {
            Object value = entry.getValue();
            String yamlValue = value instanceof byte[] bytes ? "{bytesHex: \"" + HEX.formatHex(bytes) + "\"}"
                    : value instanceof Long number ? number.toString() : JSON.writeValueAsString(value.toString());
            config.append("        ").append(entry.getKey()).append(": ").append(yamlValue).append('\n');
        }
        String owned = "[~l1/deposits, ~l1/payouts, ~l1/exitmode, ~l1/forced, ~governance/asset-payments,"
                + " asset-payments.issuer, asset-payments.kyc]";
        String document = """
                # ADR-066 M3 composite drill (generated by GatewayDevnet composite-doc; QA only).
                composite:
                  components:
                    - id: %1$s
                      machine: asset-payments
                      topic: %1$s.command.v1
                      maxEffectsPerBlock: 4
                      ownedTopics: %2$s
                      admission:
                        - rule: kyc-tier
                      config:
                %3$s    - {id: registry, machine: kv-registry, topic: registry.v1}
                    - {id: marks, machine: ordered-log, topic: marks.v1}
                  rules:
                    # D8's KYC-tier rule over a test registry: a transfer needs the sender's holder record, and may move
                    # at most 10 base units (10 USDM micro-units x 1,000,000) per byte of that record's value.
                    - id: kyc-tier
                      deny: TIER_LIMIT_EXCEEDED
                      reads:
                        holder: {component: registry, key: {fact: account}}
                      require:
                        - expr: 'facts.action != "TRANSFER" || (reads.holder.present
                                 && facts.amount <= reads.holder.valueLength * 10000000)'
                  bindings:
                    # A source binding: each accepted transfer writes its recipient under the intent id.
                    - id: transfer-record
                      from: {component: %1$s, event: asset-payments.transfer.accepted.v1}
                      to:
                        component: registry
                        command: put
                        map:
                          key: {field: intentId}
                          value: {field: to}
                    # An after-commit binding: each recorded deposit appends its id, once, after the deposit commits.
                    - id: deposit-mark
                      from: {component: %1$s, event: asset-payments.deposit.recorded.v1}
                      to: {component: marks, command: append, rawBody: depositId}
                """.formatted(id, owned, config);
        Files.writeString(yaml, document);
        ObjectNode ctx = JSON.createObjectNode();
        ctx.put("chainId", need("chain-id"));
        ObjectNode settings = ctx.putObject("settings");
        settings.put("state.commitment-profile", COMMITMENT_PROFILE);
        settings.put("state.format-fingerprint", FPRINT);
        settings.put("state.genesis-id", GENID);
        chainLevel.forEach(settings::put);
        ObjectNode consensus = ctx.putObject("consensusProfile");
        consensus.put("schemaVersion", 2);
        consensus.put("maxMessageBytes", 65536);
        consensus.put("maxBlockMessages", 100);
        consensus.put("maxBlockBytes", 1048576);
        consensus.put("l1StabilityDepth", Integer.parseInt(need("stability-depth")));
        consensus.put("epochStabilityDepth", Integer.parseInt(need("stability-depth")));
        consensus.put("blockMaxForwardSkewMs", 5000);
        consensus.put("enforceSenderSeq", false);
        consensus.put("effectsEnabled", true);
        consensus.put("effectsMaxPerBlock", 256);
        consensus.put("effectsMaxPayloadBytes", 16384);
        consensus.put("effectsMaxExpiryBlocks", 100000);
        consensus.put("effectsResultWindowBlocks", 100000);
        consensus.put("effectsDefaultGate", "APP_FINAL");
        consensus.put("effectsOutcomeCommitment", "PER_EFFECT");
        consensus.put("effectsStrictReservedPrefix", true);
        consensus.putArray("effectResultSigners");
        ObjectNode membership = ctx.putObject("membership");
        membership.put("fromHeight", 0);
        ArrayNode members = membership.putArray("members");
        for (String m : List.of("memberA", "memberB", "memberC")) members.add(HEX.formatHex(pub(m)));
        membership.put("threshold", 2);
        Files.writeString(context, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(ctx));
        System.out.println("{\"document\":" + JSON.writeValueAsString(yaml.toString()) + ",\"context\":"
                + JSON.writeValueAsString(context.toString()) + ",\"componentId\":\"" + id + "\",\"configEntries\":"
                + configuration.size() + "}");
    }

    /**
     * {@code sign-tx <wallet> <unsignedTxCborHex>}: the transaction with one witness of the wallet's key over its body
     * hash, printed as {@code {txId, signedTxCborHex}}; nothing is submitted (for an unsigned transaction an exit-app
     * builder returned, which a CIP-30 wallet would sign).
     */
    static void signTx(String wallet, byte[] cbor) throws Exception {
        Transaction tx = Transaction.deserialize(cbor);
        String txId = TransactionUtil.getTxHash(cbor);
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(HEX.parseHex(txId), seed(wallet));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub(wallet), signature)));
        System.out.println("{\"txId\":\"" + txId + "\",\"signedTxCborHex\":\"" + HEX.formatHex(tx.serialize())
                + "\"}");
    }

    static List<String> standaloneArgs(String node) {
        List<String> args = new ArrayList<>();
        String m = "-Dyano.app-chain.machines.asset-payments.";
        args.add("-Dyano.app-chain.state-machine=asset-payments");
        args.add(m + "domain.address-network-id=" + NETWORK_ID);
        args.add(m + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(m + "domain.genesis-id=" + chainGenesis());
        args.add(m + "deposit-observer-id=deposits");
        args.add(m + "payout-observer-id=payouts");
        args.add(m + "exit-delay-ms=" + EXIT_DELAY_FLOOR);
        args.add(m + "min-stability-depth=" + need("stability-depth"));
        args.add(m + "settlement.min-queued-vault-lovelace=1000000");
        String chain = need("chain-id");
        for (String observer : List.of("deposits", "payouts", "shardboot")) {
            String o = "-Dyano.app-chain.observers." + observer + ".";
            args.add(o + "type=" + switch (observer) {
                case "deposits" -> "asset-vault-deposit-v1";
                case "payouts" -> "asset-vault-payout-v1";
                default -> "asset-shard-bootstrap-v1";
            });
            args.add(o + "domain.address-network-id=" + NETWORK_ID);
            args.add(o + "domain.network-magic=" + NETWORK_MAGIC);
            args.add(o + "domain.chain-id=" + chain);
            args.add(o + "domain.genesis-id=" + chainGenesis());
            args.add(o + "min-stability-depth=" + need("stability-depth"));
            if (!observer.equals("deposits")) args.add(o + "shard-backend=" + need("shard-backend"));
        }
        String x = "-Dyano.app-chain.effects.executors.asset-settlement.";
        for (int v = 0; v < 2; v++) {
            String p = "vault." + v + ".";
            String key = "vaults." + v + ".";
            args.add(m + key + "asset=" + need(p + "asset"));
            args.add(m + key + "script-hash=" + need(p + "script-hash"));
            args.add(m + key + "address=" + need(p + "address"));
            args.add(m + key + "ticker=" + (v == 0 ? "ADA" : "USDM"));
            args.add(m + key + "decimals=6");
            for (String observer : List.of("deposits", "payouts", "shardboot")) {
                String o = "-Dyano.app-chain.observers." + observer + "." + key;
                args.add(o + "asset=" + need(p + "asset"));
                args.add(o + "script-hash=" + need(p + "script-hash"));
                args.add(o + "address=" + need(p + "address"));
                if (!observer.equals("deposits")) {
                    args.add(o + "shard-policy-id=" + need(p + "shard-policy-id"));
                    args.add(o + "shard-script-hash=" + need(p + "shard-script-hash"));
                    args.add(o + "shard-address=" + need(p + "shard-address"));
                    args.add(o + "shard-seed=" + need(p + "shard-seed"));
                }
            }
            args.add(x + key + "asset=" + need(p + "asset"));
            args.add(x + key + "script-hash=" + need(p + "script-hash"));
            args.add(x + key + "address=" + need(p + "address"));
            args.add(x + key + "shard-policy-id=" + need(p + "shard-policy-id"));
            args.add(x + key + "shard-script-hash=" + need(p + "shard-script-hash"));
            args.add(x + key + "shard-address=" + need(p + "shard-address"));
            args.add(x + key + "shard-seed=" + need(p + "shard-seed"));
            args.add(x + key + "script-ref=" + need("ref.vault." + v));
            args.add(x + key + "shard-script-ref=" + need("ref.shard." + v));
        }
        args.add(x + "domain.address-network-id=" + NETWORK_ID);
        args.add(x + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(x + "domain.chain-id=" + chain);
        args.add(x + "domain.genesis-id=" + chainGenesis());
        args.add(x + "shard-backend=" + need("shard-backend"));
        args.add(x + "anchor.thread-policy-id=" + need("anchor.policy-id"));
        args.add(x + "anchor.thread-asset-name=" + need("anchor.asset-name"));
        args.add(x + "anchor.script-hash=" + need("anchor.script-hash"));
        args.add(x + "anchor.genesis-id=" + chainGenesis());
        args.add(x + "anchor.application-id=" + anchorApplication());
        args.add(x + "anchor.commitment-profile=" + COMMITMENT_PROFILE);
        args.add(x + "anchor.format-fingerprint=" + FPRINT);
        args.add(x + "exit-mode.policy-id=" + need("exit.policy-id"));
        args.add(x + "exit-mode.script-hash=" + need("exit.script-hash"));
        args.add(x + "continuation-floor=" + FLOOR);
        args.add(x + "slot.zero-time-ms=" + need("genesis-time-ms"));
        args.add(x + "slot.zero-slot=0");
        args.add(x + "slot.length-ms=" + slotLengthMs());
        if (state.getProperty("validity-window-slots") != null) {
            args.add(x + "validity-window-slots=" + state.getProperty("validity-window-slots"));
        }
        args.add(x + "stability-window-ms=60000");
        args.add(x + "inclusion-timeout-ms=180000");
        args.add(x + "round-timeout-ms=20000");
        args.add(x + "pending-ttl-file=" + dir.resolve("node-" + node + "-pending-ttl"));
        // ADR-059 D8g (FW1): the executor derives the inbox and the exit-mode thread from these at startup.
        args.add(x + "forced-inbox.policy-id=" + need("inbox.policy-id"));
        args.add(x + "heartbeat-timeout-ms=" + HEARTBEAT);
        args.add(x + "forced-deadline-ms=" + FORCED_DEADLINE);
        args.add(x + "max-mint-window-ms=" + MINT_WINDOW);
        args.add(x + "max-pause-ms=" + MAX_PAUSE);
        escapeHatchArgs(args, m);
        if (openVault()) openVaultArgs(args, m, x);
        if (cip113Vault()) {
            cip113Args(args, m, x);
            // The member doctor's listing check runs with each reconciliation pass (ADR-066 D1).
            args.add(x + "reconciliation.interval-ms=60000");
        }
        switch (node) {
            case "c" -> {
                args.add(x + "owner=true");
                args.add(x + "fee-wallet.key-file=" + keyFile("ownerfee"));
                args.add(x + "accept.interval-ms=15000");
                args.add(x + "max-supplement-per-payout=1000000");
                args.add(x + "exit-relayer.enabled=" + System.getenv().getOrDefault("GW_OWNER_RELAYS", "false"));
            }
            case "b" -> {
                args.add(x + "owner=false");
                args.add(x + "exit-relayer.enabled=" + System.getenv().getOrDefault("GW_B_RELAYS", "true"));
                args.add(x + "exit-relayer.interval-ms=" + System.getenv().getOrDefault("GW_RELAY_INTERVAL_MS", "20000"));
                args.add(x + "exit-relayer.fee-wallet.key-file=" + keyFile("relayfee"));
                args.add(x + "accept.interval-ms=15000");
            }
            default -> args.add(x + "owner=false");
        }
        dataAvailabilityArgs(args, m, node);
        return args;
    }

    /**
     * ADR-059 D8g §7 (r28): the chain's data-availability genesis settings and, in {@code published} mode, this
     * node's publication settings, from the environment (all optional; nothing is added when they are unset):
     * <ul>
     *   <li>{@code GW_DA_MODE} {@code published|member-retention|none} and {@code GW_DA_K} (the checkpoint
     *       interval, at least 1000): ledger settings, identical on every member (in a composite they become the
     *       payments component's configuration);</li>
     *   <li>{@code GW_PUB_STORES} (or {@code GW_PUB_STORES_<NODE>} for one node): comma-separated targets
     *       {@code alias=file:<dir>}, {@code alias=file-url:<readBaseUrl>} (a read-only file target read over HTTP),
     *       {@code alias=s3:<endpoint>|<bucket>|<readBaseUrl>} (path-style; credentials through
     *       {@code ;access-key-file=…;secret-key-file=…}) or {@code alias=ipfs:<apiUrl>|<gatewayUrl>}, each optionally
     *       followed by {@code ;<field>=<value>} target fields ({@code target-id}, {@code independent}); and
     *       {@code anchor.publication.enabled=true}
     *       with them;</li>
     *   <li>{@code GW_PUB_MIN_RETRIEVABLE} (default 2) and {@code GW_PUB_NODES} (the nodes that enable publication,
     *       default {@code abc}).</li>
     * </ul>
     */
    static void dataAvailabilityArgs(List<String> args, String m, String node) {
        Map<String, String> env = System.getenv();
        if (env.containsKey("GW_DA_MODE")) args.add(m + "data-availability.mode=" + env.get("GW_DA_MODE"));
        if (env.containsKey("GW_DA_K")) {
            args.add(m + "data-availability.checkpoint-interval-blocks=" + env.get("GW_DA_K"));
        }
        String stores = env.getOrDefault("GW_PUB_STORES_" + node.toUpperCase(), env.getOrDefault("GW_PUB_STORES",
                ""));
        if (stores.isBlank() || !env.getOrDefault("GW_PUB_NODES", "abc").contains(node)) return;
        String s = "-Dyano.app-chain.state-publication-stores.";
        List<String> aliases = new ArrayList<>();
        for (String target : stores.split(",")) {
            int eq = target.indexOf('=');
            if (eq < 1) throw new IllegalArgumentException("GW_PUB_STORES: alias=file:<dir> or alias=ipfs:<api>|<gw>");
            String alias = target.substring(0, eq).trim();
            String[] parts = target.substring(eq + 1).trim().split(";");
            String spec = parts[0];
            String type;
            if (spec.startsWith("file:")) {
                type = "file";
                args.add(s + "file.targets." + alias + ".directory=" + spec.substring("file:".length()));
            } else if (spec.startsWith("file-url:")) {
                type = "file";
                args.add(s + "file.targets." + alias + ".read-base-url=" + spec.substring("file-url:".length()));
            } else if (spec.startsWith("s3:")) {
                type = "s3";
                String[] parts3 = spec.substring("s3:".length()).split("\\|");
                args.add(s + "s3.targets." + alias + ".endpoint=" + parts3[0]);
                args.add(s + "s3.targets." + alias + ".bucket=" + parts3[1]);
                args.add(s + "s3.targets." + alias + ".read-base-url=" + parts3[2]);
            } else if (spec.startsWith("ipfs:")) {
                type = "ipfs";
                String[] urls = spec.substring("ipfs:".length()).split("\\|");
                args.add(s + "ipfs.targets." + alias + ".api-url=" + urls[0]);
                args.add(s + "ipfs.targets." + alias + ".gateway-url=" + urls[1]);
            } else {
                throw new IllegalArgumentException("GW_PUB_STORES: unknown store " + spec);
            }
            for (int i = 1; i < parts.length; i++) {
                args.add(s + type + ".targets." + alias + "." + parts[i].trim());
            }
            aliases.add(alias);
        }
        String a = "-Dyano.app-chain.anchor.publication.";
        args.add(a + "enabled=true");
        args.add(a + "stores=" + String.join(",", aliases));
        args.add(a + "min-retrievable=" + env.getOrDefault("GW_PUB_MIN_RETRIEVABLE", "2"));
    }

    /**
     * ADR-059 D8g (R1): every deployment boots the exit-mode thread and the forced inbox (boot-exit), so every chain
     * reads them: the exit-mode observer that freezes the ledger, and the forced-withdrawal observer whose requests the
     * ledger records (FW2 requires forced.* with an exit-mode observer).
     */
    static void escapeHatchArgs(List<String> args, String m) {
        String depth = need("stability-depth");
        // Gateway readiness gates: every chain reads the anchor (the chain's pinned anchor, C2), the shard bootstraps
        // and the exit-mode thread's placement before it credits a deposit.
        args.add(m + "shard-bootstrap-observer-id=shardboot");
        args.add(m + "anchor-observer-id=anchor");
        Map<String, String> anchor = new LinkedHashMap<>();
        anchor.put("thread-policy-id", need("anchor.policy-id"));
        anchor.put("thread-asset-name", need("anchor.asset-name"));
        anchor.put("script-hash", need("anchor.script-hash"));
        anchor.put("genesis-id", chainGenesis());
        anchor.put("application-id", anchorApplication());
        anchor.put("commitment-profile", COMMITMENT_PROFILE);
        anchor.put("format-fingerprint", FPRINT);
        String a = "-Dyano.app-chain.observers.anchor.";
        args.add(a + "type=asset-anchor-v1");
        anchor.forEach((key, value) -> args.add(a + "anchor." + key + "=" + value));
        args.add(a + "min-stability-depth=" + depth);
        anchor.forEach((key, value) -> args.add("-Dyano.app-chain.anchor-profile.pinned." + key + "=" + value));
        args.add(m + "exit-mode-observer-id=exitmode");
        String e = "-Dyano.app-chain.observers.exitmode.";
        args.add(e + "type=asset-exit-mode-v1");
        args.add(e + "exit-mode.policy-id=" + need("exit.policy-id"));
        args.add(e + "exit-mode.script-hash=" + need("exit.script-hash"));
        args.add(e + "min-stability-depth=" + depth);
        args.add(m + "forced.observer-id=forced");
        args.add(m + "forced.deadline-ms=" + FORCED_DEADLINE);
        args.add(m + "forced.heartbeat-timeout-ms=" + HEARTBEAT);
        String f = "-Dyano.app-chain.observers.forced.";
        args.add(f + "type=asset-forced-withdrawal-v1");
        args.add(f + "domain.address-network-id=" + NETWORK_ID);
        args.add(f + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(f + "domain.chain-id=" + need("chain-id"));
        args.add(f + "domain.genesis-id=" + chainGenesis());
        args.add(f + "forced-inbox.policy-id=" + need("inbox.policy-id"));
        args.add(f + "min-stability-depth=" + depth);
    }

    /**
     * ADR-065: the open vault's genesis block, its pins in the deposit, payout and shard-bootstrap observers (D5), and
     * the executor's open vault (C3). The anchor, shard-bootstrap and exit-mode observers are every chain's
     * ({@link #escapeHatchArgs}).
     */
    static void openVaultArgs(List<String> args, String m, String x) {
        String depth = need("stability-depth");
        Map<String, String> open = new LinkedHashMap<>();
        open.put("script-hash", need("open.script-hash"));
        open.put("address", need("open.address"));
        open.put("shard-policy", need("open.shard-policy-id"));
        open.put("shard-address", need("open.shard-address"));
        open.put("backend", need("open.backend"));
        for (String observer : List.of("deposits", "payouts", "shardboot")) {
            open.forEach((key, value) -> args.add("-Dyano.app-chain.observers." + observer + ".open-vault." + key + "="
                    + value));
            args.add("-Dyano.app-chain.observers." + observer + ".open-vault.shard-seed=" + need("open.shard-seed"));
        }
        open.forEach((key, value) -> args.add(m + "open-vault." + key + "=" + value));
        args.add(m + "open-vault.continuation-floor=" + need("open.continuation-floor"));
        open.forEach((key, value) -> args.add(x + "open-vault." + key + "=" + value));
        args.add(x + "open-vault.shard-seed=" + need("open.shard-seed"));
        args.add(x + "open-vault.exit-delegate-hash=" + need("open.exit-delegate-hash"));
        args.add(x + "open-vault.continuation-floor=" + need("open.continuation-floor"));
        args.add(x + "open-vault.script-ref=" + need("ref.open.vault"));
        args.add(x + "open-vault.shard-script-ref=" + need("ref.open.shard"));
        args.add(x + "open-vault.exit-delegate-script-ref=" + need("ref.open.delegate"));
    }

    static long slotLengthMs() {
        return Long.parseLong(state.getProperty("slot-length-ms", "200"));
    }

    static String keyFile(String wallet) {
        try {
            Path file = dir.resolve(wallet + ".seed");
            Files.writeString(file, HEX.formatHex(seed(wallet)));
            return file.toString();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ------------------------------------------------------------------ token, reference scripts, bootstraps

    static void mintToken(long quantity) throws Exception {
        ScriptPubkey policy = new ScriptPubkey(HEX.formatHex(keyHash("issuer")));
        Asset asset = Asset.builder().name("0x" + HEX.formatHex(ascii(TOKEN_NAME))).value(BigInteger.valueOf(quantity))
                .build();
        Tx tx = new Tx().mintAssets(policy, asset, walletAddress("issuer")).from(walletAddress("issuer"));
        submit("mint-token", builder().compose(tx).withSigner(SignerProviders.signerFrom(secret("issuer"))));
    }

    static String tokenUnit() {
        return need("token.policy") + HEX.formatHex(ascii(TOKEN_NAME));
    }

    static void sendToken(long quantity, String[] users) throws Exception {
        Tx tx = new Tx().from(walletAddress("issuer"));
        for (String user : users) {
            tx.payToAddress(address(user), List.of(Amount.ada(3), Amount.asset(tokenUnit(),
                    BigInteger.valueOf(quantity))));
        }
        submit("send-token-" + (users[0].startsWith("addr") ? "address" : users[0]), builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("issuer"))));
    }

    /** Each vault's and shard's reference script in its own transaction; records its size (16,384-byte limit). */
    static void publishRefs() throws Exception {
        for (int v = 0; v < 2; v++) {
            for (String kind : List.of("vault", "shard")) {
                Program program = kind.equals("vault") ? vaultProgram(v) : shardProgram(v);
                PlutusV3Script script = JulcScriptAdapter.fromProgram(program);
                int bytes = HEX.parseHex(script.getCborHex()).length;
                long lovelace = (bytes + 400L) * 4_310L + 1_000_000L;
                // Paid by the hub to a wallet that never spends, so no later coin selection consumes a reference
                // script (and pays the Conway reference-script fee for it).
                Tx tx = new Tx().payToAddress(walletAddress("refstore"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                        script).from(walletAddress("hub"));
                String key = "ref-" + kind + "-" + v;
                String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                        .withSigner(SignerProviders.signerFrom(secret("hub"))));
                state.setProperty("ref." + kind + "." + v, hash + "#0");
                state.setProperty("ref." + kind + "." + v + ".script-bytes", Integer.toString(bytes));
            }
        }
    }

    static void bootShards(int v) throws Exception {
        String seed = need("seed.shardseed" + v);
        String[] parts = seed.split("#");
        Program program = shardScript(seed, need("shard-backend"), false);
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("vault." + v + ".shard-policy-id"))) throw new IllegalStateException("policy drift");
        String vaultHash = need("vault." + v + ".script-hash");
        List<Asset> tokens = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            tokens.add(Asset.builder().name("0x" + shardTokenHex(i, vaultHash)).value(BigInteger.ONE).build());
        }
        String wallet = "shardseed" + v;
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, tokens, BigIntPlutusData.of(0));
        for (int i = 0; i < 16; i++) {
            tx.payToContract(need("vault." + v + ".shard-address"), List.of(Amount.ada(2),
                    Amount.asset(policyId + shardTokenHex(i, vaultHash), 1)),
                    GatewayPlutus.shardDatum(i, new byte[32]));
        }
        tx.withChangeAddress(walletAddress(wallet), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("boot-shards-" + v, builder().compose(tx).feePayer(walletAddress(wallet))
                .collateralPayer(walletAddress(wallet)).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(wallet))));
    }

    static void bootExit() throws Exception {
        String seed = need("seed.exitseed");
        String[] parts = seed.split("#");
        Program program = gateway("ExitModeThreadPolicy", seedTx(seed), seedIndex(seed));
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("exit.policy-id"))) throw new IllegalStateException("policy drift");
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, List.of(Asset.builder().name("0x" + need("exit.script-hash"))
                        .value(BigInteger.ONE).build()), ConstrPlutusData.of(0))
                .payToContract(need("exit.address"), List.of(Amount.ada(2),
                        Amount.asset(policyId + need("exit.script-hash"), 1)), GatewayPlutus.normalMode());
        tx.withChangeAddress(walletAddress("exitseed"), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("boot-exit", builder().compose(tx).feePayer(walletAddress("exitseed"))
                .collateralPayer(walletAddress("exitseed")).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("exitseed"))));
    }

    static void floorTopUp(int v, long lovelace, int count) throws Exception {
        Tx tx = new Tx();
        for (int i = 0; i < count; i++) {
            tx.payToContract(need("vault." + v + ".address"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                    ConstrPlutusData.of(2));
        }
        tx.from(walletAddress("floor"));
        submit("floor-" + v + "-" + System.currentTimeMillis(), builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("floor"))));
    }

    /**
     * {@code deposit-many <user> <vault> <count> <quantity> [lovelace]}: {@code count} deposits of the user, each its
     * own output (ADR-059 V5 A9: several deposits in one transaction), so a vault's custody can be made of many small
     * accepted outputs (M4a drill 10).
     */
    static void depositMany(String user, int v, int count, BigInteger quantity, long lovelace) throws Exception {
        DepositDatumV1 datum = new DepositDatumV1(accountId(user), rawAddress(user), keyHash(user));
        com.bloxbean.cardano.client.plutus.spec.PlutusData plutus =
                com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum.encode());
        List<Amount> amounts = v == 0 ? List.of(Amount.lovelace(quantity))
                : List.of(Amount.lovelace(BigInteger.valueOf(lovelace)), Amount.asset(tokenUnit(), quantity));
        Tx tx = new Tx();
        for (int i = 0; i < count; i++) tx.payToContract(need("vault." + v + ".address"), amounts, plutus);
        tx.from(walletAddress(user));
        String hash = submit("deposits-" + user + "-" + v + "-" + System.currentTimeMillis(), builder().compose(tx)
                .mergeOutputs(false).withSigner(SignerProviders.signerFrom(secret(user))));
        System.out.println("{\"tx\":\"" + hash + "\",\"deposits\":" + count + "}");
    }

    /**
     * {@code pay-many <fromWallet> <toWallet> <count> <ada>}: {@code count} separate outputs in one L1 transaction, so
     * a node's fee wallet holds many small outputs that every member's L1 view sees (a devnet faucet's direct credit is
     * local to the faucet node).
     */
    static void payMany(String from, String to, int count, long ada) throws Exception {
        Tx tx = new Tx();
        for (int i = 0; i < count; i++) tx.payToAddress(walletAddress(to), Amount.ada(ada));
        tx.from(walletAddress(from));
        submit("pay-many-" + to + "-" + System.currentTimeMillis(), builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(from))));
    }

    /**
     * {@code gov-domain pause|resume <appBase>...}: a threshold domain {@code PAUSE} or {@code RESUME}
     * (PaymentsGovernanceV1), proposed and approved by each named member node (ADR-059 D8a; M4a drill 6).
     */
    static void govDomain(String[] args) throws Exception {
        JsonNode status = JSON.readTree(get(plugin() + "payments-governance"));
        long sequence = status.path("sequence").asLong();
        PaymentsGovernanceV1.Action action = switch (args[0]) {
            case "pause" -> new PaymentsGovernanceV1.Pause();
            case "resume" -> new PaymentsGovernanceV1.Resume();
            default -> throw new IllegalArgumentException("pause or resume");
        };
        byte[] command = new PaymentsGovernanceV1.Command(sequence, action).encode();
        for (int i = 1; i < args.length; i++) {
            String base = args[i].endsWith("/") ? args[i] : args[i] + "/";
            String url = base.replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/"
                    + need("chain-id") + "/") + "payments-governance/commands";
            System.out.println(post(url, command, "application/octet-stream"));
        }
    }

    static void deposit(String user, int v, BigInteger quantity, long lovelace) throws Exception {
        DepositDatumV1 datum = new DepositDatumV1(accountId(user), rawAddress(user), keyHash(user));
        com.bloxbean.cardano.client.plutus.spec.PlutusData plutus =
                com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum.encode());
        List<Amount> amounts = v == 0 ? List.of(Amount.lovelace(quantity))
                : List.of(Amount.lovelace(BigInteger.valueOf(lovelace)), Amount.asset(tokenUnit(), quantity));
        Tx tx = new Tx().payToContract(need("vault." + v + ".address"), amounts, plutus).from(walletAddress(user));
        String key = "deposit-" + user + "-" + v + "-" + System.currentTimeMillis();
        String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(user))));
        Hash32 depositId = GatewayIds.depositId(vaultId(v), Hash32.ofHex(hash), 0);
        System.out.println("{\"tx\":\"" + hash + "\",\"index\":0,\"depositId\":\"" + depositId.hex() + "\"}");
    }

    // ------------------------------------------------------------------ wallet intents (D13)

    static IntentEnvelopeV1.Domain intentDomain() {
        return new IntentEnvelopeV1.Domain(NETWORK_MAGIC, NETWORK_ID, need("chain-id"), Hash32.ofHex(chainGenesis()),
                APPLICATION);
    }

    /** CIP-30 {@code signData} with the user's enterprise address in the protected header. */
    static byte[][] signData(String user, byte[] payload) {
        return signData(seed(user), pub(user), rawAddress(user), payload);
    }

    /** CIP-30 {@code signData} by any key: {@code seed}, its public key and its enterprise address. */
    static byte[][] signData(byte[] seed, byte[] pub, byte[] address, byte[] payload) {
        byte[] protectedHeader = cat(new byte[] {(byte) 0xa2, 0x01, 0x27, 0x67}, ascii("address"),
                bstrHead(address.length), address);
        byte[] sigStructure = cat(new byte[] {(byte) 0x84, 0x6a}, ascii("Signature1"), bstrHead(protectedHeader.length),
                protectedHeader, new byte[] {0x40}, bstrHead(payload.length), payload);
        byte[] signature = WalletEd25519.sign(sigStructure, seed);
        byte[] sign1 = cat(new byte[] {(byte) 0x84}, bstrHead(protectedHeader.length), protectedHeader,
                new byte[] {(byte) 0xa0}, bstrHead(payload.length), payload, bstrHead(64), signature);
        byte[] key = cat(new byte[] {(byte) 0xa4, 0x01, 0x01, 0x03, 0x27, 0x20, 0x06, 0x21, 0x58, 0x20}, pub);
        return new byte[][] {sign1, key};
    }

    /**
     * Where intents go: the standalone ledger's intent topic, or the payments component's ingress topic on a composite
     * chain (the compiler's default {@code <componentId>.command.v1}, which composite-doc writes), so that the
     * kernel and the component's admission rules see them (ADR-066 D8).
     */
    static String intentTopic() {
        return composite() ? need("component-id") + ".command.v1" : AssetPaymentsContract.INTENT_TOPIC;
    }

    static ObjectNode submitIntent(String user, String action, byte[] body) throws Exception {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        IntentEnvelopeV1 envelope = new IntentEnvelopeV1(intentDomain(), action, accountId(user),
                new IntentEnvelopeV1.Owner(), nonce, System.currentTimeMillis() + 300_000, body);
        byte[][] cose = signData(user, envelope.encode());
        byte[] message = new PaymentsMessageV1.Owner(cose[0], cose[1]).encode();
        Hash32 intentId = GatewayIds.intentId(envelope.encode());
        ObjectNode request = JSON.createObjectNode();
        request.put("topic", intentTopic());
        request.put("bodyHex", HEX.formatHex(message));
        String response = post(app() + "messages", JSON.writeValueAsBytes(request), "application/json");
        ObjectNode out = JSON.createObjectNode();
        out.put("intentId", intentId.hex());
        out.put("submittedAtMs", System.currentTimeMillis());
        out.set("response", JSON.readTree(response));
        return out;
    }

    static void withdraw(String[] args) throws Exception {
        String user = args[0];
        int v = Integer.parseInt(args[1]);
        String recipientWallet = args.length > 4 ? args[4] : user;
        boolean base = args.length > 5 && args[5].equals("base");
        boolean smart = args.length > 5 && args[5].equals("smart");
        byte[] recipient = smart ? smartWallet(recipientWallet)
                : base ? new Address(baseAddress(recipientWallet)).getBytes() : rawAddress(recipientWallet);
        byte[] body = new PaymentsBodies.RequestWithdrawal(vaultId(v), recipient, new BigInteger(args[2]),
                new BigInteger(args[3])).encode();
        System.out.println(submitIntent(user, AssetPaymentsContract.REQUEST_WITHDRAWAL, body).toString());
    }

    /** {@code withdraw-many <vault> <amount> <vaultLovelace> <count> <user>...}: round-robin over the users. */
    static void withdrawMany(String[] args) throws Exception {
        int v = Integer.parseInt(args[0]);
        int count = Integer.parseInt(args[3]);
        String[] users = Arrays.copyOfRange(args, 4, args.length);
        long start = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            String user = users[i % users.length];
            byte[] body = new PaymentsBodies.RequestWithdrawal(vaultId(v), rawAddress(user), new BigInteger(args[1]),
                    new BigInteger(args[2])).encode();
            System.out.println(submitIntent(user, AssetPaymentsContract.REQUEST_WITHDRAWAL, body).toString());
        }
        System.out.println("{\"submitted\":" + count + ",\"ms\":" + (System.currentTimeMillis() - start) + "}");
    }

    /**
     * {@code measure <firstSequence> <count> [timeoutS]}: polls the committed claims {@code firstSequence ..} once a
     * second until {@code count} of them are resolved, and reports each claim's latency from its reservation (the
     * reserving block's timestamp) to the first poll that saw it PAID, with p50, p95, max and the throughput.
     */
    static void measure(long first, int count, int timeoutS) throws Exception {
        Map<String, Long> paidSeen = new TreeMap<>();
        Map<String, ObjectNode> last = new TreeMap<>();
        long deadline = System.currentTimeMillis() + timeoutS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
            for (long i = first; i < Math.min(total, first + count); i++) {
                byte[] id = query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i));
                String key = Hash32.of(id).hex();
                if (paidSeen.containsKey(key)) continue;
                ObjectNode claim = claimJson(Hash32.of(id));
                claim.put("sequence", i);
                last.put(key, claim);
                if (!claim.path("status").asText().equals("RESERVED")) paidSeen.put(key, System.currentTimeMillis());
            }
            if (paidSeen.size() >= count) break;
            Thread.sleep(1000);
        }
        List<Long> latencies = new ArrayList<>();
        long firstReserved = Long.MAX_VALUE;
        long lastPaid = 0;
        Map<String, Integer> statuses = new TreeMap<>();
        Map<String, Integer> txs = new TreeMap<>();
        for (Map.Entry<String, Long> entry : paidSeen.entrySet()) {
            ObjectNode claim = last.get(entry.getKey());
            long reserved = claim.path("reservedAtMs").asLong();
            latencies.add(entry.getValue() - reserved);
            firstReserved = Math.min(firstReserved, reserved);
            lastPaid = Math.max(lastPaid, entry.getValue());
            statuses.merge(claim.path("status").asText(), 1, Integer::sum);
            txs.merge(claim.path("resolvedTx").asText("-"), 1, Integer::sum);
        }
        latencies.sort(null);
        ObjectNode out = JSON.createObjectNode();
        out.put("requested", count);
        out.put("resolved", latencies.size());
        out.set("statuses", JSON.valueToTree(statuses));
        out.put("payoutTransactions", txs.size());
        out.set("claimsPerTransaction", JSON.valueToTree(txs.values()));
        if (!latencies.isEmpty()) {
            out.put("p50Ms", latencies.get((int) Math.ceil(0.50 * latencies.size()) - 1));
            out.put("p95Ms", latencies.get((int) Math.ceil(0.95 * latencies.size()) - 1));
            out.put("maxMs", latencies.get(latencies.size() - 1));
            out.put("minMs", latencies.get(0));
            long span = lastPaid - firstReserved;
            out.put("spanMs", span);
            out.put("claimsPerMinute", span <= 0 ? 0 : 60_000.0 * latencies.size() / span);
        }
        System.out.println(out);
    }

    // ------------------------------------------------------------------ a third-party relayer (D9)

    /**
     * A permissionless relayer with no node and no member key: it builds proof {@code Exit}s of the vault's
     * {@code EXIT_ELIGIBLE} claims from public data only (L1 outputs, committed claims and state proofs over the node
     * REST API, the live anchor's datum) with the gateway's public builder, and pays fees from its own wallet
     * ({@code thirdparty}). Without {@code submit} it only reports what it would relay.
     */
    static void thirdPartyExit(int v, boolean submit) throws Exception {
        org.yanoproject.x.assets.cardano.support.settlement.VaultPins pins = vaultPins(v);
        byte[] genesis = HEX.parseHex(chainGenesis());
        org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput anchorOut = null;
        org.yanoproject.x.assets.contracts.AnchorObservationV1.Anchored anchored = null;
        for (var out : outputs(scriptAddress(need("anchor.script-hash")))) {
            if (!out.quantityOf(pins.anchorToken()).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(),
                    genesis, ascii(anchorApplication()), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
            if (datum.isPresent()) {
                anchorOut = out;
                anchored = datum.get();
            }
        }
        if (anchored == null) throw new IllegalStateException("no live anchor");
        long height = anchored.height();
        byte[] root = anchored.stateRoot().bytes();
        var proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(height, root,
                (h, key) -> restProof(h, key));
        var statusProof = proofs.inclusion(statusKey()).orElseThrow(() -> new IllegalStateException("no status"));
        var status = org.yanoproject.x.assets.contracts.DomainStatusV1.decode(statusProof.value());
        var exitMode = outputs(need("exit.address")).stream()
                .filter(out -> out.quantityOf(pins.exitModeToken()).equals(BigInteger.ONE)).findFirst().orElseThrow();
        List<org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.Candidate> candidates = new ArrayList<>();
        Map<Integer, List<Hash32>> paid = new TreeMap<>();
        long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
        for (long i = 0; i < total; i++) {
            Hash32 id = Hash32.of(query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i)));
            var view = SettlementQueries.decodeClaim(id, query(SettlementQueries.CLAIM, id.bytes())).orElseThrow();
            if (!view.leaf().vaultId().equals(pins.vaultId())) continue;
            var claimStatus = view.status().status();
            if (claimStatus == org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus.RESERVED) {
                candidates.add(new org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.Candidate(
                        view.leaf(), claimStatus));
            } else {
                paid.computeIfAbsent(id.bytes()[31] & 0x0f, ignored -> new ArrayList<>()).add(id);
            }
        }
        Map<Integer, org.yanoproject.x.assets.cardano.support.settlement.ShardMirror> mirrors = new TreeMap<>();
        Map<Integer, org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> shardInputs = new TreeMap<>();
        for (var out : outputs(need("vault." + v + ".shard-address"))) {
            for (int shard = 0; shard < 16; shard++) {
                if (!out.quantityOf(pins.shardToken(shard)).equals(BigInteger.ONE)) continue;
                var mirror = org.yanoproject.x.assets.cardano.support.settlement.ShardMirror.of(shard,
                        paid.getOrDefault(shard, List.of()));
                var live = out.inlineDatum().flatMap(org.yanoproject.x.assets.contracts.GatewayDatums::shardDatum);
                if (live.isPresent() && mirror.matches(live.get().nullifierRoot())) {
                    mirrors.put(shard, mirror);
                    shardInputs.put(shard, out);
                }
            }
        }
        long now = System.currentTimeMillis();
        long t0 = Long.parseLong(need("genesis-time-ms"));
        long slotMs = slotLengthMs();
        long slot = nowSlot();
        long validFrom = slot - 60;
        var batches = org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.plan(candidates, pins, exitMode,
                height, status, t0 + validFrom * slotMs, shard -> mirrors.getOrDefault(shard,
                        org.yanoproject.x.assets.cardano.support.settlement.ShardMirror.of(shard, List.of())));
        System.out.println("{\"anchorHeight\":" + height + ",\"reserved\":" + candidates.size() + ",\"eligibleBatches\":"
                + batches.size() + ",\"exitDelayMs\":" + status.exitDelayMs() + "}");
        if (!submit || batches.isEmpty()) return;
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        com.bloxbean.cardano.client.api.TransactionEvaluator evaluator = (cbor, utxos) ->
                backend.getTransactionService().evaluateTx(cbor);
        var refs = List.of(output(need("ref.vault." + v)), output(need("ref.shard." + v)));
        byte[] wallet = rawAddress("thirdparty");
        var funding = outputs(walletAddress("thirdparty")).stream().filter(out -> out.assets().isEmpty()
                && out.referenceScript().isEmpty()).sorted((a, b) -> b.lovelace().compareTo(a.lovelace())).limit(3)
                .toList();
        var custody = outputs(need("vault." + v + ".address")).stream()
                .filter(out -> org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder.accepted(out, pins))
                .toList();
        var batch = batches.getFirst();
        var context = new org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder.Context(pins, custody,
                shardInputs.get(batch.shardIndex()), anchorOut, exitMode, refs,
                new org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder.Funding(funding, wallet),
                validFrom, slot + Math.min(600, 120_000 / slotMs), pp, 8);
        var built = org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.build(context, batch, proofs,
                mirrors.get(batch.shardIndex()), evaluator);
        Transaction tx = Transaction.deserialize(built.cbor());
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(built.txId().bytes(), seed("thirdparty"));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub("thirdparty"), signature)));
        byte[] signed = tx.serialize();
        String response = post(l1() + "tx/submit", signed, "application/cbor");
        state.setProperty("tx.third-party-exit-" + v + "-" + now, built.txId().hex());
        System.out.println("{\"submitted\":\"" + built.txId().hex() + "\",\"response\":" + response + ",\"claims\":\""
                + built.claimIds() + "\",\"shard\":" + batch.shardIndex() + ",\"fee\":" + built.fee()
                + ",\"bytes\":" + signed.length + "}");
    }

    // ------------------------------------------------------------------ the user's trustless way out (ADR-065 D16)

    record LiveAnchor(ResolvedOutput output, org.yanoproject.x.assets.contracts.AnchorObservationV1.Anchored anchored) {
    }

    static LiveAnchor liveAnchor() throws Exception {
        byte[] genesis = HEX.parseHex(chainGenesis());
        AssetId thread = AssetId.of(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")));
        LiveAnchor live = null;
        for (var out : outputs(scriptAddress(need("anchor.script-hash")))) {
            if (!out.quantityOf(thread).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(),
                    genesis, ascii(anchorApplication()), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
            if (datum.isPresent()) live = new LiveAnchor(out, datum.get());
        }
        if (live == null) throw new UserExits.Refused("no live anchor of this chain on L1");
        return live;
    }

    static ResolvedOutput exitModeThread() throws Exception {
        return outputs(need("exit.address")).stream()
                .filter(out -> out.quantityOf(AssetId.of(HEX.parseHex(need("exit.policy-id")),
                        HEX.parseHex(need("exit.script-hash"))))
                        .equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("no exit-mode thread on L1"));
    }

    static void exitModeStatus() throws Exception {
        UserExits.Mode mode = UserExits.mode(exitModeThread());
        System.out.println(mode.exit() ? "{\"mode\":\"EXIT\",\"frozenHeight\":" + mode.frozenHeight()
                + ",\"frozenRoot\":\"" + HEX.formatHex(mode.frozenRoot()) + "\",\"frozenAtMs\":" + mode.frozenAtMs()
                + "}"
                : "{\"mode\":\"NORMAL\"}");
    }

    /** The user's pure-ADA, key-locked outputs: the fee and collateral of a user's transaction. */
    static PayoutTxBuilder.Funding userFunding(String wallet) throws Exception {
        List<ResolvedOutput> funding = outputs(walletAddress(wallet)).stream().filter(out -> out.assets().isEmpty()
                && out.referenceScript().isEmpty()).sorted((a, b) -> b.lovelace().compareTo(a.lovelace())).limit(2)
                .toList();
        if (funding.isEmpty()) {
            throw new UserExits.Refused("wallet " + wallet + " holds no pure-ADA output for the fee");
        }
        return new PayoutTxBuilder.Funding(funding, rawAddress(wallet));
    }

    /**
     * The union mirror of one open-vault shard (ADR-065 D12), rebuilt from L1 history alone (ADR-059 D8g §7): every
     * id inserted since the shard's bootstrap, balance-exit escape nullifiers included, replayed to the live root.
     * When this L1 source cannot show the history, the committed claims of a node are the fallback (they do not show
     * escape nullifiers); either way the set must match the live shard root, or the command refuses.
     */
    static ShardMirror openShardMirror(int shard, ResolvedOutput shardInput) throws Exception {
        try {
            return l1ShardMirror(shard, shardInput);
        } catch (UserExits.Refused fromL1) {
            try {
                return nodeShardMirror(shard, shardInput);
            } catch (UserExits.Refused fromNode) {
                throw new UserExits.Refused(fromL1.getMessage() + "; and from the node's committed claims: "
                        + fromNode.getMessage());
            } catch (Exception nodeUnavailable) {
                throw fromL1;
            }
        }
    }

    /**
     * {@code shard-set <shard> [maxSteps]}: the open shard's paid ids, rebuilt from L1 history and checked against
     * its root, following at most {@code maxSteps} spends back (from the last verified set, when it is still on the
     * thread).
     */
    static void shardSet(int shard, int maxSteps) throws Exception {
        ShardMirror mirror = l1ShardMirror(shard, openShard(shard), maxSteps);
        System.out.println("{\"shard\":" + shard + ",\"root\":\"" + HEX.formatHex(mirror.root()) + "\",\"ids\":"
                + JSON.writeValueAsString(mirror.ids().stream().map(Hash32::hex).sorted().toList()) + "}");
    }

    static int maxShardSteps() {
        return Integer.parseInt(System.getenv().getOrDefault("GW_SHARD_MAX_STEPS", Integer.toString(
                org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.DEFAULT_MAX_STEPS)));
    }

    static ShardMirror l1ShardMirror(int shard, ResolvedOutput shardInput) {
        return l1ShardMirror(shard, shardInput, maxShardSteps());
    }

    /**
     * The rebuild, starting from the last set this tool verified for the shard ({@code $GW_DIR/shard-sets/}) when
     * that output is still on the thread and its ids fold to its root; otherwise from the bootstrap. The verified
     * result is saved for the next run.
     */
    static ShardMirror l1ShardMirror(int shard, ResolvedOutput shardInput, int maxSteps) {
        Path cache = dir.resolve("shard-sets").resolve(need("open.shard-policy-id") + "-" + shard + ".json");
        ShardMirror mirror = org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.rebuild(shard,
                AssetId.of(HEX.parseHex(need("open.shard-policy-id")), HEX.parseHex(shardTokenHex(shard,
                        need("open.script-hash")))), new Address(need("open.shard-address")).getBytes(),
                shardInput, l1History(new Address(need("open.address")).getBytes(), shard), maxSteps,
                readCheckpoint(cache));
        try {
            ObjectNode saved = JSON.createObjectNode();
            saved.put("outpoint", shardInput.outpoint().txIdHex() + "#" + shardInput.outpoint().index());
            var ids = saved.putArray("ids");
            mirror.ids().stream().map(Hash32::hex).sorted().forEach(ids::add);
            Files.createDirectories(cache.getParent());
            Files.writeString(cache, JSON.writeValueAsString(saved));
        } catch (IOException unwritable) {
            // The cache only saves time; the next run walks from the bootstrap.
        }
        return mirror;
    }

    static Optional<org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Checkpoint> readCheckpoint(
            Path cache) {
        try {
            JsonNode saved = JSON.readTree(Files.readString(cache));
            String[] outpoint = saved.path("outpoint").asText().split("#");
            java.util.Set<Hash32> ids = new java.util.HashSet<>();
            for (JsonNode id : saved.path("ids")) ids.add(Hash32.ofHex(id.asText()));
            return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Checkpoint(
                    new ResolvedOutput.Outpoint(Hash32.ofHex(outpoint[0]), Integer.parseInt(outpoint[1])), ids));
        } catch (Exception absent) {
            return Optional.empty();
        }
    }

    /**
     * L1 history through the L1 node's {@code txs/{hash}/utxos} (inputs resolved, with their inline datums): the
     * shard thread input a transaction spent, and the ids it inserted, from its shard redeemer when the indexer
     * serves the transaction's CBOR ({@code GW_INDEXER}, a Blockfrost-compatible base with {@code txs/{hash}/cbor};
     * default {@code GW_L1}), otherwise from its vault continuations, which list the same ids.
     */
    static org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.L1 l1History(byte[] vaultAddress,
                                                                                      int shard) {
        return l1History(vaultAddress, shard, AssetId.of(HEX.parseHex(need("open.shard-policy-id")),
                HEX.parseHex(shardTokenHex(shard, need("open.script-hash")))));
    }

    /** {@link #l1History(byte[], int)} for the shard thread token {@code token} (a dedicated vault's own). */
    static org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.L1 l1History(byte[] vaultAddress,
                                                                                      int shard,
                                                                                      AssetId token) {
        return out -> {
            try {
                JsonNode tx = JSON.readTree(get(l1() + "txs/" + out.outpoint().txIdHex() + "/utxos"));
                List<ResolvedOutput> inputs = new ArrayList<>();
                for (JsonNode input : tx.path("inputs")) inputs.add(resolved(input));
                if (inputs.isEmpty()) return Optional.empty();
                Optional<ResolvedOutput> previous = inputs.stream()
                        .filter(in -> in.quantityOf(token).equals(BigInteger.ONE)).findFirst();
                if (previous.isEmpty()) {
                    return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Creation(
                            Optional.empty(), List.of()));
                }
                List<ResolvedOutput> outputs = new ArrayList<>();
                for (JsonNode output : tx.path("outputs")) outputs.add(resolved(output));
                List<Hash32> ids = txCbor(out.outpoint().txIdHex()).flatMap(cbor ->
                        org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.fromRedeemer(cbor,
                                previous.get().outpoint())).orElseGet(() ->
                        org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.fromContinuations(outputs,
                                vaultAddress, shard));
                return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Creation(
                        previous, ids));
            } catch (Exception unavailable) {
                return Optional.empty();
            }
        };
    }

    /** Whether the indexer answered {@code txs/{hash}/cbor} at all; a 404 route is not asked again. */
    static boolean txCborServed = true;

    static Optional<byte[]> txCbor(String txHash) {
        if (!txCborServed) return Optional.empty();
        String base = System.getenv().getOrDefault("GW_INDEXER", l1());
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create((base.endsWith("/") ? base
                    : base + "/") + "txs/" + txHash + "/cbor")).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                txCborServed = false;
                return Optional.empty();
            }
            return Optional.of(HEX.parseHex(JSON.readTree(response.body()).path("cbor").asText()));
        } catch (Exception unavailable) {
            txCborServed = false;
            return Optional.empty();
        }
    }

    /** The fallback: the committed claims of every lane that are no longer RESERVED (no escape nullifiers). */
    static ShardMirror nodeShardMirror(int shard, ResolvedOutput shardInput) throws Exception {
        Hash32 openId = Hash32.ofHex(need("open.vault-id"));
        List<Hash32> paid = new ArrayList<>();
        long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
        for (long i = 0; i < total; i++) {
            Hash32 id = Hash32.of(query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i)));
            if ((id.bytes()[31] & 0x0f) != shard) continue;
            var view = SettlementQueries.decodeClaim(id, query(SettlementQueries.CLAIM, id.bytes())).orElseThrow();
            boolean open = !view.leaf().vaultId().equals(vaultId(0)) && !view.leaf().vaultId().equals(vaultId(1));
            if (open && view.status().status() != org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus
                    .RESERVED) {
                paid.add(id);
            }
        }
        ShardMirror mirror = ShardMirror.of(shard, paid);
        var live = shardInput.inlineDatum().flatMap(org.yanoproject.x.assets.contracts.GatewayDatums::shardDatum)
                .orElseThrow(() -> new UserExits.Refused("open shard " + shard + " has no shard datum"));
        if (!mirror.matches(live.nullifierRoot())) {
            throw new UserExits.Refused("open shard " + shard + "'s live root is not explained by the "
                    + paid.size() + " committed paid ids of " + openId.hex() + " (a balance exit's escape nullifier"
                    + " is in no claim record)");
        }
        return mirror;
    }

    /** The lane asset of an open-vault lane id, from its committed registry entry (ADR-065 D2, D12). */
    static AssetId laneOfVault(Hash32 vaultId) throws Exception {
        byte[] answer = query(SettlementQueries.REGISTRY, vaultId.bytes());
        if (answer.length == 0) throw new UserExits.Refused("vault " + vaultId.hex() + " has no registry entry");
        org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1 entry;
        try {
            entry = org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1.decode(answer);
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the registry entry of " + vaultId.hex() + " does not decode");
        }
        if (!entry.vaultId().equals(vaultId) || entry.asset().isAda() || !laneId(entry.asset()).equals(vaultId)
                || !HEX.formatHex(entry.scriptHash()).equals(need("open.script-hash"))) {
            throw new UserExits.Refused("vault " + vaultId.hex() + " is not a lane of this open vault");
        }
        return entry.asset();
    }

    static ResolvedOutput openShard(int shard) throws Exception {
        AssetId token = AssetId.of(HEX.parseHex(need("open.shard-policy-id")),
                HEX.parseHex(shardTokenHex(shard, need("open.script-hash"))));
        return outputs(need("open.shard-address")).stream().filter(out -> out.quantityOf(token).equals(BigInteger.ONE))
                .findFirst().orElseThrow(() -> new UserExits.Refused("open shard " + shard + " is not on L1"));
    }

    record Window(long validFrom, long ttl, long validFromMs) {
    }

    static Window window() {
        long t0 = Long.parseLong(need("genesis-time-ms"));
        long slot = nowSlot();
        long from = slot - 30;
        return new Window(from, slot + Math.min(600, 120_000 / slotLengthMs()), t0 + from * slotLengthMs());
    }

    /**
     * The slot a transaction built now starts from: the later of the wall clock's slot and the L1 tip's. On a devnet
     * whose L1 time was advanced past the wall clock (Yano's {@code devnet/time/advance}) the tip is ahead, and a
     * window taken from the wall clock alone would already have expired.
     */
    static long nowSlot() {
        long t0 = Long.parseLong(need("genesis-time-ms"));
        long wall = (System.currentTimeMillis() - t0) / slotLengthMs();
        try {
            return Math.max(wall, JSON.readTree(get(l1() + "blocks/latest")).path("slot").asLong(0));
        } catch (Exception unreadable) {
            return wall;
        }
    }

    static com.bloxbean.cardano.client.api.TransactionEvaluator evaluator(BFBackendService backend) {
        return (cbor, utxos) -> backend.getTransactionService().evaluateTx(cbor);
    }

    /** Signs with {@code wallet}'s key (the fee payer and, where needed, the refund or holder key) and submits. */
    static void signAndSubmit(String key, byte[] cbor, Hash32 txId, String wallet, boolean submit) throws Exception {
        Transaction tx = Transaction.deserialize(cbor);
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(txId.bytes(), seed(wallet));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub(wallet), signature)));
        byte[] signed = tx.serialize();
        // The declared execution units, as the L1 node evaluated them (ADR-059 M4a drill 9: measured budgets).
        StringBuilder units = new StringBuilder("[");
        if (tx.getWitnessSet().getRedeemers() != null) {
            for (var redeemer : tx.getWitnessSet().getRedeemers()) {
                if (units.length() > 1) units.append(',');
                units.append("{\"tag\":\"").append(redeemer.getTag()).append("\",\"index\":")
                        .append(redeemer.getIndex()).append(",\"mem\":").append(redeemer.getExUnits().getMem())
                        .append(",\"steps\":").append(redeemer.getExUnits().getSteps()).append('}');
            }
        }
        units.append(']');
        System.out.println("{\"" + key + "\":\"" + txId.hex() + "\",\"signer\":\"" + wallet + "\",\"bytes\":"
                + signed.length + ",\"fee\":" + tx.getBody().getFee() + ",\"exUnits\":" + units + ",\"submit\":"
                + submit + "}");
        if (!submit) return;
        String response = post(l1() + "tx/submit", signed, "application/cbor");
        state.setProperty("tx." + key + "-" + System.currentTimeMillis(), txId.hex());
        System.out.println("{\"submitted\":" + response + "}");
        if (!waitTx(txId.hex(), 90)) throw new IllegalStateException(key + " not confirmed: " + txId.hex());
        System.out.println("{\"confirmed\":\"" + txId.hex() + "\"}");
    }

    /** Runs a user exit; a refusal prints its reason and exits 3, and nothing is submitted. */
    static void refusing(UserExitAction action) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                action.run();
                return;
            } catch (PayoutTxBuilder.BuildException refused) {
                // A referenced output (above all the live anchor, which its leader may advance every block) can be
                // spent by a pending transaction between this tool's L1 read and the node's evaluation. Nothing was
                // submitted, so rebuild from a fresh read, a bounded number of times.
                String reason = String.valueOf(refused.getMessage());
                if (attempt < STALE_READ_ATTEMPTS && reason.contains("UTXO not found")) {
                    System.err.println("an input or reference was spent since it was read (" + reason
                            + "); rebuilding, attempt " + (attempt + 1) + " of " + STALE_READ_ATTEMPTS);
                    Thread.sleep(STALE_READ_BACKOFF_MS);
                    continue;
                }
                System.out.println("{\"refused\":" + JSON.writeValueAsString(reason) + "}");
                System.exit(3);
            }
        }
    }

    /** How often a user action is rebuilt when an output it read was spent before evaluation, and the pause. */
    static final int STALE_READ_ATTEMPTS = 4;
    static final long STALE_READ_BACKOFF_MS = 5_000;

    @FunctionalInterface
    interface UserExitAction {
        void run() throws Exception;
    }

    /** {@code exit-claim <claimId> <feeWallet> [submit]}: the permissionless lane Exit of one reserved claim. */
    static void exitClaim(Hash32 claimId, String feeWallet, boolean submit) throws Exception {
        refusing(() -> {
            ClaimView view = claimView(claimId);
            ClaimLeafV1 leaf = view.leaf();
            AssetId lane = view.lane();
            OptionalInt dedicated = dedicatedVault(leaf.vaultId());
            org.yanoproject.x.assets.cardano.support.settlement.VaultPins pins = dedicated.isPresent()
                    ? vaultPins(dedicated.getAsInt()) : openPins().lane(lane);
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            ResolvedOutput reference;
            long anchorHeight;
            StateProof.Source proofs;
            if (mode.exit()) {
                reference = exitMode;
                anchorHeight = mode.frozenHeight();
                proofs = UserExits.frozenProofs(mode, GatewayDevnet::restProof);
            } else {
                LiveAnchor live = liveAnchor();
                reference = live.output();
                anchorHeight = live.anchored().height();
                proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(anchorHeight,
                        live.anchored().stateRoot().bytes(), GatewayDevnet::restProof);
            }
            int shard = claimId.bytes()[31] & 0x0f;
            ResolvedOutput shardInput = dedicated.isPresent() ? dedicatedShard(dedicated.getAsInt(), shard)
                    : openShard(shard);
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            List<ResolvedOutput> custody = outputs(dedicated.isPresent() ? need("vault." + dedicated.getAsInt()
                    + ".address") : need("open.address")).stream()
                    .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
            Window w = window();
            // No fixed input cap: the smallest covering set (largest first) of all the custody, and the evaluated
            // budget and size decide; a claim that cannot fit is refused with the reason.
            var context = new PayoutTxBuilder.Context(pins, custody, shardInput, reference, exitMode,
                    dedicated.isPresent() ? dedicatedRefs(dedicated.getAsInt()) : List.of(output(need(
                    "ref.open.vault")), output(need("ref.open.shard"))), userFunding(feeWallet), w.validFrom(),
                    w.ttl(), pp, Math.max(1, custody.size()));
            // The mirror is checked only once the cheap preconditions passed, so a refusal names the real reason.
            boolean reserved = view.status() == org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus
                    .RESERVED;
            ShardMirror mirror = !reserved ? ShardMirror.of(shard, List.of()) : dedicated.isPresent()
                    ? dedicatedShardMirror(dedicated.getAsInt(), shard, shardInput)
                    : openShardMirror(shard, shardInput);
            System.out.println("{\"claim\":\"" + claimId.hex() + "\",\"lane\":\"" + lane + "\",\"recipient\":\""
                    + HEX.formatHex(leaf.recipient()) + "\",\"value\":\"" + leaf.value() + "\",\"vaultLovelace\":"
                    + leaf.vaultLovelace() + ",\"mode\":\"" + (mode.exit() ? "EXIT" : "NORMAL") + "\"}");
            var built = dedicated.isPresent() ? DedicatedUserExits.exitClaim(context, leaf, view.status(),
                    anchorHeight, proofs, mirror, w.validFromMs(), evaluator(backend))
                    : UserExits.exitClaim(context, leaf, view.status(), anchorHeight, proofs, mirror,
                    w.validFromMs(), evaluator(backend));
            signAndSubmit("exit-claim", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /** A claim to exit: its leaf, its lane and its committed status. */
    record ClaimView(ClaimLeafV1 leaf, AssetId lane,
                     org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus status) {
    }

    /**
     * The claim from the saved snapshot ({@code GW_PROOFS=file:}), with no node: its leaf is the value of its saved
     * proof, its lane the saved unit checked by formula ({@code laneId(asset) == vaultId}), and it reads as RESERVED;
     * a claim already paid on L1 is refused by the shard set rebuilt from L1 history, and the scripts check the
     * proof. Otherwise the node's committed claim, its lane through the committed registry (never from its value, so
     * a credit-only lane withdrawal exits too).
     */
    static ClaimView claimView(Hash32 claimId) throws Exception {
        Optional<Snapshot> snapshot = snapshotSource();
        if (snapshot.isPresent()) {
            String unit = snapshot.get().claims().get(claimId.hex());
            JsonNode proof = snapshot.get().proofs().get(HEX.formatHex(concat(claimPrefix(), claimId.bytes())));
            if (unit == null || proof == null) {
                throw new UserExits.Refused("the snapshot holds no reserved claim " + claimId.hex());
            }
            ClaimLeafV1 leaf;
            try {
                leaf = ClaimLeafV1.decode(HEX.parseHex(proof.path("valueHex").asText()));
            } catch (RuntimeException malformed) {
                throw new UserExits.Refused("the snapshot's claim leaf of " + claimId.hex() + " does not decode");
            }
            OptionalInt saved = unit.startsWith("vault:") ? dedicatedIndex(unit.substring("vault:".length()))
                    : OptionalInt.empty();
            AssetId lane = saved.isPresent() ? asset(saved.getAsInt()) : unit(unit);
            boolean ownVault = saved.isPresent() ? vaultId(saved.getAsInt()).equals(leaf.vaultId())
                    : laneId(lane).equals(leaf.vaultId());
            if (!leaf.claimId().equals(claimId) || !ownVault) {
                throw new UserExits.Refused("the snapshot's lane of claim " + claimId.hex() + " is not its lane");
            }
            return new ClaimView(leaf, lane, org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus.RESERVED);
        }
        var view = SettlementQueries.decodeClaim(claimId, query(SettlementQueries.CLAIM, claimId.bytes()))
                .orElseThrow(() -> new UserExits.Refused("the node has no committed claim " + claimId.hex()));
        OptionalInt dedicated = dedicatedVault(view.leaf().vaultId());
        return new ClaimView(view.leaf(), dedicated.isPresent() ? asset(dedicated.getAsInt())
                : laneOfVault(view.leaf().vaultId()), view.status().status());
    }

    // ------------------------------------------------------------------ forced requests (ADR-059 D8g, ADR-065 D18)

    static ForcedRequests.Pins forcedPins() {
        return new ForcedRequests.Pins(HEX.parseHex(need("inbox.policy-id")), NETWORK_ID, MINT_WINDOW,
                forcedPrefix(), anchorPins(), HEX.parseHex(need("exit.policy-id")));
    }

    /** The applied forced inbox, derived as {@code derive} does and checked against the pinned policy. */
    static PlutusV3Script forcedInboxScript() throws IOException {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(domain().bytes())));
        params.addAll(List.of(anchorParams()));
        params.addAll(List.of(PlutusData.bytes(HEX.parseHex(need("exit.policy-id"))),
                PlutusData.bytes(forcedPrefix()), PlutusData.integer(MINT_WINDOW)));
        Program program = gateway("ForcedInboxValidator", params.toArray(PlutusData[]::new));
        if (!hash(program).equals(need("inbox.policy-id"))) throw new IllegalStateException("forced inbox drift");
        return JulcScriptAdapter.fromProgram(program);
    }

    static ForcedRequests.Context forcedContext(PayoutTxBuilder.Funding funding,
                                                com.bloxbean.cardano.client.api.model.ProtocolParams pp)
            throws IOException {
        Window w = window();
        return new ForcedRequests.Context(forcedPins(), Optional.of(forcedInboxScript()), List.of(), funding,
                w.validFrom(), w.ttl(), w.validFromMs(), Long.parseLong(need("genesis-time-ms"))
                + w.ttl() * slotLengthMs(), pp);
    }

    /** The drill wallet whose key is {@code keyHash}. */
    static String walletOf(byte[] keyHash) {
        return WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name), keyHash)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("key " + HEX.formatHex(keyHash) + " is no drill wallet's"));
    }

    /**
     * {@code forced-withdraw <holder>[=<accountIdHex>] <vaultIndex|name|unit> <amount|ALL> [requesterWallet]
     * [payoutWallet] [submit]}: the R1 request of a withdrawal from the holder's account, minted and signed by the
     * requester (default: the holder's wallet; another key's request is recorded {@code REJECTED(NOT_OWNER)}). After
     * an owner rotation the account keeps its id and the requester is the new key's wallet: name the account with
     * {@code =<accountIdHex>}. The claim pays the payout wallet's address (default: the requester's), printed before
     * anything is submitted.
     */
    static void forcedWithdraw(String[] rest) throws Exception {
        String holder = rest[0].contains("=") ? rest[0].substring(0, rest[0].indexOf('=')) : rest[0];
        byte[] account = rest[0].contains("=") ? holderAccount(rest[0].substring(rest[0].indexOf('=') + 1))
                : accountId(holder);
        // Only the deployment's dedicated vault indexes are indexes; anything else (a lane named "42" included) is a
        // lane token name or unit.
        Hash32 vault = rest[1].equals("0") || rest[1].equals("1") || rest[1].equals("2") && cip113Vault()
                ? vaultId(Integer.parseInt(rest[1]))
                : laneId(unit(tokenUnit(rest[1])));
        Optional<BigInteger> amount = rest[2].equalsIgnoreCase("ALL") ? Optional.empty()
                : Optional.of(new BigInteger(rest[2]));
        boolean submit = rest[rest.length - 1].equals("submit");
        int named = submit ? rest.length - 1 : rest.length;
        String requester = named > 3 ? rest[3] : holder;
        String payout = named > 4 ? rest[4] : requester;
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        // "smart:<wallet>" pays that wallet's key smart wallet of the CIP-113 deployment (a CIP-113 token's payout).
        byte[] payTo = payout.startsWith("smart:") ? smartWallet(payout.substring(6)) : rawAddress(payout);
        if (payout.startsWith("smart:")) payout = payout.substring(6);
        var minted = ForcedRequests.mint(forcedContext(userFunding(requester), pp),
                ForcedRequests.Request.withdrawal(account, vault, amount, payTo, keyHash(requester)),
                evaluator(backend));
        System.out.println("{\"requestId\":\"" + minted.requestId().hex() + "\",\"request\":\""
                + minted.request().outpoint() + "\",\"accountId\":\"" + HEX.formatHex(account) + "\",\"vaultId\":\""
                + vault.hex() + "\",\"requester\":\"" + requester + "\",\"payTo\":\"" + new Address(payTo).toBech32()
                + "\",\"payToWallet\":\"" + payout + "\"}");
        signAndSubmit("forced-withdraw", minted.cbor(), minted.txId(), requester, submit);
    }

    /**
     * {@code forced-release <deposit tx#index> [requesterWallet] [submit]} (ADR-065 D18): the R1 request whose
     * {@code VaultId} field is the held open-vault deposit's {@code DepositId}, {@code ALL}, from its beneficiary's
     * account, minted and signed by the requester (default: the beneficiary's own wallet).
     */
    static void forcedRelease(String[] rest) throws Exception {
        ResolvedOutput deposit = output(rest[0]);
        Hash32 depositId = OpenVaultTxBuilder.depositId(openPins(), deposit);
        byte[] beneficiary = DepositDatumV1.decode(deposit.inlineDatum().orElseThrow(() ->
                new UserExits.Refused("the deposit has no inline datum"))).beneficiaryAccount();
        String requester = rest.length > 1 && !rest[1].equals("submit") ? rest[1]
                : WALLETS.keySet().stream().filter(name -> Arrays.equals(accountId(name), beneficiary)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("the beneficiary is no drill wallet's account"));
        boolean submit = rest[rest.length - 1].equals("submit");
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        var minted = ForcedRequests.mint(forcedContext(userFunding(requester), pp),
                ForcedRequests.Request.release(forcedPins(), beneficiary, depositId, keyHash(requester)),
                evaluator(backend));
        System.out.println("{\"requestId\":\"" + minted.requestId().hex() + "\",\"request\":\""
                + minted.request().outpoint() + "\",\"depositId\":\"" + depositId.hex() + "\",\"requester\":\""
                + requester + "\"}");
        signAndSubmit("forced-release", minted.cbor(), minted.txId(), requester, submit);
    }

    /**
     * {@code forced-burn <requestId> [feeWallet] [submit]} (R2): burns the request's token and refunds its lovelace to
     * the requester's key: with the record's inclusion proof under the live anchor's root (any node's, or a saved
     * snapshot), or, in exit mode, with the thread in {@code EXIT}. The fee payer defaults to the requester.
     */
    /**
     * {@code forced-burn <requestId>[,<requestId>...] [feeWallet] [submit]}: the R2 burn of one requester's requests in
     * one transaction, with one summed refund to the requester (ADR-059 M4a drill 11, I33).
     */
    static void forcedBurn(String[] rest) throws Exception {
        ForcedRequests.Pins pins = forcedPins();
        List<ResolvedOutput> inbox = outputs(scriptAddress(need("inbox.policy-id")));
        List<ResolvedOutput> requests = new ArrayList<>();
        byte[] requester = null;
        for (String id : rest[0].split(",")) {
            Hash32 requestId = Hash32.ofHex(id.trim());
            AssetId token = AssetId.of(pins.inboxPolicyId(), requestId.bytes());
            ResolvedOutput request = inbox.stream().filter(out -> out.quantityOf(token).equals(BigInteger.ONE))
                    .findFirst().orElseThrow(() -> new UserExits.Refused("request " + requestId.hex() + " is not at"
                            + " the inbox: it was burned, or never minted"));
            byte[] key = org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1.decode(request.inlineDatum()
                    .orElseThrow()).orElseThrow(() -> new UserExits.Refused("the request's datum is malformed"))
                    .requesterKeyHash();
            if (requester != null && !Arrays.equals(requester, key)) {
                throw new UserExits.Refused("one burn refunds one requester: request " + requestId.hex()
                        + " has another requester");
            }
            requester = key;
            requests.add(request);
        }
        String feeWallet = rest.length > 1 && !rest[1].equals("submit") ? rest[1] : walletOf(requester);
        boolean submit = rest[rest.length - 1].equals("submit");
        ResolvedOutput thread = exitModeThread();
        ForcedRequests.BurnPath path;
        if (UserExits.mode(thread).exit()) {
            path = new ForcedRequests.InExitMode(thread);
        } else {
            LiveAnchor live = liveAnchor();
            path = new ForcedRequests.Recorded(live.output(),
                    org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(live.anchored().height(),
                            live.anchored().stateRoot().bytes(), GatewayDevnet::restProof));
        }
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        var burned = ForcedRequests.burn(forcedContext(userFunding(feeWallet), pp), requests, path,
                evaluator(backend));
        BigInteger locked = requests.stream().map(ResolvedOutput::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
        System.out.println("{\"burned\":\"" + rest[0] + "\",\"requests\":" + requests.size() + ",\"lockedLovelace\":"
                + locked + ",\"refund\":" + burned.refund() + ",\"path\":\""
                + (path instanceof ForcedRequests.InExitMode ? "exit-mode" : "recorded") + "\"}");
        signAndSubmit("forced-burn", burned.cbor(), burned.txId(), feeWallet, submit);
    }

    // ------------------------------------------------------------------ EnterExitMode (ADR-059 D8g §3)

    static PlutusData[] anchorParams() {
        return new PlutusData[] {PlutusData.bytes(HEX.parseHex(need("anchor.policy-id"))),
                PlutusData.bytes(HEX.parseHex(need("anchor.asset-name"))),
                PlutusData.bytes(HEX.parseHex(need("anchor.script-hash"))),
                PlutusData.bytes(HEX.parseHex(chainGenesis())),
                PlutusData.bytes(ascii(anchorApplication())), PlutusData.bytes(ascii(COMMITMENT_PROFILE)),
                PlutusData.bytes(HEX.parseHex(FPRINT))};
    }

    static org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Pins exitPins() {
        return new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Pins(
                HEX.parseHex(need("exit.policy-id")), HEX.parseHex(need("exit.script-hash")), anchorPins(),
                HEX.parseHex(need("inbox.policy-id")), HEARTBEAT, FORCED_DEADLINE, MAX_PAUSE, forcedPrefix(),
                statusKey(), NETWORK_ID);
    }

    /** The applied exit-mode thread validator, derived as {@code derive} does and checked against the pinned hash. */
    static PlutusV3Script exitModeScript() throws IOException {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(HEX.parseHex(need("exit.policy-id")))));
        params.addAll(List.of(anchorParams()));
        params.addAll(List.of(PlutusData.bytes(HEX.parseHex(need("inbox.policy-id"))), PlutusData.integer(HEARTBEAT),
                PlutusData.integer(FORCED_DEADLINE), PlutusData.integer(MAX_PAUSE),
                PlutusData.bytes(forcedPrefix()), PlutusData.bytes(statusKey())));
        Program program = gateway("ExitModeThreadValidator", params.toArray(PlutusData[]::new));
        if (!hash(program).equals(need("exit.script-hash"))) throw new IllegalStateException("exit-mode script drift");
        return JulcScriptAdapter.fromProgram(program);
    }

    /**
     * {@code enter-exit-mode stale|paused|censored <tx#index> <feeWallet> [submit]} (ADR-059 D8g §3): the
     * permissionless EnterExitMode, signed by the fee wallet only. {@code paused} proves the anchored status leaf and
     * {@code censored} the absence of the request's record under the live anchor's root, from any node or a
     * snapshot saved at that anchor; a trigger that does not hold is refused with the time it would.
     */
    static void enterExitMode(String[] rest) throws Exception {
        refusing(() -> {
            String trigger = rest[0];
            int next = trigger.equals("censored") ? 2 : 1;
            String feeWallet = rest[next];
            boolean submit = rest.length > next + 1 && rest[next + 1].equals("submit");
            var pins = exitPins();
            ResolvedOutput thread = exitModeThread();
            LiveAnchor live = liveAnchor();
            long height = live.anchored().height();
            byte[] root = live.anchored().stateRoot().bytes();
            org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Trigger chosen = switch (trigger) {
                case "stale" -> new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.StaleAnchor();
                case "paused" -> new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.ProlongedPause(
                        org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(height, root,
                                GatewayDevnet::restProof).inclusion(statusKey()));
                case "censored" -> {
                    ResolvedOutput request = output(rest[1]);
                    Hash32 requestId = org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.requestId(
                            pins, request);
                    yield new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.CensoredRequest(
                            request, absence(height, root, pins.forcedKey(requestId)));
                }
                default -> throw new IllegalArgumentException("the trigger is stale, paused or censored <tx#index>");
            };
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Context(pins, thread,
                    live.output(), Optional.of(exitModeScript()), List.of(), userFunding(feeWallet), w.validFrom(),
                    w.ttl(), w.validFromMs(), pp);
            var built = org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.build(context, chosen,
                    evaluator(backend));
            System.out.println("{\"trigger\":\"" + trigger + "\",\"frozenHeight\":" + built.frozen().frozenHeight()
                    + ",\"frozenRoot\":\"" + built.frozen().frozenRoot().hex() + "\",\"frozenAtMs\":"
                    + built.frozen().frozenAtMs() + ",\"fee\":" + built.fee() + "}");
            signAndSubmit("enter-exit-mode", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    // ------------------------------------------------------------------ the exit app's manifest

    /**
     * {@code exit-manifest <file>}: writes this deployment's {@code yano-x-exit-manifest/v1} for the exit app's
     * builder (examples/exit-app): the network, the chain identity, the anchor, exit-mode and inbox pins, the key
     * prefixes and profile, each dedicated vault, the open vault with the lanes this tool minted, and the CIP-113
     * vaults of the file {@code GW_CIP113_MANIFEST} names (see {@link #cip113Vaults}). It holds no seed, key or
     * credential; the builder re-derives every pinned script from these parameters at startup.
     */
    /**
     * ADR-072 D10: the drill tool's token, as the ceremony names a vault's asset ({@code <policy>.<name hex>}): the
     * issuer's single-key policy and the tool's fixed name, so {@code mint-token} and {@code send-token} mint and send
     * it for a chain set up with the standard commands.
     */
    static String tokenAsset() throws Exception {
        return keyPolicy("issuer").getPolicyId() + "." + HEX.formatHex(ascii(TOKEN_NAME));
    }

    /**
     * ADR-072 D10: records a chain set up with the standard commands ({@code new} ... {@code gateway role}) from the
     * deployment manifest a member writes with {@code gateway manifest} (yano-x-exit-manifest/v1), so the user-side
     * commands (register, deposit, transfer, withdraw, claims, exit) drill it. The ceremony's two dedicated vaults
     * must be ADA and {@link #tokenAsset}. Checks the domain and vault ids it recomputes against the manifest's.
     */
    static void importManifest(Path file) throws Exception {
        Properties before = (Properties) state.clone(); // a refused manifest records nothing
        try {
            recordManifest(file);
        } catch (Exception refused) {
            state.clear();
            state.putAll(before);
            throw refused;
        }
    }

    static void recordManifest(Path file) throws Exception {
        JsonNode m = JSON.readTree(Files.readAllBytes(file));
        if (!"yano-x-exit-manifest/v1".equals(m.path("format").asText())) {
            throw new IllegalArgumentException(file + " is not a yano-x-exit-manifest/v1");
        }
        if (m.path("networkMagic").asLong() != NETWORK_MAGIC || m.path("networkId").asInt() != NETWORK_ID) {
            throw new IllegalArgumentException("the manifest is not for this tool's network (magic " + NETWORK_MAGIC + ")");
        }
        JsonNode chain = m.path("chain");
        state.setProperty("chain-id", m.path("chainId").asText());
        state.setProperty("chain-genesis-id", chain.path("genesisId").asText());
        JsonNode slots = m.path("slotConfig");
        long slotMs = slots.path("slotLengthMs").asLong();
        state.setProperty("slot-length-ms", Long.toString(slotMs));
        state.setProperty("genesis-time-ms", Long.toString(slots.path("zeroTimeMs").asLong()
                - slots.path("zeroSlot").asLong() * slotMs));
        JsonNode exit = m.path("exitMode");
        state.setProperty("timing.max-pause-ms", exit.path("maxPauseMs").asText());
        state.setProperty("timing.heartbeat-timeout-ms", exit.path("heartbeatTimeoutMs").asText());
        state.setProperty("timing.forced-deadline-ms", exit.path("forcedDeadlineMs").asText());
        loadTimings();
        state.setProperty("shard-backend", m.path("profile").path("shardBackend").asText());
        state.setProperty("stability-depth", System.getenv().getOrDefault("GW_DEPTH", "4"));
        JsonNode anchor = m.path("anchor");
        state.setProperty("anchor.policy-id", anchor.path("policyId").asText());
        state.setProperty("anchor.script-hash", anchor.path("scriptHash").asText());
        state.setProperty("anchor.asset-name", anchor.path("assetName").asText());
        state.setProperty("exit.policy-id", exit.path("policyId").asText());
        state.setProperty("exit.script-hash", exit.path("scriptHash").asText());
        state.setProperty("exit.address", exit.path("address").asText());
        state.setProperty("inbox.policy-id", m.path("forcedInbox").path("policyId").asText());
        String token = tokenAsset();
        state.setProperty("token.policy", token.substring(0, token.indexOf('.')));
        state.setProperty("token.name-hex", token.substring(token.indexOf('.') + 1));
        Hash32 domain = domain();
        if (!domain.hex().equals(chain.path("domainId").asText())) {
            throw new IllegalStateException("the recomputed domain id " + domain.hex() + " is not the manifest's "
                    + chain.path("domainId").asText());
        }
        state.setProperty("domain-id", domain.hex());
        JsonNode vaults = m.path("dedicatedVaults");
        if (vaults.size() != 2) throw new IllegalArgumentException("the drill expects two dedicated vaults, ADA and "
                + token + "; the manifest has " + vaults.size());
        for (JsonNode vault : vaults) {
            int v = vault.path("index").asInt();
            String p = "vault." + v + ".";
            if (!vaultId(v).hex().equals(vault.path("vaultId").asText())) {
                throw new IllegalStateException("vault " + v + " is not " + (v == 0 ? "ADA" : token)
                        + ": the manifest's vault id " + vault.path("vaultId").asText() + " is not the drill's");
            }
            state.setProperty(p + "asset", v == 0 ? "lovelace" : asset(v).toString());
            state.setProperty(p + "vault-id", vault.path("vaultId").asText());
            state.setProperty(p + "script-hash", vault.path("scriptHash").asText());
            state.setProperty(p + "address", vault.path("address").asText());
            JsonNode shard = vault.path("shard");
            state.setProperty(p + "shard-policy-id", shard.path("policyId").asText());
            state.setProperty(p + "shard-script-hash", shard.path("scriptHash").asText());
            state.setProperty(p + "shard-address", shard.path("address").asText());
            state.setProperty(p + "shard-seed", shard.path("seed").asText());
            state.setProperty("ref.vault." + v, vault.path("referenceScripts").path("vault").asText());
            state.setProperty("ref.shard." + v, vault.path("referenceScripts").path("shard").asText());
        }
        System.out.println("imported chain " + need("chain-id") + " domain " + domain.hex() + " from " + file);
    }

    static void exitManifest(Path file) throws Exception {
        ObjectNode m = JSON.createObjectNode();
        m.put("format", "yano-x-exit-manifest/v1");
        m.put("networkId", NETWORK_ID);
        m.put("networkMagic", NETWORK_MAGIC);
        m.put("chainId", need("chain-id"));
        ObjectNode slots = m.putObject("slotConfig");
        slots.put("zeroTimeMs", Long.parseLong(need("genesis-time-ms")));
        slots.put("zeroSlot", 0);
        slots.put("slotLengthMs", slotLengthMs());
        ObjectNode chain = m.putObject("chain");
        chain.put("genesisId", chainGenesis());
        chain.put("applicationId", APPLICATION);
        chain.put("domainProfile", PROFILE_ID);
        chain.put("domainVersion", 1);
        chain.put("commitmentProfile", COMMITMENT_PROFILE);
        chain.put("formatFingerprint", FPRINT);
        chain.put("domainId", domain().hex());
        ObjectNode anchor = m.putObject("anchor");
        anchor.put("policyId", need("anchor.policy-id"));
        anchor.put("assetName", need("anchor.asset-name"));
        anchor.put("scriptHash", need("anchor.script-hash"));
        // A composite chain's anchor datum carries declarative-composite, not the payments application id of
        // chain.applicationId (the domain id's). The exit app reads it as anchor.applicationId; an exit app without
        // that field refuses this manifest (FAIL_ON_UNKNOWN_PROPERTIES) and could not have matched the anchor anyway.
        if (composite()) anchor.put("applicationId", anchorApplication());
        ObjectNode exit = m.putObject("exitMode");
        exit.put("policyId", need("exit.policy-id"));
        exit.put("scriptHash", need("exit.script-hash"));
        exit.put("address", need("exit.address"));
        exit.put("heartbeatTimeoutMs", HEARTBEAT);
        exit.put("forcedDeadlineMs", FORCED_DEADLINE);
        exit.put("maxPauseMs", MAX_PAUSE);
        ObjectNode inbox = m.putObject("forcedInbox");
        inbox.put("policyId", need("inbox.policy-id"));
        inbox.put("address", scriptAddress(need("inbox.policy-id")));
        inbox.put("maxMintWindowMs", MINT_WINDOW);
        // ADR-066 D8: the ledger's one key layout, with its componentId on a composite deployment.
        ProofKeyLayout layout = layout();
        ObjectNode keys = m.putObject("keys");
        keys.put("claimPrefix", HEX.formatHex(layout.claimKeyPrefix()));
        keys.put("depositPrefix", HEX.formatHex(layout.depositKeyPrefix()));
        keys.put("exitPrefix", HEX.formatHex(layout.exitKeyPrefix()));
        keys.put("domainStatusKey", HEX.formatHex(layout.domainStatusKey()));
        keys.put("forcedPrefix", HEX.formatHex(layout.forcedKeyPrefix()));
        layout.componentId().ifPresent(id -> keys.put("componentId", id));
        ObjectNode profile = m.putObject("profile");
        profile.put("maxSettleBatch", 16);
        profile.put("maxExitBatch", 8);
        profile.put("exitDelayFloorMs", EXIT_DELAY_FLOOR);
        profile.put("exitDelayCeilingMs", EXIT_DELAY_CEILING);
        profile.put("shardBackend", need("shard-backend"));
        var dedicated = m.putArray("dedicatedVaults");
        Set<Integer> indexes = new HashSet<>();
        for (int v = 0; v < 2; v++) {
            if (!state.containsKey("vault." + v + ".script-hash")) continue;
            indexes.add(v);
            String p = "vault." + v + ".";
            ObjectNode vault = dedicated.addObject();
            vault.put("index", v);
            vault.put("unit", v == 0 ? "lovelace" : unitString(asset(v)));
            vault.put("vaultId", vaultId(v).hex());
            vault.put("scriptHash", need(p + "script-hash"));
            vault.put("address", need(p + "address"));
            vault.put("continuationFloor", Long.toString(FLOOR));
            ObjectNode shard = vault.putObject("shard");
            shard.put("policyId", need(p + "shard-policy-id"));
            shard.put("scriptHash", need(p + "shard-script-hash"));
            shard.put("address", need(p + "shard-address"));
            shard.put("seed", need(p + "shard-seed"));
            ObjectNode refs = vault.putObject("referenceScripts");
            refs.put("vault", need("ref.vault." + v));
            refs.put("shard", need("ref.shard." + v));
        }
        if (openVault()) {
            ObjectNode open = m.putObject("openVault");
            open.put("vaultId", need("open.vault-id"));
            open.put("backend", need("open.backend"));
            open.put("scriptHash", need("open.script-hash"));
            open.put("address", need("open.address"));
            open.put("exitDelegateHash", need("open.exit-delegate-hash"));
            open.put("continuationFloor", need("open.continuation-floor"));
            ObjectNode shard = open.putObject("shard");
            shard.put("policyId", need("open.shard-policy-id"));
            shard.put("scriptHash", need("open.shard-script-hash"));
            shard.put("address", need("open.shard-address"));
            shard.put("seed", need("open.shard-seed"));
            ObjectNode refs = open.putObject("referenceScripts");
            refs.put("vault", need("ref.open.vault"));
            refs.put("shard", need("ref.open.shard"));
            refs.put("delegate", need("ref.open.delegate"));
            var lanes = open.putArray("lanes");
            for (String key : new TreeMap<>(state).keySet().stream().map(Object::toString)
                    .filter(k -> k.startsWith("newtoken.")).toList()) {
                String unit = state.getProperty(key);
                lanes.addObject().put("unit", unit).put("laneId", laneId(unit(unit)).hex());
            }
        }
        m.set("cip113Vaults", cip113Vaults(indexes));
        // ADR-059 D8g §7 (r28): the chain's data-availability mode and checkpoint interval, so the exit app states the
        // mode and rebuilds published data with the right K.
        DaField da = exitManifestDataAvailability();
        ObjectNode daNode = m.putObject("dataAvailability");
        daNode.put("mode", da.mode());
        daNode.put("checkpointIntervalBlocks", da.checkpointIntervalBlocks());
        // The exit app's manifest carries the store notices (at most 8, each at most 200 characters).
        ArrayNode manifestNotices = daNode.putArray("notices");
        da.notices().stream().limit(8).map(n -> n.length() > 200 ? n.substring(0, 200) : n)
                .forEach(manifestNotices::add);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(m) + "\n");
        Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        ObjectNode printed = JSON.createObjectNode();
        printed.put("file", file.toString());
        printed.put("dataAvailabilityMode", da.mode());
        printed.put("checkpointIntervalBlocks", da.checkpointIntervalBlocks());
        printed.put("dataAvailabilitySource", da.source());
        ArrayNode notices = printed.putArray("notices");
        da.notices().forEach(notices::add);
        System.out.println(printed);
    }

    /** The data-availability field of the exit manifest, where it came from, and the node's notices. */
    record DaField(String mode, long checkpointIntervalBlocks, String source, List<String> notices) {
    }

    /**
     * The chain's data-availability mode and {@code K} for the exit manifest (ADR-059 D8g §7): {@code GW_DA_MODE} and
     * {@code GW_CHECKPOINT_INTERVAL} override; else the payments domain API's {@code info.trust.dataAvailability}
     * (the route resolves the payments component on a composite chain); else, with a note on stderr, the genesis
     * settings this tool passes the members (defaults included). The node's notices are written to the manifest's
     * {@code dataAvailability.notices} and printed.
     */
    static DaField exitManifestDataAvailability() {
        String mode = null;
        Long k = null;
        String source = null;
        List<String> notices = new ArrayList<>();
        try {
            JsonNode da = JSON.readTree(get(plugin() + "payments/info")).path("trust").path("dataAvailability");
            if (da.path("mode").isTextual()) {
                mode = da.path("mode").asText();
                if (da.path("checkpointIntervalBlocks").canConvertToLong()) k = da.path("checkpointIntervalBlocks").asLong();
                for (JsonNode notice : da.path("notices")) notices.add(notice.asText());
                source = "payments/info";
            }
        } catch (Exception offline) {
            // The node is down: the genesis settings below.
        }
        if (mode == null || k == null) {
            Map<String, String> settings = new TreeMap<>();
            for (String arg : standaloneArgs("a")) {
                String setting = arg.substring("-Dyano.app-chain.".length());
                int equals = setting.indexOf('=');
                if (equals > 0) settings.put(setting.substring(0, equals), setting.substring(equals + 1));
            }
            if (mode == null) {
                mode = settings.getOrDefault("machines.asset-payments.data-availability.mode", "member-retention");
            }
            if (k == null) {
                k = Long.parseLong(settings.getOrDefault(
                        "machines.asset-payments.data-availability.checkpoint-interval-blocks", "86400"));
            }
            source = "genesis settings";
            System.err.println("exit-manifest: the node's payments/info does not answer with a data-availability"
                    + " field; using this deployment's genesis settings (mode " + mode + ", K " + k + ")");
        }
        String overrideMode = System.getenv("GW_DA_MODE");
        String overrideK = System.getenv("GW_CHECKPOINT_INTERVAL");
        if (overrideMode != null && !overrideMode.isBlank()) {
            mode = overrideMode.trim();
            source = "GW_DA_MODE";
        }
        if (overrideK != null && !overrideK.isBlank()) {
            k = Long.parseLong(overrideK.trim());
            source = source + "+GW_CHECKPOINT_INTERVAL";
        }
        if (!List.of("published", "member-retention", "none").contains(mode)) {
            throw new IllegalArgumentException("data-availability mode is published, member-retention or none, got "
                    + mode);
        }
        if (k < 1_000) throw new IllegalArgumentException("the checkpoint interval is at least 1,000 blocks");
        return new DaField(mode, k, source, List.copyOf(notices));
    }

    /**
     * The CIP-113 vault entries of the file {@code GW_CIP113_MANIFEST} names, as {@code Cip113Devnet
     * exit-manifest-vault} writes them: one entry or a list. Without the variable there are none. Each entry must be
     * a vault of this deployment's domain (its vault id is {@code vaultId(domain, unit, ordinal)}: a vault deployed
     * for another domain is refused here, as the builder would refuse it) and its index must be unused.
     */
    static ArrayNode cip113Vaults(Set<Integer> indexes) throws Exception {
        ArrayNode out = JSON.createArrayNode();
        String from = System.getenv("GW_CIP113_MANIFEST");
        if (from == null || from.isBlank()) return out;
        JsonNode read = JSON.readTree(Files.readString(Path.of(from)));
        List<JsonNode> entries = new ArrayList<>();
        if (read.isArray()) read.forEach(entries::add);
        else entries.add(read);
        for (JsonNode entry : entries) {
            if (!entry.isObject() || !entry.path("index").canConvertToInt()) {
                throw new IllegalArgumentException(from + ": a CIP-113 vault entry is an object with an index");
            }
            int index = entry.path("index").asInt();
            if (!indexes.add(index)) {
                throw new IllegalArgumentException(from + ": CIP-113 vault index " + index + " is already used");
            }
            Hash32 expected = GatewayIds.vaultId(domain(), unit(entry.path("unit").asText()),
                    entry.path("ordinal").asLong());
            if (!expected.hex().equals(entry.path("vaultId").asText())) {
                throw new IllegalStateException(from + ": CIP-113 vault " + index + " is not a vault of this"
                        + " deployment's domain " + domain().hex() + " (its vault id is not vaultId(domain, unit,"
                        + " ordinal) = " + expected.hex() + "): export the entry of a CIP-113 vault deployed for"
                        + " this domain");
            }
            out.add(entry);
        }
        return out;
    }

    // ------------------------------------------------------------------ frozen-root proof availability (D8g §7)

    /** A saved proof snapshot: the node's proof envelopes at one {@code (height, root)}, by key hex. */
    record Snapshot(long height, String stateRoot, Map<String, JsonNode> proofs, Map<String, String> claims) {
    }

    static Optional<Snapshot> snapshot;

    /** The snapshot named by {@code GW_PROOFS=file:<path>}, read once; empty when the proofs come from a node. */
    static Optional<Snapshot> snapshotSource() throws IOException {
        String source = System.getenv().getOrDefault("GW_PROOFS", "");
        if (!source.startsWith("file:")) return Optional.empty();
        if (snapshot == null) {
            JsonNode file = JSON.readTree(Files.readString(Path.of(source.substring("file:".length()))));
            if (file.path("version").asInt() != 1) throw new IllegalStateException("not a frozen-snapshot file");
            Map<String, JsonNode> proofs = new TreeMap<>();
            file.path("proofs").fields().forEachRemaining(entry -> proofs.put(entry.getKey(), entry.getValue()));
            Map<String, String> claims = new TreeMap<>();
            file.path("claims").fields().forEachRemaining(entry -> claims.put(entry.getKey(),
                    entry.getValue().asText()));
            snapshot = Optional.of(new Snapshot(file.path("height").asLong(), file.path("stateRoot").asText(), proofs,
                    claims));
        }
        return snapshot;
    }

    /**
     * {@code frozen-snapshot <file> <user>[=<accountIdHex>][,...] <name|unit|vault:N|request:tx#ix>...} (ADR-059 D8g
     * §7):
     * saves, while a node still serves them, every proof the users' exits need at the frozen root (in exit mode) or at
     * the live anchor (before; it serves exit mode only if that anchor is the one frozen, so take it again after each
     * anchor):
     * <ul>
     *   <li>the domain status leaf;</li>
     *   <li>always, in every vault of the deployment (the open vault and each dedicated vault): the claims reserved
     *       to a user's key (network and payment credential) and the record, or its absence, of each deposit
     *       refundable to a user's key;</li>
     *   <li>for each named dedicated vault ({@code vault:0}, {@code vault:1}): each holder's exit leaf and the record
     *       of every deposit at the vault address, for {@code accept-proved};</li>
     *   <li>for each named open-vault lane: each holder's exit leaf and the record of every outstanding deposit of
     *       the lane ({@code FrozenSnapshotPlan} names every key);</li>
     *   <li>the holder is the user's own account unless {@code =<accountIdHex>} names it (an owner rotation keeps
     *       the account id and changes the key);</li>
     *   <li>for each {@code request:tx#ix}, the record of that pending forced request ({@code ap/forced/<id>}, the id
     *       read from its inbox token), whose absence {@code enter-exit-mode censored} proves.</li>
     * </ul>
     * Each proof is fetched once and that exact envelope is verified (key, height, root, and its inclusion or absence)
     * before it is kept. If any requested proof cannot be fetched or verified, nothing is written and an existing file
     * is left as it was.
     */
    static void frozenSnapshot(Path file, String[] users, String[] targets) throws Exception {
        if (snapshotSource().isPresent()) {
            throw new UserExits.Refused("frozen-snapshot reads a node's proofs: unset GW_PROOFS=file:");
        }
        UserExits.Mode mode = UserExits.mode(exitModeThread());
        long height;
        byte[] root;
        if (mode.exit()) {
            height = mode.frozenHeight();
            root = mode.frozenRoot();
        } else {
            LiveAnchor live = liveAnchor();
            height = live.anchored().height();
            root = live.anchored().stateRoot().bytes();
        }
        ObjectNode proofs = JSON.createObjectNode();
        ObjectNode claims = JSON.createObjectNode();
        ObjectNode requests = JSON.createObjectNode();
        int[] counts = new int[2];
        SnapshotSaver save = (key, what) -> {
            if (proofs.has(HEX.formatHex(key))) {
                return "PRESENT".equals(proofs.get(HEX.formatHex(key)).path("presence").asText());
            }
            Optional<JsonNode> envelope;
            try {
                envelope = proofEnvelope(height, key);
            } catch (Exception unavailable) {
                envelope = Optional.empty();
            }
            if (envelope.isEmpty()) {
                throw new UserExits.Refused("the proof node did not serve the proof of " + what + " at height "
                        + height + "; nothing was written (" + file + " is unchanged): retry, or ask another node");
            }
            boolean present = verifiedPresence(envelope.get(), height, root, key).orElseThrow(() ->
                    new UserExits.Refused("the proof of " + what + " served at height " + height + " is not of its key"
                            + " under root " + HEX.formatHex(root) + "; nothing was written (" + file + " is"
                            + " unchanged)"));
            proofs.set(HEX.formatHex(key), envelope.get());
            counts[present ? 0 : 1]++;
            return present;
        };
        if (!save.save(statusKey(), "the domain status leaf")) {
            throw new UserExits.Refused("the domain status leaf is absent at height " + height + ": not this chain");
        }
        List<String> lanes = new ArrayList<>();
        List<Integer> vaults = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        for (String target : targets) {
            if (target.startsWith("request:")) {
                pending.add(target.substring("request:".length()));
            } else if (target.startsWith("vault:")) {
                OptionalInt index = dedicatedIndex(target.substring("vault:".length()));
                if (index.isEmpty() || !state.containsKey("vault." + index.getAsInt() + ".script-hash")) {
                    throw new UserExits.Refused(target + " names no dedicated vault of this deployment; nothing was"
                            + " written");
                }
                vaults.add(index.getAsInt());
            } else {
                lanes.add(target);
            }
        }
        if (!lanes.isEmpty() && !openVault()) {
            throw new UserExits.Refused("lanes " + lanes + " are open-vault lanes, and this deployment has no open"
                    + " vault; nothing was written");
        }
        // Pending forced requests: the domain's exit pins, with or without an open vault.
        var exitPins = exitPins();
        for (String outpoint : pending) {
            Hash32 requestId = org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.requestId(exitPins,
                    output(outpoint));
            boolean recorded = save.save(exitPins.forcedKey(requestId), "forced request " + requestId);
            requests.put(requestId.hex(), recorded ? "RECORDED" : "ABSENT");
        }
        List<org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.Holder> holders =
                new ArrayList<>();
        for (String entry : users) {
            String user = entry.contains("=") ? entry.substring(0, entry.indexOf('=')) : entry;
            byte[] holder = entry.contains("=") ? holderAccount(entry.substring(entry.indexOf('=') + 1))
                    : accountId(user);
            holders.add(new org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.Holder(
                    keyHash(user), holder));
        }
        // Holder claims and refundable deposits are found in every vault of the deployment, named or not; only the
        // exit leaves and the other depositors' backing deposits need a lane or vault target.
        List<Integer> deployed = new ArrayList<>();
        for (int v = 0; v < 2; v++) if (state.containsKey("vault." + v + ".script-hash")) deployed.add(v);
        List<ClaimLeafV1> reserved = new ArrayList<>();
        if (!holders.isEmpty() || !vaults.isEmpty() || !lanes.isEmpty()) {
            long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
            for (long i = 0; i < total; i++) {
                Hash32 id = Hash32.of(query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i)));
                var view = SettlementQueries.decodeClaim(id, query(SettlementQueries.CLAIM, id.bytes())).orElseThrow();
                if (view.status().status() == org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus
                        .RESERVED) {
                    reserved.add(view.leaf());
                }
            }
        }
        // ADR-059 D8f-D9: every dedicated vault's holder claims (remembered as vault:<v>) and refundable deposits;
        // a named vault's exit leaves and the record of every deposit at its address.
        for (int v : deployed) {
            for (var planned : org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.dedicated(
                    vaultPins(v), exitPrefix(), holders, reserved, outputs(need("vault." + v + ".address")),
                    vaults.contains(v))) {
                if (save.save(planned.key(), planned.what()) && planned.claim().isPresent()) {
                    claims.put(planned.claim().get().claimId().hex(), "vault:" + v);
                }
            }
        }
        // ADR-065 D16: the holders' open-vault claims (with their lanes) and refundable deposits whenever there is an
        // open vault; the named lanes' exit leaves and every outstanding deposit of a named lane.
        if (openVault()) {
            List<ClaimLeafV1> openClaims = reserved.stream().filter(leaf -> dedicatedVault(leaf.vaultId()).isEmpty())
                    .toList();
            for (var planned : org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.openVault(
                    openPins(), holders, lanes.stream().map(lane -> unit(tokenUnit(lane))).toList(), openClaims,
                    outputs(need("open.address")))) {
                if (save.save(planned.key(), planned.what()) && planned.claim().isPresent()) {
                    ClaimLeafV1 leaf = planned.claim().get();
                    claims.put(leaf.claimId().hex(), unitString(laneOfVault(leaf.vaultId())));
                }
            }
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("version", 1);
        out.put("mode", mode.exit() ? "EXIT" : "ANCHORED");
        out.put("height", height);
        out.put("stateRoot", HEX.formatHex(root));
        out.set("proofs", proofs);
        out.set("claims", claims);
        out.set("requests", requests);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out));
        Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        System.out.println("{\"file\":" + JSON.writeValueAsString(file.toString()) + ",\"mode\":\""
                + (mode.exit() ? "EXIT" : "ANCHORED") + "\",\"height\":" + height + ",\"present\":" + counts[0]
                + ",\"absent\":" + counts[1] + ",\"claims\":" + claims.size() + ",\"requests\":"
                + JSON.writeValueAsString(requests) + "}");
    }

    /**
     * Verifies one fetched proof envelope exactly as served: PRESENT is true when it is the inclusion proof of
     * {@code key} at {@code height} reconstructing {@code root}; ABSENT is false when it proves {@code key} absent
     * under {@code root}; anything else is empty.
     */
    static Optional<Boolean> verifiedPresence(JsonNode envelope, long height, byte[] root, byte[] key) {
        try {
            String presence = envelope.path("presence").asText();
            if ("PRESENT".equals(presence)) {
                return nativeProof(envelope, height).filter(proof -> org.yanoproject.x.assets.cardano.support
                        .settlement.NodeStateProofs.proves(proof, height, root, key)).map(proof -> true);
            }
            if ("ABSENT".equals(presence)) {
                if (envelope.has("committedHeight") && envelope.path("committedHeight").asLong() != height) {
                    return Optional.empty();
                }
                var proof = org.yanoproject.x.client.AppChainClient.decodeProofEnvelope(
                        JSON.writeValueAsString(envelope));
                var absence = org.yanoproject.x.client.MpfProofConverter.convertAbsence(proof);
                return UserExits.provesAbsent(absence, key, root) ? Optional.of(false) : Optional.empty();
            }
            return Optional.empty();
        } catch (Exception malformed) {
            return Optional.empty();
        }
    }

    /** A 28-byte account id in hex, as {@code account-id <user>} prints it. */
    static byte[] holderAccount(String hex) {
        byte[] id = HEX.parseHex(hex);
        if (id.length != 28) throw new IllegalArgumentException("an account id is 28 bytes of hex");
        return id;
    }

    @FunctionalInterface
    interface SnapshotSaver {
        /** Fetches once, verifies and keeps the proof of {@code key}, or throws; true when it proves it present. */
        boolean save(byte[] key, String what) throws Exception;
    }

    /**
     * {@code balance-exit <name|unit> <user> [holderAccountIdHex] [submit]} (EXIT): the whole balance of one lane of
     * the account {@code holderAccountIdHex} (default: the user's own account), signed by the user's key, which must be
     * the proved leaf's holder key. After an owner rotation the account id stays and the key changes, so name the
     * account.
     */
    static void balanceExit(String token, String user, Optional<byte[]> holderAccount, boolean submit)
            throws Exception {
        if (dedicatedIndex(token).isPresent()) {
            dedicatedBalanceExit(dedicatedIndex(token).getAsInt(), user, holderAccount, submit);
            return;
        }
        refusing(() -> {
            AssetId lane = unit(tokenUnit(token));
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            if (!mode.exit()) {
                throw new UserExits.Refused("balance-exit runs only after the domain entered exit mode, and the"
                        + " exit-mode thread is NORMAL: withdraw, or exit-claim a matured reserved claim, instead");
            }
            OpenVaultPins pins = openPins();
            byte[] holder = holderAccount.orElseGet(() -> accountId(user));
            int shard = UserExits.balanceExitShard(pins, lane, holder);
            ResolvedOutput shardInput = openShard(shard);
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new OpenVaultTxBuilder.Context(pins, exitMode, Optional.empty(),
                    List.of(output(need("ref.open.vault")), output(need("ref.open.delegate")),
                            output(need("ref.open.shard"))), userFunding(user), w.validFrom(), w.ttl(), pp,
                    delegateRewardBalance());
            List<ResolvedOutput> custody = outputs(need("open.address"));
            var built = UserExits.balanceExit(context, lane, holder, keyHash(user), rawAddress(user), custody,
                    shardInput, openShardMirror(shard, shardInput), UserExits.frozenProofs(mode,
                            GatewayDevnet::restProof), Math.max(1, custody.size()), evaluator(backend));
            signAndSubmit("balance-exit", built.cbor(), built.txId(), user, submit);
        });
    }

    /**
     * {@code accept-proved <name|unit> <feeWallet> [submit]} (ADR-059 D8f): the permissionless proved Accept of up to
     * twelve outstanding deposits of the lane whose records the proof source shows {@code CREDITED}: under the frozen
     * root in exit mode (no anchor referenced), else under the live anchor's root. It turns them into lane custody, so
     * a balance exit is not short of custody with the operators offline. Only the fee wallet signs.
     */
    static void acceptProved(String token, String feeWallet, boolean submit) throws Exception {
        refusing(() -> {
            OptionalInt dedicated = dedicatedIndex(token);
            AssetId lane = dedicated.isPresent() ? asset(dedicated.getAsInt()) : unit(tokenUnit(token));
            VaultPins pins = dedicated.isPresent() ? vaultPins(dedicated.getAsInt()) : openPins().lane(lane);
            String address = dedicated.isPresent() ? need("vault." + dedicated.getAsInt() + ".address")
                    : need("open.address");
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            ResolvedOutput anchor = null;
            StateProof.Source proofs;
            if (mode.exit()) {
                proofs = UserExits.frozenProofs(mode, GatewayDevnet::restProof);
            } else {
                LiveAnchor live = liveAnchor();
                anchor = live.output();
                proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(
                        live.anchored().height(), live.anchored().stateRoot().bytes(), GatewayDevnet::restProof);
            }
            List<ResolvedOutput> credited = new ArrayList<>();
            for (ResolvedOutput out : outputs(address)) {
                if (credited.size() == org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.MAX_PROVED
                        || !org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.depositShaped(out,
                        pins)) {
                    continue;
                }
                byte[] key = org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.depositKey(pins,
                        org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.depositId(pins,
                                out.outpoint()));
                boolean isCredited = proofs.inclusion(key).map(proof -> {
                    try {
                        return DepositRecordV1.decode(proof.value()).status() == DepositRecordV1.Status.CREDITED;
                    } catch (RuntimeException malformed) {
                        return false;
                    }
                }).orElse(false);
                if (isCredited) credited.add(out);
            }
            if (credited.isEmpty()) {
                throw new UserExits.Refused("no outstanding deposit of lane " + lane + " has a CREDITED record this"
                        + " proof source can prove");
            }
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Context(pins,
                    anchor, exitMode, dedicated.isPresent() ? dedicatedRefs(dedicated.getAsInt()).subList(0, 1)
                    : List.of(output(need("ref.open.vault"))), userFunding(feeWallet), w.validFrom(), w.ttl(), pp);
            // Like the deposit acceptor: halve the batch on a per-transaction limit or short funding.
            var evaluator = evaluator(backend);
            org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Built built = null;
            int size = credited.size();
            while (built == null) {
                try {
                    built = dedicated.isPresent() ? DedicatedUserExits.acceptProved(context, credited.subList(0, size),
                            proofs, evaluator) : UserExits.acceptProved(context, credited.subList(0, size), proofs,
                            evaluator);
                } catch (PayoutTxBuilder.LimitExceeded | PayoutTxBuilder.FundingShort tooLarge) {
                    if (size == 1) throw tooLarge;
                    size = size / 2;
                }
            }
            System.out.println("{\"lane\":\"" + lane + "\",\"deposits\":" + size + ",\"credited\":"
                    + credited.size() + ",\"mode\":\"" + (mode.exit() ? "EXIT" : "NORMAL") + "\"}");
            signAndSubmit("accept-proved", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /**
     * {@code consolidate <name|unit> <feeWallet> [maxInputs] [submit]} (EXIT): merges up to {@code maxInputs}
     * (default 8) of the lane's smallest accepted custody outputs into one, so a balance exit refused for fragmented
     * custody fits. Permissionless: only the fee wallet signs.
     */
    static void consolidate(String token, String feeWallet, int maxInputs, boolean submit) throws Exception {
        if (dedicatedIndex(token).isPresent()) {
            dedicatedConsolidate(dedicatedIndex(token).getAsInt(), feeWallet, maxInputs, submit);
            return;
        }
        refusing(() -> {
            AssetId lane = unit(tokenUnit(token));
            ResolvedOutput exitMode = exitModeThread();
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new OpenVaultTxBuilder.Context(openPins(), exitMode, Optional.empty(),
                    List.of(output(need("ref.open.vault")), output(need("ref.open.delegate"))), userFunding(feeWallet),
                    w.validFrom(), w.ttl(), pp, delegateRewardBalance());
            var built = UserExits.consolidate(context, lane, outputs(need("open.address")), maxInputs,
                    evaluator(backend));
            System.out.println("{\"lane\":\"" + lane + "\",\"merged\":" + built.resolvedInputs().stream()
                    .filter(in -> in.sameAddress(context.pins().address())).count() + "}");
            signAndSubmit("consolidate", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /** {@code refund-uncredited|refund-absent <tx#index> [submit]} (EXIT), signed by the deposit's refund key. */
    static void refundExitMode(String outpoint, boolean absent, boolean submit) throws Exception {
        refusing(() -> {
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            String action = absent ? "refund-absent" : "refund-uncredited";
            if (!mode.exit()) {
                throw new UserExits.Refused(action + " runs only after the domain entered exit mode, and the"
                        + " exit-mode thread is NORMAL: a released deposit leaves through refund-released instead");
            }
            ResolvedOutput deposit = output(outpoint);
            OpenVaultTxBuilder.RefundPins refund = OpenVaultTxBuilder.refundPins(deposit.inlineDatum().orElseThrow(() ->
                    new UserExits.Refused("the output has no inline datum")));
            OptionalInt dedicated = dedicatedVaultAt(deposit);
            if (dedicated.isPresent()) {
                dedicatedRefund(dedicated.getAsInt(), deposit, refund, mode, absent, submit);
                return;
            }
            OpenVaultPins pins = openPins();
            String wallet = WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name),
                    refund.refundKeyHash())).findFirst().orElseThrow(() ->
                    new UserExits.Refused("the deposit's refund key is no drill wallet's key"));
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new OpenVaultTxBuilder.Context(pins, exitMode, Optional.empty(),
                    List.of(output(need("ref.open.vault")), output(need("ref.open.delegate"))), userFunding(wallet),
                    w.validFrom(), w.ttl(), pp, delegateRewardBalance());
            OpenVaultTxBuilder.Built built = absent
                    ? UserExits.refundAbsent(context, deposit, frozenAbsence(mode,
                            OpenVaultTxBuilder.depositKey(pins, deposit)), evaluator(backend))
                    : UserExits.refundUncredited(context, deposit, UserExits.frozenProofs(mode,
                            GatewayDevnet::restProof), evaluator(backend));
            signAndSubmit(action, built.cbor(), built.txId(), wallet, submit);
        });
    }

    /** The node's non-membership proof of {@code key} at the frozen height, if it serves one of the frozen root. */
    static Optional<org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof> frozenAbsence(UserExits.Mode mode,
                                                                                          byte[] key) {
        return absence(mode.frozenHeight(), mode.frozenRoot(), key);
    }

    /** The source's non-membership proof of {@code key} at {@code height}, if it is one of {@code root}. */
    static Optional<org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof> absence(long height, byte[] root,
                                                                                    byte[] key) {
        try {
            Optional<JsonNode> envelope = proofEnvelope(height, key);
            if (envelope.isEmpty()) return Optional.empty();
            var proof = org.yanoproject.x.client.AppChainClient.decodeProofEnvelope(JSON.writeValueAsString(
                    envelope.get()));
            if (proof.presence() != org.yanoproject.x.client.AppChainClient.ProofPresence.ABSENT
                    || !proof.stateRootHex().equals(HEX.formatHex(root))) {
                return Optional.empty();
            }
            return Optional.of(org.yanoproject.x.client.MpfProofConverter.convertAbsence(proof));
        } catch (Exception unavailable) {
            return Optional.empty();
        }
    }

    /**
     * The proof envelope of {@code key} at {@code height}, exactly as a node's {@code chains/{chainId}/state/proof}
     * answers it (a node hosting several chains serves no unscoped route): from the proof node, or from the
     * {@code frozen-snapshot} file named by {@code GW_PROOFS=file:<path>} (only for the height it was saved at).
     * Nothing here is trusted: every caller checks the root, and the scripts check again.
     */
    static Optional<JsonNode> proofEnvelope(long height, byte[] key) throws Exception {
        Optional<Snapshot> snapshot = snapshotSource();
        if (snapshot.isPresent()) {
            if (snapshot.get().height() != height) return Optional.empty();
            return Optional.ofNullable(snapshot.get().proofs().get(HEX.formatHex(key)));
        }
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(proofNode() + "chains/"
                + need("chain-id") + "/state/proof/" + HEX.formatHex(key) + "?height=" + height)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 ? Optional.of(JSON.readTree(response.body())) : Optional.empty();
    }

    // ------------------------------------------------------------------ dedicated vaults' ways out (ADR-059 D8f-D9)

    /** The dedicated vault (0 or 1) of this deployment whose vault id is {@code vaultId}, if any. */
    static OptionalInt dedicatedVault(Hash32 vaultId) {
        for (int v = 0; v < 2; v++) {
            if (state.containsKey("vault." + v + ".script-hash") && vaultId(v).equals(vaultId)) {
                return OptionalInt.of(v);
            }
        }
        return OptionalInt.empty();
    }

    /** A command's vault argument that names a dedicated vault by its index, {@code 0} or {@code 1}. */
    static OptionalInt dedicatedIndex(String arg) {
        return arg.matches("[01]") ? OptionalInt.of(Integer.parseInt(arg)) : OptionalInt.empty();
    }

    /** The dedicated vault whose exact address holds {@code out}, if any. */
    static OptionalInt dedicatedVaultAt(ResolvedOutput out) {
        for (int v = 0; v < 2; v++) {
            if (state.containsKey("vault." + v + ".address")
                    && out.sameAddress(new Address(need("vault." + v + ".address")).getBytes())) {
                return OptionalInt.of(v);
            }
        }
        return OptionalInt.empty();
    }

    /**
     * {@code settle-probe <vault> <claimId>} (ADR-059 M4a drill 5): builds the co-signed {@code Settle} of one claim
     * against the live (stale) anchor and the exit-mode thread, names members A and B as required signers, and asks the
     * L1 node to evaluate it. In {@code EXIT} the vault script rejects every {@code Settle} (D8g §4), so the
     * evaluation fails; nothing is signed or submitted. Prints the evaluator's verdict.
     */
    static void settleProbe(int v, Hash32 claimId) throws Exception {
        VaultPins pins = vaultPins(v);
        ClaimLeafV1 leaf = SettlementQueries.decodeClaim(claimId, query(SettlementQueries.CLAIM, claimId.bytes()))
                .orElseThrow(() -> new IllegalStateException("no claim " + claimId.hex())).leaf();
        int shard = org.yanoproject.x.assets.contracts.SettlementBatchV1.shardOf(claimId);
        ResolvedOutput shardInput = dedicatedShard(v, shard);
        LiveAnchor live = liveAnchor();
        ResolvedOutput exitMode = exitModeThread();
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        Window w = window();
        List<ResolvedOutput> custody = outputs(need("vault." + v + ".address")).stream()
                .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
        var context = new PayoutTxBuilder.Context(pins, custody, shardInput, live.output(), exitMode, dedicatedRefs(v),
                userFunding("thirdparty"), w.validFrom(), w.ttl(), pp, 8);
        List<byte[]> signers = List.of(keyHash("memberA"), keyHash("memberB"));
        ObjectNode out = JSON.createObjectNode();
        out.put("claimId", claimId.hex());
        out.put("exitMode", UserExits.mode(exitMode).exit() ? "EXIT" : "NORMAL");
        out.put("anchorHeight", live.anchored().height());
        try {
            var built = PayoutTxBuilder.settle(context, List.of(leaf), dedicatedShardMirror(v, shard, shardInput),
                    signers, evaluator(backend));
            out.put("settle", "evaluated without error (a defect in EXIT)");
            out.put("txId", built.txId().hex());
        } catch (PayoutTxBuilder.BuildException rejected) {
            out.put("settle", "rejected");
            out.put("reason", String.valueOf(rejected.getMessage()));
        }
        System.out.println(out);
    }

    /** The holder of a mass exit: its wallet, account, frozen exit leaf and escape shard. */
    record MassHolder(String user, byte[] holder, ExitLeafV1 leaf, int shard) {
    }

    /**
     * {@code mass-exit <vault> <user>...} (ADR-059 M4a drill 9): every named holder's {@code BalanceExit} of a
     * dedicated vault, as fast as the protocol allows. Holders queue by escape shard (16 lanes per vault). Each round
     * builds, for every shard with a holder waiting, that holder's exit on the shard's live output, with custody no
     * other exit of the round spends (the largest accepted outputs that cover the leaf plus the continuation floor),
     * each paid and signed by its own holder; then submits the whole round at once and waits for every transaction.
     * Records per transaction its round, shard, size, fee, execution units and block, and prints the exits per block
     * and the protocol limits.
     */
    static void massExit(int v, String[] users) throws Exception {
        VaultPins pins = vaultPins(v);
        ResolvedOutput exitMode = exitModeThread();
        UserExits.Mode mode = UserExits.mode(exitMode);
        if (!mode.exit()) throw new UserExits.Refused("mass-exit runs in exit mode only");
        StateProof.Source proofs = UserExits.frozenProofs(mode, GatewayDevnet::restProof);
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        Map<Integer, java.util.ArrayDeque<MassHolder>> queues = new TreeMap<>();
        ArrayNode skipped = JSON.createArrayNode();
        for (String user : users) {
            byte[] holder = accountId(user);
            byte[] key = cat(cat(exitPrefix(), pins.vaultId().bytes()), holder);
            Optional<StateProof> proof = proofs.inclusion(key);
            if (proof.isEmpty()) {
                skipped.add(user + ": no exit leaf");
                continue;
            }
            ExitLeafV1 leaf = ExitLeafV1.decode(proof.get().value());
            if (leaf.amount().signum() == 0 && leaf.vaultLovelace().signum() == 0) {
                skipped.add(user + ": empty leaf");
                continue;
            }
            int shard = DedicatedUserExits.balanceExitShard(pins, holder);
            queues.computeIfAbsent(shard, ignored -> new java.util.ArrayDeque<>())
                    .add(new MassHolder(user, holder, leaf, shard));
        }
        ArrayNode txs = JSON.createArrayNode();
        int round = 0;
        long started = System.currentTimeMillis();
        while (queues.values().stream().anyMatch(q -> !q.isEmpty())) {
            round++;
            List<ResolvedOutput> pool = new ArrayList<>(outputs(need("vault." + v + ".address")).stream()
                    .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList());
            pool.sort(java.util.Comparator.comparing((ResolvedOutput out) -> pins.adaVault() ? out.lovelace()
                    : out.quantityOf(pins.asset())).thenComparing(ResolvedOutput::lovelace).reversed());
            Set<ResolvedOutput.Outpoint> used = new HashSet<>();
            List<Object[]> built = new ArrayList<>();
            Window w = window();
            for (var entry : queues.entrySet()) {
                MassHolder next = entry.getValue().peek();
                if (next == null) continue;
                BigInteger needAsset = pins.adaVault() ? BigInteger.ZERO : next.leaf().amount();
                BigInteger needLovelace = (pins.adaVault() ? next.leaf().amount() : next.leaf().vaultLovelace())
                        .add(BigInteger.valueOf(FLOOR + 1_000_000));
                List<ResolvedOutput> picked = new ArrayList<>();
                BigInteger asset = BigInteger.ZERO;
                BigInteger lovelace = BigInteger.ZERO;
                for (ResolvedOutput out : pool) {
                    if (used.contains(out.outpoint())) continue;
                    if (asset.compareTo(needAsset) >= 0 && lovelace.compareTo(needLovelace) >= 0) break;
                    picked.add(out);
                    asset = asset.add(pins.adaVault() ? BigInteger.ZERO : out.quantityOf(pins.asset()));
                    lovelace = lovelace.add(out.lovelace());
                }
                if (asset.compareTo(needAsset) < 0 || lovelace.compareTo(needLovelace) < 0) {
                    ObjectNode row = JSON.createObjectNode();
                    row.put("round", round).put("user", next.user()).put("shard", next.shard())
                            .put("waiting", "no free custody covers it this round");
                    txs.add(row);
                    continue;
                }
                try {
                    ResolvedOutput shardInput = dedicatedShard(v, next.shard());
                    var context = new PayoutTxBuilder.Context(pins, picked, shardInput, exitMode, exitMode,
                            dedicatedRefs(v), userFunding(next.user()), w.validFrom(), w.ttl(), pp, picked.size());
                    var exit = DedicatedUserExits.balanceExit(context, exitPrefix(), next.holder(),
                            keyHash(next.user()), rawAddress(next.user()), dedicatedShardMirror(v, next.shard(),
                                    shardInput), proofs, evaluator(backend));
                    Transaction tx = Transaction.deserialize(exit.cbor());
                    byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE
                            .getSigningProvider().sign(exit.txId().bytes(), seed(next.user()));
                    tx.getWitnessSet().setVkeyWitnesses(List.of(
                            new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub(next.user()), signature)));
                    built.add(new Object[] {next, exit, tx.serialize()});
                    used.addAll(picked.stream().map(ResolvedOutput::outpoint).toList());
                } catch (PayoutTxBuilder.BuildException refused) {
                    ObjectNode row = JSON.createObjectNode();
                    row.put("round", round).put("user", next.user()).put("shard", next.shard())
                            .put("refused", String.valueOf(refused.getMessage()));
                    txs.add(row);
                    entry.getValue().poll();
                }
            }
            if (built.isEmpty()) {
                if (queues.values().stream().allMatch(java.util.ArrayDeque::isEmpty)) break;
                Thread.sleep(3_000);
                if (round > 400) break;
                continue;
            }
            long submittedAt = System.currentTimeMillis();
            for (Object[] item : built) {
                var exit = (PayoutTxBuilder.Built) item[1];
                try {
                    post(l1() + "tx/submit", (byte[]) item[2], "application/cbor");
                } catch (Exception rejected) {
                    ObjectNode row = JSON.createObjectNode();
                    row.put("round", round).put("txId", exit.txId().hex()).put("submitRejected",
                            String.valueOf(rejected.getMessage()));
                    txs.add(row);
                }
            }
            for (Object[] item : built) {
                MassHolder holder = (MassHolder) item[0];
                var exit = (PayoutTxBuilder.Built) item[1];
                ObjectNode row = JSON.createObjectNode();
                row.put("round", round).put("user", holder.user()).put("shard", holder.shard())
                        .put("txId", exit.txId().hex()).put("bytes", ((byte[]) item[2]).length)
                        .put("fee", exit.fee().longValue()).put("vaultInputs", exit.resolvedInputs().stream()
                                .filter(in -> in.sameAddress(pins.vaultAddress())).count());
                long mem = 0;
                long steps = 0;
                for (var redeemer : exit.transaction().getWitnessSet().getRedeemers()) {
                    mem += redeemer.getExUnits().getMem().longValue();
                    steps += redeemer.getExUnits().getSteps().longValue();
                }
                row.put("mem", mem).put("steps", steps);
                if (waitTx(exit.txId().hex(), 120)) {
                    JsonNode info = JSON.readTree(get(l1() + "txs/" + exit.txId().hex()));
                    row.put("block", info.path("block_height").asLong(info.path("blockHeight").asLong(-1)));
                    row.put("slot", info.path("slot").asLong(-1));
                    row.put("confirmedAfterMs", System.currentTimeMillis() - submittedAt);
                    queues.get(holder.shard()).poll();
                } else {
                    row.put("confirmed", false);
                    queues.get(holder.shard()).poll();
                }
                txs.add(row);
            }
        }
        ObjectNode summary = JSON.createObjectNode();
        Map<Long, Integer> perBlock = new TreeMap<>();
        long memMax = 0;
        long stepsMax = 0;
        long bytesMax = 0;
        int confirmed = 0;
        for (JsonNode row : txs) {
            if (!row.has("block")) continue;
            confirmed++;
            perBlock.merge(row.path("block").asLong(), 1, Integer::sum);
            memMax = Math.max(memMax, row.path("mem").asLong());
            stepsMax = Math.max(stepsMax, row.path("steps").asLong());
            bytesMax = Math.max(bytesMax, row.path("bytes").asLong());
        }
        summary.put("vault", v).put("holders", users.length).put("exited", confirmed).put("rounds", round)
                .put("elapsedMs", System.currentTimeMillis() - started)
                .put("shardsUsed", queues.size()).put("blocks", perBlock.size())
                .put("maxExitsInOneBlock", perBlock.values().stream().mapToInt(Integer::intValue).max().orElse(0))
                .put("maxTxMem", memMax).put("maxTxSteps", stepsMax).put("maxTxBytes", bytesMax)
                .put("protocolMaxTxExMem", pp.getMaxTxExMem()).put("protocolMaxTxExSteps", pp.getMaxTxExSteps())
                .put("protocolMaxBlockExMem", pp.getMaxBlockExMem())
                .put("protocolMaxBlockExSteps", pp.getMaxBlockExSteps())
                .put("protocolMaxBlockBodySize", pp.getMaxBlockSize()).put("protocolMaxTxSize", pp.getMaxTxSize());
        ObjectNode blocks = summary.putObject("exitsPerBlock");
        perBlock.forEach((block, count) -> blocks.put(Long.toString(block), count));
        summary.set("skipped", skipped);
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(txs));
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
    }

    static List<ResolvedOutput> dedicatedRefs(int v) throws Exception {
        return List.of(output(need("ref.vault." + v)), output(need("ref.shard." + v)));
    }

    static ResolvedOutput dedicatedShard(int v, int shard) throws Exception {
        AssetId token = vaultPins(v).shardToken(shard);
        return outputs(need("vault." + v + ".shard-address")).stream()
                .filter(out -> out.quantityOf(token).equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("shard " + shard + " of vault " + v + " is not on L1"));
    }

    /** The dedicated shard's paid-id set (claims and escape ids), rebuilt from L1 history and checked. */
    static ShardMirror dedicatedShardMirror(int v, int shard, ResolvedOutput shardInput) {
        AssetId token = vaultPins(v).shardToken(shard);
        return org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.rebuild(shard, token,
                new Address(need("vault." + v + ".shard-address")).getBytes(), shardInput,
                l1History(new Address(need("vault." + v + ".address")).getBytes(), shard, token), maxShardSteps());
    }

    /** {@code balance-exit <vaultIndex> <user> [holderAccountIdHex] [submit]} (EXIT), signed by the holder key. */
    static void dedicatedBalanceExit(int v, String user, Optional<byte[]> holderAccount, boolean submit)
            throws Exception {
        refusing(() -> {
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            if (!mode.exit()) {
                throw new UserExits.Refused("balance-exit runs only after the domain entered exit mode, and the"
                        + " exit-mode thread is NORMAL: withdraw, or exit-claim a matured reserved claim, instead");
            }
            VaultPins pins = vaultPins(v);
            byte[] holder = holderAccount.orElseGet(() -> accountId(user));
            int shard = DedicatedUserExits.balanceExitShard(pins, holder);
            ResolvedOutput shardInput = dedicatedShard(v, shard);
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            List<ResolvedOutput> custody = outputs(need("vault." + v + ".address")).stream()
                    .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
            var context = new PayoutTxBuilder.Context(pins, custody, shardInput, exitMode, exitMode, dedicatedRefs(v),
                    userFunding(user), w.validFrom(), w.ttl(), pp, Math.max(1, custody.size()));
            var built = DedicatedUserExits.balanceExit(context, exitPrefix(), holder, keyHash(user),
                    rawAddress(user), dedicatedShardMirror(v, shard, shardInput), UserExits.frozenProofs(mode,
                            GatewayDevnet::restProof), evaluator(backend));
            signAndSubmit("balance-exit", built.cbor(), built.txId(), user, submit);
        });
    }

    /** {@code consolidate <vaultIndex> <feeWallet> [maxInputs] [submit]} (EXIT): only the fee wallet signs. */
    static void dedicatedConsolidate(int v, String feeWallet, int maxInputs, boolean submit) throws Exception {
        refusing(() -> {
            ResolvedOutput exitMode = exitModeThread();
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Context(
                    vaultPins(v), null, exitMode, dedicatedRefs(v).subList(0, 1), userFunding(feeWallet),
                    w.validFrom(), w.ttl(), pp);
            var built = DedicatedUserExits.consolidate(context, outputs(need("vault." + v + ".address")), maxInputs,
                    evaluator(backend));
            System.out.println("{\"vault\":" + v + ",\"merged\":" + built.deposits().size() + "}");
            signAndSubmit("consolidate", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /** {@code refund-uncredited|refund-absent} of a dedicated vault's deposit (EXIT), signed by its refund key. */
    static void dedicatedRefund(int v, ResolvedOutput deposit, OpenVaultTxBuilder.RefundPins refund,
                                UserExits.Mode mode, boolean absent, boolean submit) throws Exception {
        String wallet = WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name),
                refund.refundKeyHash())).findFirst().orElseThrow(() ->
                new UserExits.Refused("the deposit's refund key is no drill wallet's key"));
        VaultPins pins = vaultPins(v);
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        Window w = window();
        var context = new org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Context(pins, null,
                exitModeThread(), dedicatedRefs(v).subList(0, 1), userFunding(wallet), w.validFrom(), w.ttl(), pp);
        var built = absent
                ? DedicatedUserExits.refundAbsent(context, deposit, frozenAbsence(mode,
                        DedicatedUserExits.depositKey(pins, deposit)), evaluator(backend))
                : DedicatedUserExits.refundUncredited(context, deposit, UserExits.frozenProofs(mode,
                        GatewayDevnet::restProof), evaluator(backend));
        signAndSubmit(absent ? "refund-absent" : "refund-uncredited", built.cbor(), built.txId(), wallet, submit);
    }

    static org.yanoproject.x.assets.cardano.support.settlement.VaultPins vaultPins(int v) {
        String p = "vault." + v + ".";
        var anchor = new org.yanoproject.x.assets.cardano.support.settlement.VaultPins.Anchor(
                HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")),
                HEX.parseHex(need("anchor.script-hash")), HEX.parseHex(chainGenesis()), ascii(anchorApplication()),
                ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
        return new org.yanoproject.x.assets.cardano.support.settlement.VaultPins(vaultId(v), asset(v), NETWORK_ID,
                HEX.parseHex(need(p + "script-hash")), new Address(need(p + "address")).getBytes(),
                HEX.parseHex(need(p + "shard-policy-id")), HEX.parseHex(need(p + "shard-script-hash")),
                new Address(need(p + "shard-address")).getBytes(), ShardBackend.parseSeed(need(p + "shard-seed"),
                p + "shard-seed"), anchor, HEX.parseHex(need("exit.policy-id")),
                HEX.parseHex(need("exit.script-hash")), claimPrefix(), depositPrefix(), statusKey(),
                BigInteger.valueOf(FLOOR), 16, 8, MAX_PAUSE, ShardBackend.parse(need("shard-backend")));
    }

    static Optional<org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.NativeProof> restProof(
            long height, byte[] key) {
        try {
            Optional<JsonNode> envelope = proofEnvelope(height, key);
            return envelope.isEmpty() ? Optional.empty() : nativeProof(envelope.get(), height);
        } catch (Exception failure) {
            return Optional.empty();
        }
    }

    /** The native inclusion proof of a PRESENT envelope at exactly {@code height}. */
    static Optional<org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.NativeProof> nativeProof(
            JsonNode node, long height) {
        if (!"PRESENT".equals(node.path("presence").asText()) || node.path("committedHeight").asLong() != height) {
            return Optional.empty();
        }
        return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.NativeProof(
                height, HEX.parseHex(node.path("stateRoot").asText()), HEX.parseHex(node.path("key").asText()),
                HEX.parseHex(node.path("valueHex").asText()), HEX.parseHex(node.path("proofWireHex").asText())));
    }

    /**
     * Every output at {@code address}, read at one L1 point: the node's latest block hash is read before and after the
     * paged scan, and the scan is taken again if a block landed meanwhile (an output could move between pages). A
     * listing that never stabilizes within {@link #LISTING_ATTEMPTS} fails the command.
     */
    static List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> outputs(String address)
            throws Exception {
        for (int attempt = 0; attempt < LISTING_ATTEMPTS; attempt++) {
            String before = l1TipHash();
            List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> listed = scan(address);
            if (before.equals(l1TipHash())) return listed;
        }
        throw new IllegalStateException("the L1 listing of " + address + " did not stabilize: a block landed during"
                + " each of " + LISTING_ATTEMPTS + " scans; retry");
    }

    static final int LISTING_ATTEMPTS = 5;

    /** The L1 node's latest block hash ({@code blocks/latest}); a read that fails fails the command. */
    static String l1TipHash() throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "blocks/latest")).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        String hash = response.statusCode() == 200 ? JSON.readTree(response.body()).path("hash").asText("") : "";
        if (hash.isEmpty()) {
            throw new IllegalStateException("the L1 node does not report its latest block (HTTP "
                    + response.statusCode() + ")");
        }
        return hash;
    }

    static List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> scan(String address)
            throws Exception {
        List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> out = new ArrayList<>();
        // Every page until a short one: a partial listing would hide custody, deposits or the thread, so a page that
        // cannot be read, or an address past the bound, fails the command instead.
        for (int page = 1; ; page++) {
            if (page > MAX_OUTPUT_PAGES) {
                throw new IllegalStateException("address " + address + " holds more than " + MAX_OUTPUT_PAGES * 100
                        + " outputs; this tool does not list it");
            }
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "addresses/" + address
                    + "/utxos?count=100&page=" + page)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404 && page == 1) return out; // an address with no outputs
            if (response.statusCode() != 200) {
                throw new IllegalStateException("the L1 listing of " + address + " failed at page " + page + ": HTTP "
                        + response.statusCode());
            }
            JsonNode list = JSON.readTree(response.body());
            if (!list.isArray()) {
                throw new IllegalStateException("the L1 listing of " + address + " at page " + page + " is not a list");
            }
            for (JsonNode node : list) out.add(resolved(node));
            if (list.size() < 100) return out;
        }
    }

    /** The bound on one address listing: 1,000 pages of 100 outputs. */
    static final int MAX_OUTPUT_PAGES = 1_000;

    static org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput output(String outpoint) throws Exception {
        String[] parts = outpoint.split("#");
        return resolved(JSON.readTree(get(l1() + "utxos/" + parts[0] + "/" + parts[1])));
    }

    static org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput resolved(JsonNode node) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        BigInteger lovelace = BigInteger.ZERO;
        for (JsonNode amount : node.path("amount")) {
            String unit = amount.path("unit").asText();
            BigInteger quantity = new BigInteger(amount.path("quantity").asText());
            if (unit.equals("lovelace")) lovelace = quantity;
            else assets.merge(AssetId.ofHex(unit.substring(0, 56), unit.substring(56)), quantity, BigInteger::add);
        }
        Optional<byte[]> datum = node.hasNonNull("inline_datum")
                ? Optional.of(HEX.parseHex(node.get("inline_datum").asText())) : Optional.empty();
        Optional<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput.ReferenceScript> script =
                Optional.empty();
        if (node.hasNonNull("reference_script_hash")) {
            String ref = node.path("script_ref").asText("");
            script = Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput.ReferenceScript(
                    HEX.parseHex(node.get("reference_script_hash").asText()), ref.length() / 2, Optional.empty()));
        }
        return new org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput(
                new org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput.Outpoint(
                        Hash32.ofHex(node.path("tx_hash").asText()), node.path("output_index").asInt()),
                new Address(node.path("address").asText()).getBytes(), lovelace, assets, datum, script);
    }

    // ------------------------------------------------------------------ committed records

    static Optional<byte[]> entry(byte[] key) throws Exception {
        // A ledger-local key, stored at its physical key on a composite chain.
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(app() + "state/entry/"
                + HEX.formatHex(layout().physicalKey(key)))).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode node = JSON.readTree(response.body());
        for (String field : List.of("valueHex", "value")) {
            if (node.hasNonNull(field) && !node.get(field).asText().isEmpty()) {
                return Optional.of(HEX.parseHex(node.get(field).asText()));
            }
        }
        if ("ABSENT".equals(node.path("presence").asText())) return Optional.empty();
        throw new IllegalStateException("unexpected state entry response: " + response.body());
    }

    static byte[] query(String path, byte[] params) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("paramsHex", HEX.formatHex(params));
        // The ledger's query path, scoped to the payments component on a composite chain.
        JsonNode node = JSON.readTree(post(app() + "chains/" + need("chain-id") + "/query/" + layout().queryPath(path),
                JSON.writeValueAsBytes(request),
                "application/json"));
        for (String field : List.of("payloadHex", "resultHex", "valueHex")) {
            if (node.has(field)) return HEX.parseHex(node.get(field).asText());
        }
        throw new IllegalStateException("unexpected query response: " + node);
    }

    /**
     * {@code receipt <intentId>} (ADR-059 D14, r28): the receipt from the payments route {@code receipts/{intentId}},
     * an outcome record with its composed proof. The proof is verified here: the record's source (this deployment's,
     * from its key layout: the payments component id on a composite chain, else {@code asset-payments}; never the
     * route's), the intent id, its Merkle path, and the state proof of the block's entry, at the key derived from
     * the record's height (ADR-071 D2).
     *
     * <p>The root it is verified under: when the route names the L1-anchored root and the proof's state height is the
     * live anchor's height on L1, the anchor datum's root, read from L1 ({@code rootL1Matched: true}, {@code root:
     * "anchored"}). Otherwise the root the node names, and the output says so: {@code root: "committed"}, with
     * {@code nodeSaysAnchored: true} when the node called it anchored but L1 did not confirm that height.
     *
     * <p>A receipt that is not indexed prints the route's {@code status} and {@code used}: whether the intent's
     * replay-window marker (ADR-071 D6, {@code ap/rw/intents/m/<intentId>}) is in state; it is swept once a block's
     * time is past the intent's {@code notAfterMs}.
     *
     * <p>Two fields, never conflated: {@code proofValid} is the proof's consistency under the root used (which may be
     * the node's), and {@code verified} is true only when the root was also matched on L1 ({@code verified ==
     * rootL1Matched}). Prints the top-level {@code outcome} from the verified record whenever {@code proofValid};
     * scripts that wait for an intent to apply (usually newer than the latest anchor) check
     * {@code .proofValid == true and .outcome == "ACCEPTED"}, and an anchoring check uses {@code .verified == true}.</p>
     */
    static String receipt(Hash32 intentId) throws Exception {
        JsonNode view = JSON.readTree(get(plugin() + "payments/receipts/" + intentId.hex()));
        ObjectNode out = JSON.createObjectNode();
        out.put("intentId", intentId.hex());
        String source = receiptSource();
        out.put("source", source);
        if (!view.path("found").asBoolean(false)) {
            out.putNull("receipt");
            out.put("status", view.path("status").asText(view.path("error").asText("UNKNOWN")));
            if (view.has("used")) out.put("used", view.path("used").asBoolean());
            return out.toString();
        }
        if (!source.equals(view.path("source").asText())) {
            out.put("proofValid", false);
            out.put("verified", false);
            out.put("rootL1Matched", false);
            out.put("reason", "the route names source '" + view.path("source").asText() + "', this deployment's"
                    + " receipts are '" + source + "'");
            return out.toString();
        }
        JsonNode proofView = view.path("proof");
        List<org.yanoproject.x.framework.api.appchain.effects.EffectProofStep> path = new ArrayList<>();
        for (JsonNode step : proofView.path("merklePath")) {
            path.add(new org.yanoproject.x.framework.api.appchain.effects.EffectProofStep(
                    org.yanoproject.x.framework.api.appchain.effects.EffectProofSide.valueOf(
                            step.path("side").asText()), HEX.parseHex(step.path("siblingHashHex").asText())));
        }
        var proof = new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof(
                HEX.parseHex(proofView.path("recordCborHex").asText()), proofView.path("count").asInt(), path,
                HEX.parseHex(proofView.path("blockEntryCborHex").asText()), proofView.path("stateHeight").asLong(),
                HEX.parseHex(proofView.path("stateRootHex").asText()),
                HEX.parseHex(proofView.path("stateProofWireHex").asText()));
        boolean nodeSaysAnchored = view.path("root").path("kind").asText("committed").equals("anchored");
        byte[] trusted = proof.stateRoot();
        boolean fromL1 = false;
        if (nodeSaysAnchored) {
            // The anchored root must be the one on L1, not only the one the node names.
            var anchored = liveAnchor().anchored();
            out.put("l1AnchorHeight", anchored.height());
            if (anchored.height() == proof.stateHeight()) {
                trusted = anchored.stateRoot().bytes();
                fromL1 = true;
            } else {
                out.put("l1Note", "the node names the anchored root at height " + proof.stateHeight() + ", but the"
                        + " live L1 anchor is at height " + anchored.height()
                        + ": verified under the node's root only");
            }
        }
        var result = org.yanoproject.x.framework.proof.OutcomeProofVerifier.verifyFor(proof,
                org.yanoproject.x.framework.proof.OutcomeProofVerifier.Expected.of(source, intentId.bytes()), trusted,
                COMMITMENT_PROFILE);
        boolean matched = fromL1 && result.valid();
        out.put("proofValid", result.valid());
        out.put("verified", matched);
        out.put("rootL1Matched", matched);
        out.put("root", matched ? "anchored" : "committed");
        out.put("nodeSaysAnchored", nodeSaysAnchored);
        out.put("rootHeight", proof.stateHeight());
        out.put("stateRoot", HEX.formatHex(trusted));
        if (!result.valid()) {
            out.put("reason", result.reason());
            return out.toString();
        }
        // The outcome shown is the verified record's, never the route's view.
        PaymentsRecords.ReceiptV1 receipt = PaymentsRecords.ReceiptV1.decode(result.record().orElseThrow().body());
        if (!receipt.intentId().equals(intentId)) {
            out.put("proofValid", false);
            out.put("verified", false);
            out.put("rootL1Matched", false);
            out.put("root", "committed");
            out.put("reason", "the verified record is another intent's receipt");
            return out.toString();
        }
        out.put("action", receipt.action());
        out.put("outcome", receipt.outcome().name());
        out.put("reason", receipt.reason());
        out.put("amount", receipt.amount().toString());
        out.put("height", receipt.height());
        return out.toString();
    }

    /** The receipts' outcome source of this deployment: the payments component id, else the ledger's machine id. */
    static String receiptSource() {
        return Optional.ofNullable(state.getProperty("component-id")).orElse(AssetPaymentsContract.STATE_MACHINE_ID);
    }

    static ObjectNode claimJson(Hash32 claimId) throws Exception {
        Optional<SettlementQueries.ClaimView> view = SettlementQueries.decodeClaim(claimId,
                query(SettlementQueries.CLAIM, claimId.bytes()));
        ObjectNode out = JSON.createObjectNode();
        out.put("claimId", claimId.hex());
        if (view.isEmpty()) return out;
        ClaimLeafV1 leaf = view.get().leaf();
        out.put("vault", leaf.vaultId().equals(vaultId(0)) ? 0 : leaf.vaultId().equals(vaultId(1)) ? 1 : -1);
        out.put("vaultId", leaf.vaultId().hex());
        out.put("shard", claimId.bytes()[31] & 0x0f);
        out.put("kind", leaf.kind().name());
        out.put("value", leaf.value().toString());
        out.put("vaultLovelace", leaf.vaultLovelace().toString());
        out.put("recipient", HEX.formatHex(leaf.recipient()));
        out.put("reservedHeight", leaf.reservedHeight());
        out.put("reservedAtMs", leaf.reservedAtMs());
        out.put("status", view.get().status().status().name());
        view.get().status().resolvedTxId().ifPresent(tx -> out.put("resolvedTx", tx.hex()));
        out.put("resolvedHeight", view.get().status().resolvedHeight());
        return out;
    }

    static String claim(Hash32 claimId) throws Exception {
        return claimJson(claimId).toString();
    }

    static List<ObjectNode> claims() throws Exception {
        long count = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
        List<ObjectNode> out = new ArrayList<>();
        for (long i = 0; i < count; i++) {
            byte[] id = query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i));
            ObjectNode claim = claimJson(Hash32.of(id));
            claim.put("sequence", i);
            out.add(claim);
        }
        return out;
    }

    static String balance(String user, int v) throws Exception {
        AssetAccounts keys = new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public void put(byte[] key, byte[] value) { }
            @Override public void delete(byte[] key) { }
        });
        Optional<byte[]> bytes = entry(keys.exitLeafKey(vaultId(v), accountId(user)));
        ObjectNode out = JSON.createObjectNode();
        out.put("user", user);
        out.put("vault", v);
        if (bytes.isPresent()) {
            ExitLeafV1 leaf = ExitLeafV1.decode(bytes.get());
            out.put("amount", leaf.amount().toString());
            out.put("vaultLovelace", leaf.vaultLovelace().toString());
        } else {
            out.put("amount", "0");
            out.put("vaultLovelace", "0");
        }
        return out.toString();
    }

    static String depositRecord(int v, String tx, int index) throws Exception {
        Hash32 depositId = GatewayIds.depositId(vaultId(v), Hash32.ofHex(tx), index);
        byte[] response = query(SettlementQueries.DEPOSIT, depositId.bytes());
        Optional<DepositRecordV1> record = SettlementQueries.decodeDeposit(depositId, response);
        ObjectNode out = JSON.createObjectNode();
        out.put("depositId", depositId.hex());
        record.ifPresent(r -> {
            out.put("status", r.status().name());
            out.put("reason", r.reason().name());
            out.put("shape", r.shape().name());
            out.put("slot", r.slot());
            out.put("height", r.height());
            out.put("creditedAmount", r.creditedAmount().toString());
            out.put("creditedLovelace", r.creditedLovelace().toString());
        });
        return out.toString();
    }

    // ------------------------------------------------------------------ published state (ADR-059 D8g §7, r28)

    /**
     * {@code publication fetch|verify|cleanup|self-test} (ADR-059 D8g §7, design §3.4-§3.5): the published change
     * sets and checkpoints of a {@code published} chain, located through the label-7015 pointers on the L1 anchor
     * thread and checked against L1 byte for byte. Stores: {@code --store file:<dir>}, {@code --store http(s)://<base>/}
     * (GET base + key), {@code --store ipfs:<gatewayUrl>} (GET gateway/ipfs/&lt;cid&gt;), repeatable; default
     * {@code GW_PUBLICATION_STORES} (comma-separated). The pointers come from the transaction CBOR
     * ({@code txs/{h}/cbor}) or metadata ({@code txs/{h}/metadata/cbor}) of {@code GW_INDEXER} (default {@code GW_L1}).
     * {@code verify} and {@code fetch} exit with status 1 when the rebuild does not verify.
     */
    static void publication(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("publication fetch|verify|cleanup|self-test");
        Map<String, String> flags = new LinkedHashMap<>();
        List<String> stores = new ArrayList<>();
        List<String> positional = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--yes" -> flags.put("yes", "true");
                case "--store" -> stores.add(args[++i]);
                case "--keep-checkpoints", "--min-retrievable", "--checkpoint-interval" -> flags.put(arg, args[++i]);
                default -> {
                    if (arg.startsWith("--")) throw new IllegalArgumentException("unknown flag " + arg);
                    positional.add(arg);
                }
            }
        }
        if (args[0].equals("self-test")) {
            publicationSelfTest();
            return;
        }
        if (stores.isEmpty()) {
            for (String spec : System.getenv().getOrDefault("GW_PUBLICATION_STORES", "").split(",")) {
                if (!spec.isBlank()) stores.add(spec.trim());
            }
        }
        switch (args[0]) {
            case "fetch" -> {
                if (positional.isEmpty()) throw new IllegalArgumentException("publication fetch <dir> --store ...");
                ObjectNode out = publicationFetch(livePubContext(flags), Path.of(positional.getFirst()),
                        pubStores(stores));
                System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out));
                if (!out.path("verify").path("verified").asBoolean(false)) System.exit(1);
            }
            case "verify" -> {
                if (!positional.isEmpty()) stores.addFirst("file:" + positional.getFirst());
                PubContext ctx = livePubContext(flags);
                ObjectNode out = publicationVerify(ctx, pubStores(stores), publicationTarget(ctx));
                System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out));
                if (!out.path("verified").asBoolean(false)) System.exit(1);
            }
            case "cleanup" -> System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(
                    publicationCleanup(livePubContext(flags), pubStores(stores), flags)));
            default -> throw new IllegalArgumentException("publication fetch|verify|cleanup|self-test");
        }
    }

    /** One anchor output on the thread, newest first: the tx that made it, its datum's height and root, its pointer. */
    record Advance(long height, byte[] root, Optional<PublicationPointerV1> pointer, String txHash, long blockTimeMs) {
    }

    /**
     * A checkpoint attested on L1: its root, the newest height of an advance that produced it (a root can recur), the
     * attestation, and the L1 time and tx of the earliest advance that attested it.
     */
    record Attested(byte[] root, long height, PublicationPointerV1.Attestation attestation, long attestedAtMs,
                    String attestTx) {
    }

    /** A change set named by a pointer: from {@code baseRoot} to {@code root}, produced at {@code height}. */
    record ChangeSetRef(byte[] baseRoot, byte[] root, long height, PublicationPointerV1 pointer) {
    }

    /** L1 as the publication commands read it: the live chain in service, a synthetic one in the self-test. */
    interface PubL1 {
        /** The anchor thread, newest first, back to the height-0 bootstrap. */
        List<Advance> thread() throws Exception;

        /** The exit-mode thread's mode, read now. */
        UserExits.Mode mode() throws Exception;

        /** The L1 tip's time: the 7-day rule's clock, so a time-advanced devnet's L1 time counts. */
        long tipTimeMs() throws Exception;

        /**
         * The L1 time at which {@code txHash}'s block reached the deployment's stability depth (the time of the block
         * {@code depth} blocks after it); empty while it has not.
         */
        OptionalLong stableAtMs(String txHash) throws Exception;
    }

    /**
     * What the publication commands run with: the chain identity, {@code K}, L1, where scratch files go, whether
     * rebuilds use a scratch-backed node store and disclosed index (production sizes) or memory (the self-test), and
     * how many deletions cleanup makes between two reads of the exit-mode thread.
     */
    record PubContext(PublicationIdentity identity, long k, PubL1 l1, Path scratchParent, boolean scratchStores,
                      int recheckEvery) {
        com.bloxbean.cardano.vds.core.api.NodeStore nodeStore(Path scratch) throws IOException {
            return scratchStores ? new FileNodeStore(Files.createTempDirectory(scratch, "nodes-"))
                    : new PrehashedTrie.MemoryNodeStore();
        }

        CountingDisclosed disclosed(Path scratch) throws IOException {
            return scratchStores ? new FileDisclosed(Files.createTempDirectory(scratch, "disclosed-"))
                    : new MemoryDisclosed();
        }
    }

    /** The live chain: this deployment's L1 and its stability depth. */
    static PubContext livePubContext(Map<String, String> flags) {
        return new PubContext(publicationIdentity(), checkpointInterval(flags), LIVE_PUB_L1, dir, true, 8);
    }

    static final PubL1 LIVE_PUB_L1 = new PubL1() {
        @Override public List<Advance> thread() throws Exception {
            return anchorThread();
        }

        @Override public UserExits.Mode mode() throws Exception {
            return UserExits.mode(exitModeThread());
        }

        @Override public long tipTimeMs() throws Exception {
            return l1TipTimeMs();
        }

        @Override public OptionalLong stableAtMs(String txHash) throws Exception {
            long height = JSON.readTree(get(l1() + "txs/" + txHash)).path("block_height").asLong(-1);
            if (height < 0) throw new IllegalStateException("the L1 node does not report the block of " + txHash);
            long depth = Long.parseLong(need("stability-depth"));
            HttpResponse<String> block = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "blocks/"
                    + (height + depth))).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (block.statusCode() == 404) return OptionalLong.empty();
            if (block.statusCode() != 200) {
                throw new IllegalStateException("the L1 node's block " + (height + depth) + ": HTTP "
                        + block.statusCode());
            }
            long time = JSON.readTree(block.body()).path("time").asLong(-1);
            if (time < 0) throw new IllegalStateException("the L1 node does not report block times");
            return OptionalLong.of(time < 100_000_000_000L ? time * 1_000 : time);
        }
    };

    /** A content-addressed node store in files under a scratch directory, for production-sized rebuilds. */
    static final class FileNodeStore implements com.bloxbean.cardano.vds.core.api.NodeStore {
        private final Path root;

        FileNodeStore(Path root) {
            this.root = root;
        }

        private Path file(byte[] hash) {
            String hex = HEX.formatHex(hash);
            return root.resolve(hex.length() >= 2 ? hex.substring(0, 2) : "00").resolve(hex);
        }

        @Override public byte[] get(byte[] hash) {
            try {
                Path file = file(hash);
                return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override public void put(byte[] hash, byte[] node) {
            try {
                Path file = file(hash);
                if (Files.isRegularFile(file)) return;
                Files.createDirectories(file.getParent());
                Files.write(file, node);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override public void delete(byte[] hash) {
            try {
                Files.deleteIfExists(file(hash));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** The disclosed entries of a rebuild, with their count. */
    interface CountingDisclosed extends DisclosedValues {
        long size();
    }

    static final class MemoryDisclosed implements CountingDisclosed {
        private final DisclosedValues.InMemory values = DisclosedValues.inMemory();

        @Override public void put(byte[] path, byte[] key, byte[] value) { values.put(path, key, value); }
        @Override public void remove(byte[] path) { values.remove(path); }
        @Override public void clear() { values.clear(); }
        @Override public long size() { return values.size(); }
    }

    /** The disclosed entries in files keyed by their path under a scratch directory, for production sizes. */
    static final class FileDisclosed implements CountingDisclosed {
        private final Path root;
        private long size;

        FileDisclosed(Path root) {
            this.root = root;
        }

        private Path file(byte[] path) {
            String hex = HEX.formatHex(path);
            return root.resolve(hex.substring(0, 2)).resolve(hex);
        }

        @Override public void put(byte[] path, byte[] key, byte[] value) {
            try {
                Path file = file(path);
                if (!Files.exists(file)) size++;
                Files.createDirectories(file.getParent());
                Files.write(file, cat(java.nio.ByteBuffer.allocate(4).putInt(key.length).array(), key, value));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override public void remove(byte[] path) {
            try {
                if (Files.deleteIfExists(file(path))) size--;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override public void clear() {
            deleteTree(root);
            try {
                Files.createDirectories(root);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            size = 0;
        }

        @Override public long size() {
            return size;
        }
    }

    /** A store this tool reads (and, for {@code file:}, deletes from). */
    interface PubStore {
        String spec();

        String type();

        /**
         * The store's canonical identity: the real path of a file store, the normalized URL of a remote one. Two
         * specs naming the same store (a symlink, {@code ./}, a default port) have one identity and count once.
         */
        String identity();

        /** The object at {@code key}, or under one of {@code cids}; empty when this store does not have it. */
        Optional<InputStream> open(String key, List<byte[]> cids) throws IOException;

        default boolean deletes() {
            return false;
        }

        /** Deletes {@code key}; true when something was deleted. */
        default boolean delete(String key) throws IOException {
            throw new UnsupportedOperationException("deleting from " + type() + " stores is not supported yet");
        }
    }

    static List<PubStore> pubStores(List<String> specs) {
        if (specs.isEmpty()) {
            throw new IllegalArgumentException("name at least one store: --store file:<dir> | http(s)://<base>/ |"
                    + " ipfs:<gatewayUrl> (or GW_PUBLICATION_STORES)");
        }
        List<PubStore> out = new ArrayList<>();
        for (String spec : specs) out.add(pubStore(spec));
        return out;
    }

    /** The real path of a directory (symlinks resolved), or its absolute normal form when it does not exist. */
    static String fileIdentity(Path root) {
        try {
            return "file:" + root.toRealPath();
        } catch (IOException missing) {
            return "file:" + root.toAbsolutePath().normalize();
        }
    }

    /** A URL with its scheme and host lower-cased, a default port dropped, its path normalized and ending in '/'. */
    static String normalizedUrl(String url) {
        URI uri = URI.create(url.trim()).normalize();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
        int port = uri.getPort();
        if (("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) port = -1;
        String path = uri.getPath() == null || uri.getPath().isEmpty() ? "/" : uri.getPath();
        path = path.replaceAll("/{2,}", "/");
        if (!path.endsWith("/")) path += "/";
        return scheme + "://" + host + (port == -1 ? "" : ":" + port) + path;
    }

    static PubStore pubStore(String spec) {
        if (spec.startsWith("file:")) {
            Path root = Path.of(spec.substring("file:".length()));
            return new PubStore() {
                @Override public String spec() { return spec; }
                @Override public String type() { return "file"; }
                @Override public String identity() { return fileIdentity(root); }
                @Override public Optional<InputStream> open(String key, List<byte[]> cids) throws IOException {
                    Path file = root.resolve(key).normalize();
                    if (!file.startsWith(root.normalize())) throw new IOException("key escapes the store: " + key);
                    return Files.isRegularFile(file) ? Optional.of(Files.newInputStream(file)) : Optional.empty();
                }
                @Override public boolean deletes() { return true; }
                @Override public boolean delete(String key) throws IOException {
                    Path file = root.resolve(key).normalize();
                    if (!file.startsWith(root.normalize())) throw new IOException("key escapes the store: " + key);
                    return Files.deleteIfExists(file);
                }
            };
        }
        if (spec.startsWith("http://") || spec.startsWith("https://")) {
            String base = spec.endsWith("/") ? spec : spec + "/";
            return new PubStore() {
                @Override public String spec() { return spec; }
                @Override public String type() { return "http"; }
                @Override public String identity() { return normalizedUrl(base); }
                @Override public Optional<InputStream> open(String key, List<byte[]> cids) throws IOException {
                    return httpStream(base + key);
                }
            };
        }
        if (spec.startsWith("ipfs:")) {
            String gateway = spec.substring("ipfs:".length());
            String base = (gateway.endsWith("/") ? gateway : gateway + "/") + "ipfs/";
            return new PubStore() {
                @Override public String spec() { return spec; }
                @Override public String type() { return "ipfs"; }
                @Override public String identity() { return "ipfs:" + normalizedUrl(gateway); }
                @Override public Optional<InputStream> open(String key, List<byte[]> cids) throws IOException {
                    for (byte[] cid : cids) {
                        Optional<InputStream> found = httpStream(base + UnixFsCid.toText(cid));
                        if (found.isPresent()) return found;
                    }
                    return Optional.empty();
                }
            };
        }
        if (spec.startsWith("s3:")) {
            throw new IllegalArgumentException("s3 stores: read them through their HTTP read URL (--store"
                    + " https://<bucket-endpoint>/); deleting from s3 stores is not supported yet");
        }
        throw new IllegalArgumentException("unknown store " + spec + ": file:<dir>, http(s)://<base>/ or"
                + " ipfs:<gatewayUrl>");
    }

    static Optional<InputStream> httpStream(String url) throws IOException {
        try {
            HttpResponse<InputStream> response = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(10)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() == 200) return Optional.of(response.body());
            response.body().close();
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", interrupted);
        }
    }

    /**
     * Downloads {@code key} (or one of {@code cids}) from {@code store} into a scratch file and returns it only when
     * its blake2b-256 and size are the ones L1 names; the caller deletes the file.
     */
    static Optional<Path> fetchVerified(PubStore store, String key, List<byte[]> cids, long size, byte[] hash,
                                        Path scratch) {
        Path file = null;
        try {
            Optional<InputStream> opened = store.open(key, cids);
            if (opened.isEmpty()) return Optional.empty();
            file = Files.createTempFile(scratch, "object-", ".ysnap");
            ObjectDigest digest;
            try (InputStream in = opened.get(); java.io.OutputStream out = Files.newOutputStream(file)) {
                ObjectDigest.Digester digester = new ObjectDigest.Digester(out);
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    if (digester.size() + read > size) return deleteAndEmpty(file);
                    digester.write(buffer, 0, read);
                }
                digest = digester.digest();
            }
            if (digest.size() == size && Arrays.equals(digest.contentHash(), hash)) return Optional.of(file);
            return deleteAndEmpty(file);
        } catch (IOException | RuntimeException unavailable) {
            if (file != null) deleteAndEmpty(file);
            return Optional.empty();
        }
    }

    static Optional<Path> deleteAndEmpty(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // a scratch file
        }
        return Optional.empty();
    }

    /** The publication identity this deployment's anchor datum carries. */
    static PublicationIdentity publicationIdentity() {
        return new PublicationIdentity(need("chain-id"), HEX.parseHex(chainGenesis()), anchorApplication(),
                COMMITMENT_PROFILE, HEX.parseHex(FPRINT));
    }

    /**
     * {@code K}, the chain's genesis {@code checkpoint-interval-blocks}: the flag, else the domain API's trust view
     * ({@code info.trust.dataAvailability.checkpointIntervalBlocks}), else the default 86,400.
     */
    static long checkpointInterval(Map<String, String> flags) {
        if (flags.containsKey("--checkpoint-interval")) return Long.parseLong(flags.get("--checkpoint-interval"));
        try {
            JsonNode k = JSON.readTree(get(plugin() + "payments/info")).path("trust").path("dataAvailability")
                    .path("checkpointIntervalBlocks");
            if (k.canConvertToLong() && k.asLong() >= 1) return k.asLong();
        } catch (Exception offline) {
            // The node is down: the flag or the default.
        }
        return 86_400;
    }

    /** The most anchor outputs one walk follows back. */
    static final int MAX_THREAD_STEPS = 1_000_000;

    /**
     * The anchor thread on L1, newest first, from the live anchor back to the height-0 bootstrap: each output's
     * accepted v2 datum, and the pointer (label 7015) of the transaction that created it.
     */
    static List<Advance> anchorThread() throws Exception {
        LiveAnchor live = liveAnchor();
        AssetId thread = AssetId.of(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")));
        byte[] genesis = HEX.parseHex(chainGenesis());
        List<Advance> out = new ArrayList<>();
        ResolvedOutput current = live.output();
        var datum = live.anchored();
        for (int i = 0; i < MAX_THREAD_STEPS; i++) {
            String tx = current.outpoint().txIdHex();
            out.add(new Advance(datum.height(), datum.stateRoot().bytes(), pointerOf(tx), tx, blockTimeMs(tx)));
            if (datum.height() == 0) return out;
            JsonNode utxos = JSON.readTree(get(l1() + "txs/" + tx + "/utxos"));
            ResolvedOutput previous = null;
            for (JsonNode input : utxos.path("inputs")) {
                ResolvedOutput in = resolved(input);
                if (in.quantityOf(thread).equals(BigInteger.ONE) && in.inlineDatum().isPresent()) previous = in;
            }
            if (previous == null) {
                throw new IllegalStateException("the anchor thread ends at tx " + tx + " (height " + datum.height()
                        + ") before a height-0 bootstrap");
            }
            datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(previous.inlineDatum().get(),
                    genesis, ascii(anchorApplication()), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT))
                    .orElseThrow(() -> new IllegalStateException("an older anchor output on the thread has no"
                            + " accepted v2 datum"));
            current = previous;
        }
        throw new IllegalStateException("the anchor thread is longer than " + MAX_THREAD_STEPS + " outputs");
    }

    /** A transaction's L1 block time in ms ({@code txs/{h}} {@code block_time}, seconds in Blockfrost's form). */
    static long blockTimeMs(String txHash) throws Exception {
        long time = JSON.readTree(get(l1() + "txs/" + txHash)).path("block_time").asLong(-1);
        if (time < 0) throw new IllegalStateException("the L1 node does not report the block time of " + txHash);
        return time < 100_000_000_000L ? time * 1_000 : time;
    }

    /** The L1 tip's time in ms ({@code blocks/latest}): the 7-day rule's clock, so a devnet's L1 time counts. */
    static long l1TipTimeMs() throws Exception {
        long time = JSON.readTree(get(l1() + "blocks/latest")).path("time").asLong(-1);
        if (time < 0) throw new IllegalStateException("the L1 node does not report its tip's time");
        return time < 100_000_000_000L ? time * 1_000 : time;
    }

    /**
     * The label-7015 pointer of a transaction: from its CBOR ({@code txs/{h}/cbor}; the auxiliary data must hold
     * exactly the pointer), else from its metadata ({@code txs/{h}/metadata/cbor}); empty when it carries none.
     */
    static Optional<PublicationPointerV1> pointerOf(String txHash) throws Exception {
        String base = System.getenv().getOrDefault("GW_INDEXER", l1());
        base = base.endsWith("/") ? base : base + "/";
        HttpResponse<String> cbor = HTTP.send(HttpRequest.newBuilder(URI.create(base + "txs/" + txHash + "/cbor"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        if (cbor.statusCode() == 200) {
            Optional<byte[]> aux = auxiliaryData(HEX.parseHex(JSON.readTree(cbor.body()).path("cbor").asText()));
            if (aux.isEmpty()) return Optional.empty();
            try {
                return Optional.of(PublicationPointerV1.decodeAuxiliaryData(aux.get()));
            } catch (IllegalArgumentException notAPointer) {
                System.err.println("tx " + txHash + ": its auxiliary data is not exactly a publication pointer ("
                        + notAPointer.getMessage() + "); read as no pointer");
                return Optional.empty();
            }
        }
        HttpResponse<String> metadata = HTTP.send(HttpRequest.newBuilder(URI.create(base + "txs/" + txHash
                + "/metadata/cbor")).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (metadata.statusCode() == 404 && cbor.statusCode() == 404) {
            // Blockfrost answers 404 for a transaction without metadata only when the tx route itself exists.
            throw new IllegalStateException("the L1 API at " + base + " serves neither txs/{h}/cbor nor"
                    + " txs/{h}/metadata/cbor for " + txHash + ": set GW_INDEXER to a Blockfrost-compatible API that"
                    + " does (Blockfrost, or Yaci Store with transaction CBOR saved)");
        }
        if (metadata.statusCode() != 200) {
            throw new IllegalStateException("the L1 API's metadata of " + txHash + ": HTTP " + metadata.statusCode());
        }
        try {
            return pointerFromMetadata(JSON.readTree(metadata.body()));
        } catch (IllegalArgumentException notAPointer) {
            System.err.println("tx " + txHash + ": its metadata is not exactly a publication pointer ("
                    + notAPointer.getMessage() + "); read as no pointer");
            return Optional.empty();
        }
    }

    /**
     * The pointer in a metadata answer ({@code txs/{h}/metadata/cbor}: one entry per label, each with its CBOR in
     * {@code metadata}, or {@code cbor_metadata} with a {@code \\x} prefix): empty when no entry has label 7015;
     * refused when any other label is present or a label repeats, since the auxiliary data must hold exactly the
     * pointer. The entry's CBOR is either the whole map {@code {7015: pointer}} or the pointer metadatum alone; either
     * way it is decoded as the auxiliary data {@code {7015: pointer}} by {@code decodeAuxiliaryData}, strictly.
     */
    static Optional<PublicationPointerV1> pointerFromMetadata(JsonNode entries) {
        if (!entries.isArray()) throw new IllegalArgumentException("the metadata answer is not a list");
        String label = Long.toString(PublicationPointerV1.LABEL);
        Set<String> labels = new java.util.TreeSet<>();
        JsonNode found = null;
        for (JsonNode entry : entries) {
            String entryLabel = entry.path("label").asText("");
            if (!labels.add(entryLabel)) throw new IllegalArgumentException("label " + entryLabel + " repeats");
            if (entryLabel.equals(label)) found = entry;
        }
        if (found == null) return Optional.empty();
        if (labels.size() != 1) {
            throw new IllegalArgumentException("labels " + labels + ": the auxiliary data holds more than label 7015");
        }
        String hex = found.path("metadata").isTextual() ? found.path("metadata").asText()
                : found.path("cbor_metadata").asText("");
        if (hex.startsWith("\\x")) hex = hex.substring(2);
        byte[] bytes = HEX.parseHex(hex);
        byte[] wrapped = {(byte) 0xa1, 0x19, 0x1b, 0x67};
        boolean whole = bytes.length > wrapped.length && Arrays.equals(bytes, 0, wrapped.length, wrapped, 0,
                wrapped.length);
        return Optional.of(PublicationPointerV1.decodeAuxiliaryData(whole ? bytes : cat(wrapped, bytes)));
    }

    /** The raw auxiliary data of a transaction's CBOR, by span; empty when it is absent or null. */
    static Optional<byte[]> auxiliaryData(byte[] tx) {
        int initial = tx[0] & 0xff;
        if (initial >>> 5 != 4) throw new IllegalArgumentException("a transaction is a CBOR array");
        int count;
        int position;
        if ((initial & 0x1f) == 31) {
            count = -1;
            position = 1;
        } else {
            long[] head = cborHead(tx, 0);
            count = (int) head[0];
            position = (int) head[1];
        }
        List<int[]> spans = new ArrayList<>();
        while (count < 0 ? (tx[position] & 0xff) != 0xff : spans.size() < count) {
            int end = cborEnd(tx, position);
            spans.add(new int[] {position, end});
            position = end;
        }
        int index = spans.size() >= 4 ? 3 : 2;
        if (spans.size() <= index) return Optional.empty();
        int[] span = spans.get(index);
        if ((tx[span[0]] & 0xff) == 0xf6) return Optional.empty();
        return Optional.of(Arrays.copyOfRange(tx, span[0], span[1]));
    }

    /** {@code [argument, offset after the head]} of the definite head at {@code offset}. */
    static long[] cborHead(byte[] bytes, int offset) {
        int info = bytes[offset] & 0x1f;
        int position = offset + 1;
        if (info < 24) return new long[] {info, position};
        if (info > 27) throw new IllegalArgumentException("unsupported CBOR head");
        int size = 1 << (info - 24);
        long value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | (bytes[position + i] & 0xff);
        return new long[] {value, position + size};
    }

    /** The offset just past the CBOR item at {@code offset} (definite and indefinite lengths). */
    static int cborEnd(byte[] bytes, int offset) {
        int initial = bytes[offset] & 0xff;
        int major = initial >>> 5;
        if ((initial & 0x1f) == 31) {
            if (major < 2 || major > 5) throw new IllegalArgumentException("invalid indefinite CBOR item");
            int position = offset + 1;
            while ((bytes[position] & 0xff) != 0xff) position = cborEnd(bytes, position);
            return position + 1;
        }
        long[] head = cborHead(bytes, offset);
        int position = (int) head[1];
        return switch (major) {
            case 0, 1, 7 -> position;
            case 2, 3 -> Math.toIntExact(position + head[0]);
            case 4, 5 -> {
                long items = major == 5 ? 2 * head[0] : head[0];
                for (long i = 0; i < items; i++) position = cborEnd(bytes, position);
                yield position;
            }
            default -> cborEnd(bytes, position); // a tag
        };
    }

    /** The checkpoint height rule (design §3.3): the advance from {@code spent} to {@code produced} makes one. */
    static boolean checkpointRoot(long spent, long produced, long k) {
        return produced / k > spent / k;
    }

    /** Every change set the thread's pointers name, newest first. */
    static List<ChangeSetRef> changeSets(List<Advance> thread) {
        List<ChangeSetRef> out = new ArrayList<>();
        for (Advance advance : thread) {
            advance.pointer().ifPresent(pointer -> out.add(new ChangeSetRef(pointer.baseRoot(), advance.root(),
                    advance.height(), pointer)));
        }
        return out;
    }

    /**
     * The attested checkpoints of the thread (newest first): roots that a later advance's pointer attests and that
     * are checkpoint roots by the height rule, each with the L1 time of its earliest attestation.
     */
    static List<Attested> attested(List<Advance> thread, long k) {
        Map<String, Attested> byRoot = new LinkedHashMap<>();
        for (int i = 0; i < thread.size(); i++) {
            Advance attesting = thread.get(i);
            if (attesting.pointer().isEmpty() || attesting.pointer().get().attestation().isEmpty()) continue;
            PublicationPointerV1.Attestation attestation = attesting.pointer().get().attestation().get();
            // The advance that produced the attested root: older than the attesting one, with a pointer.
            for (int j = i + 1; j + 1 < thread.size(); j++) {
                Advance producer = thread.get(j);
                if (producer.pointer().isEmpty() || !Arrays.equals(producer.root(), attestation.root())) continue;
                if (checkpointRoot(thread.get(j + 1).height(), producer.height(), k)) {
                    // A root can recur (one object per root): keep its newest height, and, iterating newest first,
                    // the earliest attestation of it (a later write is an older one).
                    String hex = HEX.formatHex(producer.root());
                    Attested previous = byRoot.get(hex);
                    long height = previous == null ? producer.height() : Math.max(previous.height(), producer.height());
                    byRoot.put(hex, new Attested(producer.root(), height, attestation, attesting.blockTimeMs(),
                            attesting.txHash()));
                }
                break;
            }
        }
        List<Attested> out = new ArrayList<>(byRoot.values());
        out.sort((a, b) -> Long.compare(b.height(), a.height()));
        return out;
    }

    /** Seven days: how long the newest kept checkpoint must have been L1-stable before cleanup deletes anything. */
    static final long CLEANUP_STABLE_MS = 7 * DAY;

    /**
     * What cleanup may delete (design §3.5), or why it refuses: never in exit mode; {@code keep >= 2};
     * {@code minRetrievable >= 1}; the newest {@code keep} attested checkpoints exist, each verified from at least
     * {@code minRetrievable} distinct stores (by canonical identity); the newest kept one's earliest attestation has
     * been L1-stable (past the stability depth) for seven days. Then only the checkpoints at roots older than the
     * oldest kept one, and the change sets whose root precedes it.
     *
     * @param verifiedStores per checkpoint root (hex), how many distinct stores served it verified
     * @param stableAtMs     per attesting tx, the L1 time its block reached the stability depth (absent: not yet)
     */
    record CleanupPlan(List<Attested> kept, List<byte[]> deleteCheckpointRoots, List<ChangeSetRef> deleteChangeSets,
                       String refusal) {
    }

    static CleanupPlan cleanupPlan(List<Advance> thread, List<Attested> attested, int keep, int minRetrievable,
                                   Map<String, Integer> verifiedStores, Map<String, Long> stableAtMs, long nowMs,
                                   boolean exitMode) {
        if (exitMode) return refused("the domain is in exit mode (on L1): cleanup never runs in exit mode");
        if (keep < 2) return refused("--keep-checkpoints must be at least 2");
        if (minRetrievable < 1) return refused("--min-retrievable must be at least 1");
        if (attested.size() < keep) {
            return refused("only " + attested.size() + " attested checkpoint(s) on L1, fewer than the " + keep
                    + " to keep: nothing older to delete");
        }
        List<Attested> kept = attested.subList(0, keep);
        for (Attested checkpoint : kept) {
            int served = verifiedStores.getOrDefault(HEX.formatHex(checkpoint.root()), 0);
            if (served < minRetrievable) {
                return new CleanupPlan(kept, List.of(), List.of(), "the kept checkpoint at height "
                        + checkpoint.height() + " verified from " + served + " distinct store(s), fewer than"
                        + " --min-retrievable " + minRetrievable);
            }
        }
        Attested newest = kept.getFirst();
        Long stable = stableAtMs.get(newest.attestTx());
        if (stable == null) {
            return new CleanupPlan(kept, List.of(), List.of(), "the newest kept checkpoint's attestation (height "
                    + newest.height() + ", tx " + newest.attestTx() + ") has not reached the L1 stability depth");
        }
        if (nowMs - stable < CLEANUP_STABLE_MS) {
            return new CleanupPlan(kept, List.of(), List.of(), "the newest kept checkpoint (height " + newest.height()
                    + ") has been L1-stable for " + (nowMs - stable) / HOUR + " h, less than 7 days");
        }
        long floor = kept.getLast().height();
        Set<String> keptRoots = new HashSet<>();
        kept.forEach(checkpoint -> keptRoots.add(HEX.formatHex(checkpoint.root())));
        Map<String, byte[]> roots = new LinkedHashMap<>();
        for (Advance advance : thread) {
            String hex = HEX.formatHex(advance.root());
            if (advance.height() < floor && !isZero(advance.root()) && !keptRoots.contains(hex)) {
                roots.putIfAbsent(hex, advance.root());
            }
        }
        List<ChangeSetRef> sets = new ArrayList<>();
        for (ChangeSetRef set : changeSets(thread)) {
            if (set.height() < floor && !keptRoots.contains(HEX.formatHex(set.root()))) sets.add(set);
        }
        return new CleanupPlan(kept, List.copyOf(roots.values()), sets, null);
    }

    /**
     * The object keys a plan deletes: the manifests of the deleted checkpoint roots and the deleted change sets, minus
     * every key the retained suffix needs. A change set's key names only its base and root, so a transition that
     * recurs ({@code A→B} before and after the oldest kept checkpoint) is one file the suffix still needs; a
     * checkpoint's key names only its root. Parts are matched by their checkpoint prefix in {@link #partKeys}.
     */
    static List<String> cleanupKeys(PublicationIdentity identity, CleanupPlan plan, List<Advance> thread) {
        long floor = plan.kept().getLast().height();
        Set<String> needed = new HashSet<>();
        for (ChangeSetRef set : changeSets(thread)) {
            if (set.height() >= floor) needed.add(PublicationKeys.changeSet(identity, set.baseRoot(), set.root()));
        }
        for (Attested kept : plan.kept()) needed.add(PublicationKeys.manifest(identity, kept.root()));
        List<String> keys = new ArrayList<>();
        for (byte[] root : plan.deleteCheckpointRoots()) {
            String key = PublicationKeys.manifest(identity, root);
            if (!needed.contains(key) && !keys.contains(key)) keys.add(key);
        }
        for (ChangeSetRef set : plan.deleteChangeSets()) {
            String key = PublicationKeys.changeSet(identity, set.baseRoot(), set.root());
            if (!needed.contains(key) && !keys.contains(key)) keys.add(key);
        }
        return keys;
    }

    /** The part files a file store holds next to each manifest key that cleanup deletes. */
    static List<String> partKeys(List<PubStore> stores, List<String> manifestKeys) throws IOException {
        List<String> out = new ArrayList<>();
        for (String manifestKey : manifestKeys) {
            if (!manifestKey.endsWith("manifest.ysnap")) continue;
            String prefix = manifestKey.substring(0, manifestKey.length() - "manifest.ysnap".length());
            for (PubStore store : stores) {
                if (!store.type().equals("file")) continue;
                Path partDir = Path.of(store.spec().substring("file:".length())).resolve(prefix);
                if (!Files.isDirectory(partDir)) continue;
                try (var files = Files.list(partDir)) {
                    files.map(file -> file.getFileName().toString()).filter(name -> name.matches("part-[0-9]+\\.ysnap"))
                            .sorted().forEach(name -> {
                                if (!out.contains(prefix + name)) out.add(prefix + name);
                            });
                }
            }
        }
        return out;
    }

    static CleanupPlan refused(String reason) {
        return new CleanupPlan(List.of(), List.of(), List.of(), reason);
    }

    static boolean isZero(byte[] root) {
        for (byte value : root) if (value != 0) return false;
        return true;
    }

    /**
     * Verifies one attested checkpoint from one store alone: the manifest's bytes against the attestation, its
     * identity and root, every part's bytes against the manifest, and the parts' trie root. Null when it verifies,
     * else the reason.
     */
    static String verifyCheckpoint(PubContext ctx, PubStore store, Attested checkpoint, Path scratch)
            throws IOException {
        PublicationIdentity identity = ctx.identity();
        PublicationPointerV1.Attestation attestation = checkpoint.attestation();
        Optional<Path> manifestFile = fetchVerified(store, PublicationKeys.manifest(identity, checkpoint.root()),
                List.of(attestation.manifestCid()), attestation.manifestSize(), attestation.manifestHash(), scratch);
        if (manifestFile.isEmpty()) return "the manifest is missing or its bytes differ from the L1 attestation";
        CheckpointManifest manifest;
        try {
            manifest = CheckpointManifest.decode(Files.readAllBytes(manifestFile.get()));
        } catch (IOException | RuntimeException malformed) {
            return "the manifest does not decode: " + malformed.getMessage();
        } finally {
            deleteAndEmpty(manifestFile.get());
        }
        if (!manifest.identity().equals(identity) || !Arrays.equals(manifest.stateRoot(), checkpoint.root())) {
            return "the manifest names another chain or root";
        }
        PrehashedTrie trie = new PrehashedTrie(ctx.nodeStore(scratch));
        for (int index = 0; index < manifest.parts().size(); index++) {
            CheckpointManifest.PartRef ref = manifest.parts().get(index);
            Optional<Path> part = fetchVerified(store, PublicationKeys.part(identity, checkpoint.root(), index),
                    List.of(ref.cid()), ref.size(), ref.contentHash(), scratch);
            if (part.isEmpty()) return "part " + index + " is missing or its bytes differ from the manifest";
            try (InputStream in = Files.newInputStream(part.get())) {
                Checkpoints.PartReader reader = Checkpoints.readPart(in, ref.size(), manifest, index);
                reader.forEachRemaining(trie::load);
                if (!reader.canonicalCut(index == manifest.parts().size() - 1)) {
                    return "part " + index + " is not cut canonically";
                }
            } catch (IOException | RuntimeException malformed) {
                return "part " + index + " does not load: " + malformed.getMessage();
            } finally {
                deleteAndEmpty(part.get());
            }
        }
        return Arrays.equals(trie.rootHash(), checkpoint.root()) ? null
                : "the parts do not rebuild the checkpoint root";
    }

    /** Where verify starts: the live anchor, or in exit mode the newest thread output at the frozen root. */
    record Target(List<Advance> thread, byte[] root, Optional<byte[]> frozenRoot, boolean exit) {
    }

    static Target publicationTarget(PubContext ctx) throws Exception {
        List<Advance> thread = ctx.l1().thread();
        UserExits.Mode mode = ctx.l1().mode();
        if (!mode.exit()) return new Target(thread, thread.getFirst().root(), Optional.empty(), false);
        for (int i = 0; i < thread.size(); i++) {
            Advance advance = thread.get(i);
            if (advance.height() == mode.frozenHeight() && Arrays.equals(advance.root(), mode.frozenRoot())) {
                return new Target(thread.subList(i, thread.size()), advance.root(), Optional.of(mode.frozenRoot()),
                        true);
            }
        }
        throw new IllegalStateException("no anchor output on the thread holds the frozen root at height "
                + mode.frozenHeight());
    }

    /**
     * The stores as the rebuild client reads them: an object L1 names is served from the first store whose bytes
     * match L1 (a part's expectation is learnt from its verified manifest); anything else from the first that has it.
     */
    static RebuildClient.PublishedObjects verifiedObjects(List<PubStore> stores, PublicationIdentity identity,
                                                         List<Advance> thread, Path scratch) {
        Map<String, Object[]> expected = new java.util.concurrent.ConcurrentHashMap<>();
        for (ChangeSetRef set : changeSets(thread)) {
            expected.put(PublicationKeys.changeSet(identity, set.baseRoot(), set.root()), new Object[] {
                    set.pointer().size(), set.pointer().contentHash(), set.pointer().cids()});
        }
        for (Advance advance : thread) {
            advance.pointer().flatMap(PublicationPointerV1::attestation).ifPresent(a -> expected.put(
                    PublicationKeys.manifest(identity, a.root()), new Object[] {a.manifestSize(), a.manifestHash(),
                            List.of(a.manifestCid()), a.root()}));
        }
        return new RebuildClient.PublishedObjects() {
            @Override
            public Optional<InputStream> open(String key) throws IOException {
                Object[] want = expected.get(key);
                for (PubStore store : stores) {
                    if (want == null) {
                        Optional<InputStream> any = store.open(key, List.of());
                        if (any.isPresent()) return any;
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    List<byte[]> cids = (List<byte[]>) want[2];
                    Optional<Path> file = fetchVerified(store, key, cids, (Long) want[0], (byte[]) want[1], scratch);
                    if (file.isEmpty()) continue;
                    if (want.length == 4) learnParts(file.get(), (byte[]) want[3]);
                    Path verified = file.get();
                    return Optional.of(new java.io.FilterInputStream(Files.newInputStream(verified)) {
                        @Override public void close() throws IOException {
                            super.close();
                            Files.deleteIfExists(verified);
                        }
                    });
                }
                return Optional.empty();
            }

            private void learnParts(Path manifestFile, byte[] root) {
                try {
                    CheckpointManifest manifest = CheckpointManifest.decode(Files.readAllBytes(manifestFile));
                    for (int i = 0; i < manifest.parts().size(); i++) {
                        CheckpointManifest.PartRef ref = manifest.parts().get(i);
                        expected.put(PublicationKeys.part(identity, root, i), new Object[] {ref.size(),
                                ref.contentHash(), List.of(ref.cid())});
                    }
                } catch (IOException | RuntimeException malformed) {
                    // The rebuild client refuses the manifest itself.
                }
            }
        };
    }

    /**
     * Rebuilds {@code target} (captured once by the caller) from the stores and compares it with L1. The node store
     * and disclosed index are the context's: scratch files in service, memory in the self-test.
     */
    static ObjectNode publicationVerify(PubContext ctx, List<PubStore> stores, Target target) throws Exception {
        Path scratch = Files.createTempDirectory(ctx.scratchParent(), "publication-");
        ObjectNode out = JSON.createObjectNode();
        Advance newest = target.thread().getFirst();
        out.put("mode", target.exit() ? "EXIT" : "NORMAL");
        out.put("targetHeight", newest.height());
        out.put("targetRoot", HEX.formatHex(target.root()));
        out.put("checkpointIntervalBlocks", ctx.k());
        ArrayNode storeList = out.putArray("stores");
        stores.forEach(store -> storeList.add(store.spec()));
        try {
            CountingDisclosed disclosed = ctx.disclosed(scratch);
            RebuildClient client = new RebuildClient(ctx.identity(), ctx.k(), verifiedObjects(stores, ctx.identity(),
                    target.thread(), scratch), scratch);
            RebuildClient.Rebuilt rebuilt = client.rebuild(() -> target.thread().stream().map(advance ->
                    new RebuildClient.AnchorStep(advance.height(), advance.root(), advance.pointer())).iterator(),
                    target.root(), ctx.nodeStore(scratch), disclosed);
            boolean matches = Arrays.equals(rebuilt.trie().rootHash(), newest.root());
            boolean frozen = target.frozenRoot().map(root -> Arrays.equals(rebuilt.trie().rootHash(), root))
                    .orElse(true);
            out.put("verified", matches && frozen);
            out.put("rebuiltRoot", HEX.formatHex(rebuilt.trie().rootHash()));
            out.put("matchesL1Datum", matches);
            target.frozenRoot().ifPresent(root -> out.put("matchesFrozenRoot", frozen));
            if (rebuilt.checkpointRoot().isPresent()) {
                out.put("checkpointRoot", HEX.formatHex(rebuilt.checkpointRoot().get()));
            } else {
                out.putNull("checkpointRoot");
            }
            out.put("changeSetsApplied", rebuilt.changeSetsApplied());
            out.put("disclosedEntries", disclosed.size());
        } catch (RuntimeException failed) {
            out.put("verified", false);
            out.put("reason", String.valueOf(failed.getMessage()));
        } finally {
            deleteTree(scratch);
        }
        return out;
    }

    /**
     * {@code publication fetch <dir>}: copies every object the captured target's thread names (change sets, and each
     * attested checkpoint's manifest and parts) from the stores into {@code <dir>} in the file-store layout, each
     * checked against L1 before it is written, then verifies that same target from {@code <dir>} alone (the caller
     * exits non-zero when it does not verify).
     */
    static ObjectNode publicationFetch(PubContext ctx, Path into, List<PubStore> stores) throws Exception {
        PublicationIdentity identity = ctx.identity();
        Target target = publicationTarget(ctx);
        List<Advance> thread = target.thread();
        Path scratch = Files.createTempDirectory(ctx.scratchParent(), "publication-");
        ObjectNode out = JSON.createObjectNode();
        out.put("targetHeight", thread.getFirst().height());
        out.put("targetRoot", HEX.formatHex(target.root()));
        ArrayNode copied = out.putArray("copied");
        ArrayNode missing = out.putArray("missing");
        try {
            for (ChangeSetRef set : changeSets(thread)) {
                copyVerified(stores, PublicationKeys.changeSet(identity, set.baseRoot(), set.root()),
                        set.pointer().cids(), set.pointer().size(), set.pointer().contentHash(), into, scratch, copied,
                        missing);
            }
            for (Attested checkpoint : attested(thread, ctx.k())) {
                PublicationPointerV1.Attestation a = checkpoint.attestation();
                String manifestKey = PublicationKeys.manifest(identity, checkpoint.root());
                if (!copyVerified(stores, manifestKey, List.of(a.manifestCid()), a.manifestSize(), a.manifestHash(),
                        into, scratch, copied, missing)) {
                    continue;
                }
                CheckpointManifest manifest = CheckpointManifest.decode(Files.readAllBytes(into.resolve(manifestKey)));
                for (int i = 0; i < manifest.parts().size(); i++) {
                    CheckpointManifest.PartRef ref = manifest.parts().get(i);
                    copyVerified(stores, PublicationKeys.part(identity, checkpoint.root(), i), List.of(ref.cid()),
                            ref.size(), ref.contentHash(), into, scratch, copied, missing);
                }
            }
        } finally {
            deleteTree(scratch);
        }
        out.set("verify", publicationVerify(ctx, List.of(pubStore("file:" + into.toAbsolutePath())), target));
        return out;
    }

    static boolean copyVerified(List<PubStore> stores, String key, List<byte[]> cids, long size, byte[] hash, Path into,
                                Path scratch, ArrayNode copied, ArrayNode missing) throws IOException {
        Path target = into.resolve(key);
        if (Files.isRegularFile(target)) {
            ObjectDigest existing;
            try (InputStream in = Files.newInputStream(target)) {
                existing = ObjectDigest.of(in, size);
            } catch (IllegalArgumentException larger) {
                existing = null;
            }
            if (existing != null && existing.size() == size && Arrays.equals(existing.contentHash(), hash)) {
                return true;
            }
        }
        for (PubStore store : stores) {
            Optional<Path> file = fetchVerified(store, key, cids, size, hash, scratch);
            if (file.isEmpty()) continue;
            Files.createDirectories(target.getParent());
            Files.move(file.get(), target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            copied.add(key + " <- " + store.spec());
            return true;
        }
        missing.add(key);
        return false;
    }

    /**
     * {@code publication cleanup --keep-checkpoints n [--min-retrievable m] [--yes] --store ...} (design §3.5): an
     * offline operator tool, dry run unless {@code --yes}. It deletes only from {@code file:} stores, counts stores by
     * canonical identity, keeps every object the retained suffix needs, and reads the exit-mode thread again right
     * before deleting and every {@code recheckEvery} deletions, stopping the batch on any change.
     */
    static ObjectNode publicationCleanup(PubContext ctx, List<PubStore> stores, Map<String, String> flags)
            throws Exception {
        int keep = Integer.parseInt(flags.getOrDefault("--keep-checkpoints", "2"));
        int minRetrievable = Integer.parseInt(flags.getOrDefault("--min-retrievable", "2"));
        boolean yes = flags.containsKey("yes");
        ObjectNode out = JSON.createObjectNode();
        out.put("dryRun", !yes);
        out.put("keepCheckpoints", keep);
        out.put("minRetrievable", minRetrievable);
        UserExits.Mode before = ctx.l1().mode();
        if (before.exit()) {
            out.put("refused", "the domain is in exit mode (on L1): cleanup never runs in exit mode");
            return out;
        }
        PublicationIdentity identity = ctx.identity();
        List<Advance> thread = ctx.l1().thread();
        List<Attested> attested = attested(thread, ctx.k());
        // One store per canonical identity: a symlink, ./ or a default port names the same store once.
        Map<String, PubStore> distinctStores = new LinkedHashMap<>();
        for (PubStore store : stores) distinctStores.putIfAbsent(store.identity(), store);
        ArrayNode identities = out.putArray("storeIdentities");
        distinctStores.keySet().forEach(identities::add);
        Path scratch = Files.createTempDirectory(ctx.scratchParent(), "publication-");
        Map<String, Integer> served = new LinkedHashMap<>();
        ArrayNode checks = out.putArray("checkpoints");
        try {
            for (Attested checkpoint : attested.subList(0, Math.min(Math.max(keep, 0), attested.size()))) {
                ObjectNode check = checks.addObject();
                check.put("height", checkpoint.height());
                check.put("root", HEX.formatHex(checkpoint.root()));
                check.put("attestTx", checkpoint.attestTx());
                ObjectNode perStore = check.putObject("stores");
                int distinct = 0;
                for (Map.Entry<String, PubStore> entry : distinctStores.entrySet()) {
                    String reason = verifyCheckpoint(ctx, entry.getValue(), checkpoint, scratch);
                    perStore.put(entry.getKey(), reason == null ? "verified" : reason);
                    if (reason == null) distinct++;
                }
                served.put(HEX.formatHex(checkpoint.root()), distinct);
            }
        } finally {
            deleteTree(scratch);
        }
        Map<String, Long> stableAt = new LinkedHashMap<>();
        if (!attested.isEmpty()) {
            String tx = attested.getFirst().attestTx();
            ctx.l1().stableAtMs(tx).ifPresent(ms -> stableAt.put(tx, ms));
            if (stableAt.containsKey(tx)) out.put("newestKeptStableAtMs", stableAt.get(tx));
        }
        CleanupPlan plan = cleanupPlan(thread, attested, keep, minRetrievable, served, stableAt, ctx.l1().tipTimeMs(),
                false);
        if (plan.refusal() != null) {
            out.put("refused", plan.refusal());
            return out;
        }
        ArrayNode kept = out.putArray("kept");
        plan.kept().forEach(checkpoint -> kept.addObject().put("height", checkpoint.height())
                .put("root", HEX.formatHex(checkpoint.root())));
        List<String> keys = cleanupKeys(identity, plan, thread);
        List<String> manifests = keys.stream().filter(key -> key.endsWith("manifest.ysnap")).toList();
        List<String> all = new ArrayList<>(keys);
        for (String part : partKeys(new ArrayList<>(distinctStores.values()), manifests)) {
            if (!all.contains(part)) all.add(part);
        }
        ArrayNode delete = out.putArray("delete");
        all.forEach(delete::add);
        ArrayNode notes = out.putArray("notes");
        for (PubStore store : distinctStores.values()) {
            if (!store.deletes()) notes.add("deleting from " + store.type() + " stores is not supported yet ("
                    + store.spec() + "): nothing is deleted there");
        }
        if (yes) {
            ArrayNode deleted = out.putArray("deleted");
            int since = 0;
            String stop = modeChange(before, ctx.l1().mode());
            for (PubStore store : distinctStores.values()) {
                if (stop != null || !store.deletes()) continue;
                for (String key : all) {
                    if (since >= Math.max(1, ctx.recheckEvery())) {
                        stop = modeChange(before, ctx.l1().mode());
                        since = 0;
                        if (stop != null) break;
                    }
                    if (store.delete(key)) deleted.add(store.spec() + " " + key);
                    since++;
                }
            }
            if (stop != null) out.put("stopped", stop);
        }
        return out;
    }

    /** Why cleanup must stop: the exit-mode thread changed since the run began (or entered exit mode); null if not. */
    static String modeChange(UserExits.Mode before, UserExits.Mode now) {
        if (now.exit()) return "the domain entered exit mode on L1 during cleanup: deletion stopped";
        if (now.exit() != before.exit() || now.frozenHeight() != before.frozenHeight()
                || !Arrays.equals(now.frozenRoot(), before.frozenRoot())) {
            return "the exit-mode thread changed on L1 during cleanup: deletion stopped";
        }
        return null;
    }

    static void deleteTree(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(GatewayDevnet::deleteAndEmpty);
        } catch (IOException ignored) {
            // scratch only
        }
    }

    /**
     * {@code publication self-test}: the pure rules on a synthetic thread (the auxiliary-data span, the metadata
     * fallback, the height rule, attestation, each cleanup refusal and the deletion set), then a synthetic published
     * chain with real objects in scratch file stores and a fake L1: verify, a damaged first mirror, store aliases, a
     * repeated transition the retained suffix needs, the 7-day stability rule, an exit-mode change mid-cleanup, a
     * real deletion, fetch, and an IPFS-only restore through an in-process gateway.
     */
    static void publicationSelfTest() throws Exception {
        int checks = 0;
        byte[] z = new byte[32];
        byte[][] r = new byte[8][];
        for (int i = 0; i < r.length; i++) {
            r[i] = new byte[32];
            Arrays.fill(r[i], (byte) (0x10 + i));
        }
        byte[] cid = {0x01, 0x55, 0x12, 0x20};
        java.util.function.BiFunction<byte[], PublicationPointerV1.Attestation, PublicationPointerV1> pointer =
                (base, attestation) -> new PublicationPointerV1(r[7], 10, List.of(), List.of(), base,
                        Optional.empty(), Optional.ofNullable(attestation));
        java.util.function.Function<byte[], PublicationPointerV1.Attestation> attest = root ->
                new PublicationPointerV1.Attestation(root, r[6], 100, cid);
        long day = DAY;
        // Newest first: heartbeat 3400, G 3400 (attests F), F 3300 (cp), E 2500 (attests D), D 2200 (cp),
        // C 1500 (attests B), B 1100 (cp), A 600, bootstrap 0.
        List<Advance> thread = List.of(
                new Advance(3400, r[6], Optional.empty(), "hb", 30 * day),
                new Advance(3400, r[6], Optional.of(pointer.apply(r[5], attest.apply(r[5]))), "g", 20 * day),
                new Advance(3300, r[5], Optional.of(pointer.apply(r[4], null)), "f", 19 * day),
                new Advance(2500, r[4], Optional.of(pointer.apply(r[3], attest.apply(r[3]))), "e", 10 * day),
                new Advance(2200, r[3], Optional.of(pointer.apply(r[2], null)), "d", 9 * day),
                new Advance(1500, r[2], Optional.of(pointer.apply(r[1], attest.apply(r[1]))), "c", 5 * day),
                new Advance(1100, r[1], Optional.of(pointer.apply(r[0], null)), "b", 4 * day),
                new Advance(600, r[0], Optional.of(pointer.apply(z, null)), "a", 3 * day),
                new Advance(0, z, Optional.empty(), "boot", 0));
        List<Attested> attested = attested(thread, 1000);
        check(attested.size() == 3 && attested.get(0).height() == 3300 && attested.get(1).height() == 2200
                && attested.get(2).height() == 1100 && attested.get(0).attestTx().equals("g"), "attested");
        check(checkpointRoot(999, 1000, 1000) && !checkpointRoot(1000, 1999, 1000), "height rule");
        check(attested(thread, 100_000).isEmpty(), "unattestable under another K");
        checks += 3;
        Map<String, Integer> all = new LinkedHashMap<>();
        attested.forEach(a -> all.put(HEX.formatHex(a.root()), 2));
        Map<String, Long> stable = Map.of("g", 21 * day);
        long now = 28 * day;
        check(cleanupPlan(thread, attested, 2, 2, all, stable, now, true).refusal().contains("exit mode"), "exit");
        check(cleanupPlan(thread, attested, 1, 2, all, stable, now, false).refusal().contains("at least 2"), "n>=2");
        check(cleanupPlan(thread, attested, 4, 2, all, stable, now, false).refusal().contains("fewer than"), "few");
        Map<String, Integer> oneStore = new LinkedHashMap<>(all);
        oneStore.put(HEX.formatHex(r[3]), 1);
        check(cleanupPlan(thread, attested, 2, 2, oneStore, stable, now, false).refusal().contains("min-retrievable"),
                "min-retrievable");
        // E4: included 8 days ago but L1-stable only 6 days ago: refused; not yet stable: refused.
        check(cleanupPlan(thread, attested, 2, 2, all, Map.of("g", 22 * day), now, false).refusal()
                .contains("7 days"), "7 days from stability, not inclusion");
        check(cleanupPlan(thread, attested, 2, 2, all, Map.of(), now, false).refusal().contains("stability depth"),
                "not yet stable");
        checks += 6;
        CleanupPlan plan = cleanupPlan(thread, attested, 2, 2, all, stable, now, false);
        check(plan.refusal() == null && plan.kept().size() == 2, "plan");
        List<String> roots = plan.deleteCheckpointRoots().stream().map(HEX::formatHex).toList();
        check(roots.equals(List.of(HEX.formatHex(r[2]), HEX.formatHex(r[1]), HEX.formatHex(r[0]))), "deleted roots "
                + roots);
        List<Long> sets = plan.deleteChangeSets().stream().map(ChangeSetRef::height).toList();
        check(sets.equals(List.of(1500L, 1100L, 600L)), "deleted change sets " + sets);
        CleanupPlan three = cleanupPlan(thread, attested, 3, 2, all, stable, now, false);
        check(three.deleteCheckpointRoots().size() == 1 && three.deleteChangeSets().size() == 1
                && three.deleteChangeSets().getFirst().height() == 600, "keep 3");
        checks += 4;
        // The auxiliary-data span of a transaction [body, witnesses, true, aux].
        PublicationPointerV1 p = pointer.apply(r[4], attest.apply(r[4]));
        byte[] aux = p.encodeAuxiliaryData();
        byte[] tx = cat(new byte[] {(byte) 0x84, (byte) 0xa0, (byte) 0xa0, (byte) 0xf5}, aux);
        check(Arrays.equals(auxiliaryData(tx).orElseThrow(), aux)
                && PublicationPointerV1.decodeAuxiliaryData(auxiliaryData(tx).orElseThrow()).equals(p), "aux span");
        check(auxiliaryData(new byte[] {(byte) 0x84, (byte) 0xa0, (byte) 0xa0, (byte) 0xf5, (byte) 0xf6}).isEmpty(),
                "null aux");
        byte[] indefinite = cat(new byte[] {(byte) 0x9f, (byte) 0xa0, (byte) 0xa0, (byte) 0xf5}, aux,
                new byte[] {(byte) 0xff});
        check(Arrays.equals(auxiliaryData(indefinite).orElseThrow(), aux), "indefinite tx");
        checks += 3;
        // E16: the metadata endpoint's shapes (txs/{h}/metadata/cbor): one entry per label.
        String metadatum = HEX.formatHex(p.encode());
        check(pointerFromMetadata(JSON.readTree("[{\"label\":\"7015\",\"metadata\":\"" + metadatum + "\"}]"))
                .orElseThrow().equals(p), "metadata: the metadatum");
        check(pointerFromMetadata(JSON.readTree("[{\"label\":\"7015\",\"cbor_metadata\":\"\\\\x"
                + HEX.formatHex(aux) + "\",\"metadata\":null}]")).orElseThrow().equals(p), "metadata: the whole map");
        check(pointerFromMetadata(JSON.readTree("[{\"label\":\"674\",\"metadata\":\"a0\"}]")).isEmpty(),
                "metadata: no 7015");
        check(refuses(() -> pointerFromMetadata(JSON.readTree("[{\"label\":\"7015\",\"metadata\":\"" + metadatum
                + "\"},{\"label\":\"674\",\"metadata\":\"a0\"}]"))), "metadata: another label");
        check(refuses(() -> pointerFromMetadata(JSON.readTree("[{\"label\":\"7015\",\"metadata\":\""
                + metadatum + "00\"}]"))), "metadata: trailing bytes");
        checks += 5;
        // The devnet L1 proxy's rows (gw l1-proxy): a pointer read back through them, another label beside it refused.
        check(pointerFromMetadata(metadataRows(aux)).orElseThrow().equals(p), "l1-proxy rows: the pointer");
        java.io.ByteArrayOutputStream two = new java.io.ByteArrayOutputStream();
        co.nstant.in.cbor.model.Map twoLabels = new co.nstant.in.cbor.model.Map();
        twoLabels.put(new co.nstant.in.cbor.model.UnsignedInteger(674), new co.nstant.in.cbor.model.Map());
        twoLabels.put(new co.nstant.in.cbor.model.UnsignedInteger(7015), co.nstant.in.cbor.CborDecoder.decode(
                p.encode()).getFirst());
        new co.nstant.in.cbor.CborEncoder(two).encode(twoLabels);
        ArrayNode twoRows = metadataRows(two.toByteArray());
        check(twoRows.size() == 2 && refuses(() -> pointerFromMetadata(twoRows)), "l1-proxy rows: two labels");
        check(refuses(() -> metadataRows(new byte[] {(byte) 0x80})), "l1-proxy rows: not a map");
        checks += 3;
        check(normalizedUrl("HTTPS://Store.Example:443/a//b").equals(normalizedUrl("https://store.example/a/b/"))
                && !normalizedUrl("https://store.example:8443/a").equals(normalizedUrl("https://store.example/a")),
                "normalized URLs");
        checks++;
        checks += syntheticChainSelfTest();
        System.out.println("{\"selfTest\":\"ok\",\"checks\":" + checks + "}");
    }

    interface Failing {
        Object run() throws Exception;
    }

    static boolean refuses(Failing action) {
        try {
            action.run();
            return false;
        } catch (Exception | AssertionError refused) {
            return true;
        }
    }

    /** A synthetic published chain: real change sets and checkpoints, its thread, and a fake L1 over it. */
    static final class SyntheticChain implements PubL1 {
        final PublicationIdentity identity;
        final List<Advance> thread = new ArrayList<>();
        final Map<String, byte[]> objects = new LinkedHashMap<>();
        final Map<String, byte[]> roots = new LinkedHashMap<>();
        final Map<String, Long> stable = new LinkedHashMap<>();
        long tipMs;
        /** The read (1-based) of the exit-mode thread from which it reports EXIT; 0 never. */
        int exitFromRead;
        int modeReads;

        SyntheticChain(PublicationIdentity identity) {
            this.identity = identity;
        }

        @Override public List<Advance> thread() {
            return List.copyOf(thread);
        }

        @Override public UserExits.Mode mode() {
            modeReads++;
            boolean exit = exitFromRead > 0 && modeReads >= exitFromRead;
            return new UserExits.Mode(exit, exit ? thread.getFirst().root() : new byte[32],
                    exit ? thread.getFirst().height() : 0, 0);
        }

        @Override public long tipTimeMs() {
            return tipMs;
        }

        @Override public OptionalLong stableAtMs(String txHash) {
            Long at = stable.get(txHash);
            return at == null ? OptionalLong.empty() : OptionalLong.of(at);
        }
    }

    static byte[] filledBytes(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    /** The root of a state given as path (hex, ascending) to value hash. */
    static byte[] stateRoot(java.util.TreeMap<String, byte[]> state) {
        PrehashedTrie trie = PrehashedTrie.inMemory();
        state.forEach((path, hash) -> trie.apply(new org.yanoproject.x.framework.publication.StateEntry.Redacted(
                HEX.parseHex(path), hash)));
        return trie.rootHash();
    }

    /**
     * Builds the chain (heights, K = 1000; newest first in the thread):
     * <pre>
     *   a1  600  S0 -> A        a5 2100  C -> A   (checkpoint A, attested by a6)
     *   a2  700  A  -> B        a6 2200  A -> B   (the same change-set object as a2; attests A)
     *   a3 1100  B  -> A (cp)   a7 3100  B -> D   (checkpoint D, attested by a8)
     *   a4 1200  A  -> C        a8 3200  D -> E   (attests D); a heartbeat at 3200
     * </pre>
     * a4 attests A at 1100 too; A's checkpoint is one object.
     */
    static SyntheticChain syntheticChain() throws IOException {
        PublicationIdentity identity = new PublicationIdentity("selftest-1", filledBytes(32, 0x5a), "asset-payments",
                COMMITMENT_PROFILE, filledBytes(32, 0x5b));
        SyntheticChain chain = new SyntheticChain(identity);
        Map<String, java.util.TreeMap<String, byte[]>> states = new LinkedHashMap<>();
        java.util.function.Function<Integer, String> path = i -> HEX.formatHex(filledBytes(32, 0x30 + i));
        java.util.TreeMap<String, byte[]> a = new java.util.TreeMap<>(Map.of(path.apply(1), filledBytes(32, 0x61)));
        java.util.TreeMap<String, byte[]> b = new java.util.TreeMap<>(a);
        b.put(path.apply(2), filledBytes(32, 0x62));
        java.util.TreeMap<String, byte[]> c = new java.util.TreeMap<>(a);
        c.put(path.apply(3), filledBytes(32, 0x63));
        java.util.TreeMap<String, byte[]> d = new java.util.TreeMap<>(b);
        d.put(path.apply(4), filledBytes(32, 0x64));
        java.util.TreeMap<String, byte[]> e = new java.util.TreeMap<>(d);
        e.put(path.apply(5), filledBytes(32, 0x65));
        java.util.TreeMap<String, byte[]> empty = new java.util.TreeMap<>();
        for (var entry : Map.of("A", a, "B", b, "C", c, "D", d, "E", e).entrySet()) {
            states.put(entry.getKey(), entry.getValue());
            chain.roots.put(entry.getKey(), stateRoot(entry.getValue()));
        }
        states.put("0", empty);
        chain.roots.put("0", new byte[32]);
        String[][] steps = {{"0", "A", "600"}, {"A", "B", "700"}, {"B", "A", "1100"}, {"A", "C", "1200"},
                {"C", "A", "2100"}, {"A", "B", "2200"}, {"B", "D", "3100"}, {"D", "E", "3200"}};
        Map<Integer, String> attestsRoot = Map.of(3, "A", 5, "A", 7, "D");
        List<Advance> oldestFirst = new ArrayList<>();
        oldestFirst.add(new Advance(0, new byte[32], Optional.empty(), "boot", 0));
        for (int i = 0; i < steps.length; i++) {
            var base = states.get(steps[i][0]);
            var next = states.get(steps[i][1]);
            List<org.yanoproject.x.framework.publication.StateEntry> entries = new ArrayList<>();
            java.util.TreeSet<String> paths = new java.util.TreeSet<>(base.keySet());
            paths.addAll(next.keySet());
            for (String key : paths) {
                if (next.containsKey(key) && (!base.containsKey(key) || !Arrays.equals(base.get(key), next.get(key)))) {
                    entries.add(new org.yanoproject.x.framework.publication.StateEntry.Redacted(HEX.parseHex(key),
                            next.get(key)));
                } else if (!next.containsKey(key)) {
                    entries.add(new org.yanoproject.x.framework.publication.StateEntry.Delete(HEX.parseHex(key)));
                }
            }
            byte[] baseRoot = chain.roots.get(steps[i][0]);
            byte[] root = chain.roots.get(steps[i][1]);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ObjectDigest digest = org.yanoproject.x.framework.publication.ChangeSets.write(bytes,
                    new org.yanoproject.x.framework.publication.ChangeSetHeader(identity, baseRoot, root,
                            org.yanoproject.x.framework.publication.DisclosureRules.none(), entries.size()), entries);
            chain.objects.put(PublicationKeys.changeSet(identity, baseRoot, root), bytes.toByteArray());
            PublicationPointerV1 pointer = PublicationPointerV1.of(digest, baseRoot, true);
            String attests = attestsRoot.get(i);
            if (attests != null) {
                byte[] attestedRoot = chain.roots.get(attests);
                var state = states.get(attests);
                Map<Integer, ByteArrayOutputStream> parts = new java.util.TreeMap<>();
                CheckpointManifest manifest = Checkpoints.write(identity, attestedRoot,
                        org.yanoproject.x.framework.publication.DisclosureRules.none(),
                        action -> state.forEach((key, hash) -> action.accept(
                                new org.yanoproject.x.framework.publication.StateEntry.Redacted(HEX.parseHex(key),
                                        hash))),
                        index -> parts.computeIfAbsent(index, ignored -> new ByteArrayOutputStream()));
                parts.forEach((index, out) -> chain.objects.put(PublicationKeys.part(identity, attestedRoot, index),
                        out.toByteArray()));
                chain.objects.put(PublicationKeys.manifest(identity, attestedRoot), manifest.encode());
                pointer = pointer.withAttestation(PublicationPointerV1.Attestation.of(manifest));
            }
            String txHash = "tx" + (i + 1);
            oldestFirst.add(new Advance(Long.parseLong(steps[i][2]), root, Optional.of(pointer), txHash,
                    (i + 1) * DAY));
            chain.stable.put(txHash, (i + 1) * DAY + HOUR);
        }
        oldestFirst.add(new Advance(3200, chain.roots.get("E"), Optional.empty(), "heartbeat", 9 * DAY));
        for (int i = oldestFirst.size() - 1; i >= 0; i--) chain.thread.add(oldestFirst.get(i));
        chain.tipMs = 30 * DAY;
        return chain;
    }

    static Path writeStore(Path dir, Map<String, byte[]> objects) throws IOException {
        for (Map.Entry<String, byte[]> entry : objects.entrySet()) {
            Path file = dir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue());
        }
        return dir;
    }

    static Map<String, byte[]> readStore(Path dir) throws IOException {
        Map<String, byte[]> out = new java.util.TreeMap<>();
        try (var walk = Files.walk(dir)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                out.put(dir.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
            }
        }
        return out;
    }

    /** The synthetic-chain checks; returns how many ran. */
    static int syntheticChainSelfTest() throws Exception {
        int checks = 0;
        Path root = Files.createTempDirectory(dir, "publication-selftest-");
        com.sun.net.httpserver.HttpServer gateway = null;
        try {
            SyntheticChain chain = syntheticChain();
            PubContext ctx = new PubContext(chain.identity, 1000, chain, root, false, 1);
            Path one = writeStore(Files.createDirectories(root.resolve("one")), chain.objects);
            Path two = writeStore(Files.createDirectories(root.resolve("two")), chain.objects);
            String repeated = PublicationKeys.changeSet(chain.identity, chain.roots.get("A"), chain.roots.get("B"));
            check(attested(chain.thread(), 1000).size() == 2, "a recurring root is one attested checkpoint");

            // Verify, in memory and with the scratch-backed stores.
            Target target = publicationTarget(ctx);
            ObjectNode verified = publicationVerify(ctx, List.of(pubStore("file:" + one)), target);
            check(verified.path("verified").asBoolean() && verified.path("checkpointRoot").asText()
                    .equals(HEX.formatHex(chain.roots.get("D"))), "verify " + verified);
            PubContext scratchCtx = new PubContext(chain.identity, 1000, chain, root, true, 1);
            check(publicationVerify(scratchCtx, List.of(pubStore("file:" + one)), target).path("verified")
                    .asBoolean(), "verify with scratch-backed stores");
            checks += 3;

            // A damaged first mirror: each object comes from the first store whose bytes match L1.
            Path bad = writeStore(Files.createDirectories(root.resolve("bad")), chain.objects);
            Files.write(bad.resolve(PublicationKeys.manifest(chain.identity, chain.roots.get("D"))), new byte[] {1});
            Files.write(bad.resolve(repeated), new byte[] {2});
            check(!publicationVerify(ctx, List.of(pubStore("file:" + bad)), target).path("verified").asBoolean(),
                    "the damaged mirror alone does not verify");
            check(publicationVerify(ctx, List.of(pubStore("file:" + bad), pubStore("file:" + one)), target)
                    .path("verified").asBoolean(), "damaged first mirror");
            checks += 2;

            // E1: aliases of one store count once (a symlink and ./), through cleanup itself.
            Path link = root.resolve("one-link");
            Files.createSymbolicLink(link, one);
            Map<String, String> dry = new LinkedHashMap<>();
            ObjectNode aliased = publicationCleanup(ctx, List.of(pubStore("file:" + one), pubStore("file:" + link),
                    pubStore("file:" + one + "/./")), dry);
            check(aliased.path("storeIdentities").size() == 1 && aliased.path("refused").asText()
                    .contains("min-retrievable"), "aliases count once " + aliased);
            checks++;

            // E2: the repeated transition A->B is needed after the oldest kept checkpoint (A at 2100), so it stays.
            ObjectNode planned = publicationCleanup(ctx, List.of(pubStore("file:" + one), pubStore("file:" + two)),
                    dry);
            List<String> delete = new ArrayList<>();
            planned.path("delete").forEach(node -> delete.add(node.asText()));
            String acKey = PublicationKeys.changeSet(chain.identity, chain.roots.get("A"), chain.roots.get("C"));
            check(planned.path("refused").isMissingNode() && !delete.contains(repeated) && delete.contains(acKey),
                    "the repeated transition is kept " + planned);
            checks++;

            // E4: attested at 7 d 1 h (stable at 8 d), tip 14 d: 6 days of stability refuse; tip 16 d passes.
            long tip = chain.tipMs;
            chain.tipMs = chain.stable.get("tx8") + 6 * DAY;
            check(publicationCleanup(ctx, List.of(pubStore("file:" + one), pubStore("file:" + two)), dry)
                    .path("refused").asText().contains("7 days"), "7 days from stability");
            long stableTx8 = chain.stable.remove("tx8");
            chain.tipMs = tip;
            check(publicationCleanup(ctx, List.of(pubStore("file:" + one), pubStore("file:" + two)), dry)
                    .path("refused").asText().contains("stability depth"), "not yet stable");
            check(stableTx8 == 8 * DAY + HOUR, "the attesting tx's stability time");
            chain.stable.put("tx8", 8 * DAY + HOUR);
            checks += 3;

            // E3: exit mode recorded right before deleting (the 2nd read): nothing is deleted.
            Map<String, String> yes = new LinkedHashMap<>(Map.of("yes", "true"));
            Path three = writeStore(Files.createDirectories(root.resolve("three")), chain.objects);
            chain.modeReads = 0;
            chain.exitFromRead = 2;
            ObjectNode stopped = publicationCleanup(ctx, List.of(pubStore("file:" + three), pubStore("file:" + two)),
                    yes);
            check(stopped.path("stopped").asText().contains("exit mode") && stopped.path("deleted").isEmpty()
                    && readStore(three).size() == chain.objects.size(), "stopped before deleting " + stopped);
            // ... and between deletions (re-read after every deletion here): one deletion, then stop.
            chain.modeReads = 0;
            chain.exitFromRead = 3;
            ObjectNode midway = publicationCleanup(ctx, List.of(pubStore("file:" + three), pubStore("file:" + two)),
                    yes);
            check(midway.path("stopped").asText().contains("exit mode") && Files.isRegularFile(three.resolve(acKey)),
                    "stopped between deletions " + midway);
            chain.exitFromRead = 0;
            checks += 2;

            // A real cleanup: the retained store still verifies the target, then restores through IPFS alone.
            ObjectNode cleaned = publicationCleanup(ctx, List.of(pubStore("file:" + one), pubStore("file:" + two)),
                    yes);
            check(cleaned.path("deleted").size() > 0 && Files.isRegularFile(one.resolve(repeated)),
                    "cleanup deleted, the repeated transition kept " + cleaned);
            check(publicationVerify(ctx, List.of(pubStore("file:" + one)), target).path("verified").asBoolean(),
                    "verify after cleanup");
            Map<String, byte[]> byCid = new LinkedHashMap<>();
            for (byte[] bytes : readStore(one).values()) {
                byCid.put(UnixFsCid.toText(ObjectDigest.of(bytes).cid()), bytes);
            }
            gateway = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            gateway.createContext("/ipfs/", exchange -> {
                String name = exchange.getRequestURI().getPath().substring("/ipfs/".length());
                byte[] body = byCid.get(name);
                exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
                if (body != null) exchange.getResponseBody().write(body);
                exchange.close();
            });
            gateway.start();
            PubStore ipfs = pubStore("ipfs:http://127.0.0.1:" + gateway.getAddress().getPort() + "/");
            ObjectNode restored = publicationVerify(ctx, List.of(ipfs), target);
            check(restored.path("verified").asBoolean(), "IPFS-only restore after cleanup " + restored);
            checks += 3;

            // E23: fetch through the gateway verifies the captured target from the destination; an empty source fails.
            ObjectNode fetched = publicationFetch(ctx, root.resolve("fetched"), List.of(ipfs));
            check(fetched.path("verify").path("verified").asBoolean() && fetched.path("missing").size() > 0,
                    "fetch from IPFS (cleaned objects missing) verifies " + fetched.path("verify"));
            ObjectNode empty = publicationFetch(ctx, root.resolve("empty"), List.of(pubStore("file:"
                    + Files.createDirectories(root.resolve("nothing")))));
            check(!empty.path("verify").path("verified").asBoolean(), "fetch from an empty store fails");
            checks += 2;
        } finally {
            if (gateway != null) gateway.stop(0);
            deleteTree(root);
        }
        return checks;
    }

    static void check(boolean condition, String what) {
        if (!condition) throw new IllegalStateException("self-test failed: " + what);
    }

    // ------------------------------------------------------------------ helpers

    static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }

    static String get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString())
                .body();
    }

    static String post(String url, byte[] body, String contentType) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", contentType).header("X-API-Key", API_KEY)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IllegalStateException("POST " + url + " -> " + response.statusCode() + " " + response.body());
        }
        return response.body();
    }

    static byte[] bstrHead(int length) {
        if (length < 24) return new byte[] {(byte) (0x40 | length)};
        if (length < 256) return new byte[] {0x58, (byte) length};
        return new byte[] {0x59, (byte) (length >>> 8), (byte) length};
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ drill traffic and an L1 metadata source

    /**
     * {@code transfer-many <from> <to> <vault> <amount> <count> [intervalMs]}: {@code count} transfers, one every
     * {@code intervalMs} (default 250), so a devnet whose blocks follow messages makes about one block each (the
     * {@code published} drills need more than {@code 2 K} blocks for two checkpoints).
     */
    static void transferMany(String from, String to, int vault, BigInteger amount, int count, long intervalMs)
            throws Exception {
        long start = System.currentTimeMillis();
        int accepted = 0;
        String last = null;
        for (int i = 0; i < count; i++) {
            ObjectNode out = submitIntent(from, AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(asset(vault), accountId(to), amount).encode());
            last = out.path("intentId").asText();
            if (!out.path("response").has("error")) accepted++;
            long due = start + (i + 1) * intervalMs;
            long wait = due - System.currentTimeMillis();
            if (wait > 0) Thread.sleep(wait);
        }
        System.out.println("{\"submitted\":" + count + ",\"accepted\":" + accepted + ",\"lastIntentId\":\"" + last
                + "\",\"ms\":" + (System.currentTimeMillis() - start) + "}");
    }

    /**
     * {@code l1-proxy <port> <upstream /api/v1/ base> <n2nHost:port>}: a Blockfrost-compatible L1 API on
     * {@code 127.0.0.1:<port>} for a Yano devnet L1, whose REST API serves no transaction CBOR or metadata. Every
     * request goes to the upstream unchanged, except {@code GET txs/{hash}/metadata/cbor}, which this answers from L1
     * itself: it finds the transaction's block through the upstream ({@code txs/{hash}}), fetches that block from the
     * node over node-to-node block fetch, and returns the transaction's metadata as Blockfrost rows (one per label,
     * each with its CBOR in {@code metadata}; a single label's row carries the whole metadata map, byte for byte).
     * It also adds the transaction's reference inputs to {@code txs/{hash}/utxos} ({@code reference: true}), which a
     * Yano node leaves out and the exit app reads to find the anchor output a freeze referenced.
     * The publication readers ({@code gw publication}, the exit app's {@code --published}) verify every object
     * against the pointer they read here, and the rebuilt root against the anchor datum, so this source is trusted
     * no further than L1 itself.
     */
    static void l1Proxy(int port, String upstream, String n2n) throws Exception {
        String base = upstream.endsWith("/") ? upstream : upstream + "/";
        String prefix = URI.create(base).getPath();
        L1Blocks blocks = new L1Blocks(n2n.substring(0, n2n.lastIndexOf(':')),
                Integer.parseInt(n2n.substring(n2n.lastIndexOf(':') + 1)));
        Pattern metadata = Pattern.compile("txs/([0-9a-f]{64})/metadata/cbor");
        Pattern txUtxos = Pattern.compile("txs/([0-9a-f]{64})/utxos");
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", port), 64);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(16));
        server.createContext("/", exchange -> {
            int status = 502;
            byte[] body = new byte[0];
            String type = "application/json";
            try {
                String path = exchange.getRequestURI().getRawPath();
                String rest = path.startsWith(prefix) ? path.substring(prefix.length()) : path.replaceFirst("^/", "");
                Matcher match = metadata.matcher(rest);
                Matcher utxoMatch = txUtxos.matcher(rest);
                boolean get = exchange.getRequestMethod().equals("GET");
                if (get && (match.matches() || utxoMatch.matches())) {
                    Optional<byte[]> answer = match.matches() ? blocks.metadataRows(base, match.group(1))
                            : blocks.utxosWithReferences(base, utxoMatch.group(1));
                    status = answer.isPresent() ? 200 : 404;
                    body = answer.orElse("{\"status_code\":404,\"error\":\"Not Found\"}".getBytes(
                            StandardCharsets.UTF_8));
                } else {
                    String query = exchange.getRequestURI().getRawQuery();
                    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + rest
                            + (query == null ? "" : "?" + query))).timeout(Duration.ofSeconds(60));
                    for (String header : List.of("Content-Type", "X-API-Key", "Accept")) {
                        String value = exchange.getRequestHeaders().getFirst(header);
                        if (value != null) request.header(header, value);
                    }
                    byte[] sent = exchange.getRequestBody().readAllBytes();
                    request.method(exchange.getRequestMethod(), sent.length == 0
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(sent));
                    HttpResponse<byte[]> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    status = response.statusCode();
                    body = response.body();
                    type = response.headers().firstValue("Content-Type").orElse(type);
                }
            } catch (Exception failure) {
                body = ("{\"status_code\":502,\"error\":\"" + failure.getClass().getSimpleName() + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                status = 502;
            }
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
            exchange.close();
        });
        server.start();
        System.out.println("{\"l1Proxy\":\"http://127.0.0.1:" + port + prefix + "\",\"upstream\":\"" + base
                + "\",\"n2n\":\"" + n2n + "\"}");
        Thread.currentThread().join();
    }

    /** {@code pointer <txHash>}: the transaction's label-7015 pointer, decoded, or {@code {"pointer": null}}. */
    static String pointerJson(String txHash) throws Exception {
        ObjectNode out = JSON.createObjectNode();
        out.put("tx", txHash);
        Optional<PublicationPointerV1> found = pointerOf(txHash);
        if (found.isEmpty()) {
            out.putNull("pointer");
            return out.toString();
        }
        PublicationPointerV1 p = found.get();
        ObjectNode pointer = out.putObject("pointer");
        pointer.put("contentHash", HEX.formatHex(p.contentHash()));
        pointer.put("size", p.size());
        ArrayNode cids = pointer.putArray("cids");
        p.cids().forEach(cid -> cids.add(HEX.formatHex(cid)));
        pointer.put("baseRoot", HEX.formatHex(p.baseRoot()));
        p.previousHash().ifPresent(previous -> pointer.put("previousHash", HEX.formatHex(previous)));
        p.attestation().ifPresent(a -> {
            ObjectNode att = pointer.putObject("attestation");
            att.put("root", HEX.formatHex(a.root()));
            att.put("manifestHash", HEX.formatHex(a.manifestHash()));
            att.put("manifestSize", a.manifestSize());
            att.put("manifestCid", HEX.formatHex(a.manifestCid()));
        });
        return out.toString();
    }

    /**
     * {@code cip30-wallet <wallet>}: {@code {utxos: [hex], changeAddress: hex}} as a CIP-30 wallet answers the exit
     * app's {@code POST /api/build} (each UTxO the {@code TransactionUnspentOutput} CBOR {@code [input, output]};
     * outputs with a datum or a script are left out), read from {@code GW_L1}.
     */
    static void cip30Wallet(String wallet) throws Exception {
        String address = address(wallet);
        ObjectNode out = JSON.createObjectNode();
        ArrayNode utxos = out.putArray("utxos");
        for (int page = 1; ; page++) {
            JsonNode rows = JSON.readTree(get(l1() + "addresses/" + address + "/utxos?count=100&page=" + page));
            if (!rows.isArray() || rows.isEmpty()) break;
            for (JsonNode row : rows) {
                if (row.hasNonNull("inline_datum") || row.hasNonNull("data_hash")
                        || row.hasNonNull("reference_script_hash")) continue;
                co.nstant.in.cbor.model.Array input = new co.nstant.in.cbor.model.Array();
                input.add(new co.nstant.in.cbor.model.ByteString(HEX.parseHex(row.path("tx_hash").asText())));
                input.add(new co.nstant.in.cbor.model.UnsignedInteger(row.path("output_index").asLong()));
                co.nstant.in.cbor.model.Map output = new co.nstant.in.cbor.model.Map();
                output.put(new co.nstant.in.cbor.model.UnsignedInteger(0),
                        new co.nstant.in.cbor.model.ByteString(new Address(address).getBytes()));
                BigInteger lovelace = BigInteger.ZERO;
                Map<String, co.nstant.in.cbor.model.Map> byPolicy = new TreeMap<>();
                for (JsonNode amount : row.path("amount")) {
                    String unit = amount.path("unit").asText();
                    BigInteger quantity = new BigInteger(amount.path("quantity").asText());
                    if (unit.equals("lovelace")) {
                        lovelace = quantity;
                    } else {
                        byPolicy.computeIfAbsent(unit.substring(0, 56), p -> new co.nstant.in.cbor.model.Map())
                                .put(new co.nstant.in.cbor.model.ByteString(HEX.parseHex(unit.substring(56))),
                                        new co.nstant.in.cbor.model.UnsignedInteger(quantity));
                    }
                }
                if (byPolicy.isEmpty()) {
                    output.put(new co.nstant.in.cbor.model.UnsignedInteger(1),
                            new co.nstant.in.cbor.model.UnsignedInteger(lovelace));
                } else {
                    co.nstant.in.cbor.model.Array value = new co.nstant.in.cbor.model.Array();
                    value.add(new co.nstant.in.cbor.model.UnsignedInteger(lovelace));
                    co.nstant.in.cbor.model.Map policies = new co.nstant.in.cbor.model.Map();
                    byPolicy.forEach((policy, names) -> policies.put(
                            new co.nstant.in.cbor.model.ByteString(HEX.parseHex(policy)), names));
                    value.add(policies);
                    output.put(new co.nstant.in.cbor.model.UnsignedInteger(1), value);
                }
                co.nstant.in.cbor.model.Array pair = new co.nstant.in.cbor.model.Array();
                pair.add(input);
                pair.add(output);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                new co.nstant.in.cbor.CborEncoder(bytes).encode(pair);
                utxos.add(HEX.formatHex(bytes.toByteArray()));
            }
            if (rows.size() < 100) break;
        }
        out.put("changeAddress", HEX.formatHex(new Address(address).getBytes()));
        System.out.println(out);
    }

    /**
     * Blockfrost's {@code txs/{h}/metadata/cbor} rows of a transaction metadata map: one row per label; a single
     * label's row carries the whole map byte for byte (the readers accept {@code {7015: pointer}} or the metadatum),
     * several labels' rows each carry their value re-encoded.
     */
    static ArrayNode metadataRows(byte[] map) throws Exception {
        List<co.nstant.in.cbor.model.DataItem> items = co.nstant.in.cbor.CborDecoder.decode(map);
        if (items.size() != 1 || !(items.getFirst() instanceof co.nstant.in.cbor.model.Map labels)) {
            throw new IllegalStateException("the transaction metadata is not one map");
        }
        ArrayNode rows = JSON.createArrayNode();
        for (co.nstant.in.cbor.model.DataItem label : labels.getKeys()) {
            ObjectNode row = rows.addObject();
            row.put("label", label.toString());
            if (labels.getKeys().size() == 1) {
                row.put("metadata", HEX.formatHex(map));
            } else {
                ByteArrayOutputStream value = new ByteArrayOutputStream();
                new co.nstant.in.cbor.CborEncoder(value).encode(labels.get(label));
                row.put("metadata", HEX.formatHex(value.toByteArray()));
            }
        }
        return rows;
    }

    /** Blocks fetched over node-to-node block fetch, one at a time, on one connection (reopened when it drops). */
    static final class L1Blocks {
        private final String host;
        private final int port;
        private final Map<String, com.bloxbean.cardano.yaci.helper.model.Transaction> txs =
                new java.util.concurrent.ConcurrentHashMap<>();
        private com.bloxbean.cardano.yaci.helper.BlockRangeSync sync;
        private volatile java.util.concurrent.CompletableFuture<
                List<com.bloxbean.cardano.yaci.helper.model.Transaction>> pending;

        L1Blocks(String host, int port) {
            this.host = host;
            this.port = port;
        }

        /** The Blockfrost metadata rows of {@code txHash}; empty when the upstream does not know the transaction. */
        Optional<byte[]> metadataRows(String base, String txHash) throws Exception {
            Optional<com.bloxbean.cardano.yaci.helper.model.Transaction> found = transaction(base, txHash);
            if (found.isEmpty()) return Optional.empty();
            var aux = found.get().getAuxData();
            String hex = aux == null ? null : aux.getMetadataCbor();
            return Optional.of(JSON.writeValueAsBytes(hex == null || hex.isEmpty() ? JSON.createArrayNode()
                    : GatewayDevnet.metadataRows(HEX.parseHex(hex))));
        }

        /**
         * The upstream's {@code txs/{h}/utxos} with the transaction's reference inputs added as Blockfrost lists them
         * ({@code reference: true}, each resolved from the output its transaction made); a Yano node lists only the
         * spent inputs. Empty when the upstream does not know the transaction.
         */
        Optional<byte[]> utxosWithReferences(String base, String txHash) throws Exception {
            HttpResponse<String> utxos = HTTP.send(HttpRequest.newBuilder(URI.create(base + "txs/" + txHash
                    + "/utxos")).GET().timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
            if (utxos.statusCode() != 200) return Optional.empty();
            ObjectNode out = (ObjectNode) JSON.readTree(utxos.body());
            Optional<com.bloxbean.cardano.yaci.helper.model.Transaction> found = transaction(base, txHash);
            Map<String, com.bloxbean.cardano.yaci.core.model.TransactionInput> references = new TreeMap<>();
            if (found.isPresent() && found.get().getBody().getReferenceInputs() != null) {
                for (var reference : found.get().getBody().getReferenceInputs()) {
                    references.put(reference.getTransactionId() + "#" + reference.getIndex(), reference);
                }
            }
            ArrayNode inputs = out.withArray("inputs");
            for (var reference : references.values()) {
                JsonNode made = JSON.readTree(get(base + "txs/" + reference.getTransactionId() + "/utxos"));
                for (JsonNode output : made.path("outputs")) {
                    if (output.path("output_index").asInt(-1) != reference.getIndex()) continue;
                    ObjectNode input = output.deepCopy();
                    input.put("tx_hash", reference.getTransactionId());
                    input.put("output_index", reference.getIndex());
                    input.put("collateral", false);
                    input.put("reference", true);
                    inputs.add(input);
                }
            }
            return Optional.of(JSON.writeValueAsBytes(out));
        }

        /** The transaction from its block, fetched over node-to-node; empty when the upstream does not know it. */
        private Optional<com.bloxbean.cardano.yaci.helper.model.Transaction> transaction(String base, String txHash)
                throws Exception {
            var cached = txs.get(txHash);
            if (cached != null) return Optional.of(cached);
            HttpResponse<String> tx = HTTP.send(HttpRequest.newBuilder(URI.create(base + "txs/" + txHash)).GET()
                    .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
            if (tx.statusCode() != 200) return Optional.empty();
            JsonNode content = JSON.readTree(tx.body());
            String block = content.path("block").asText(content.path("block_hash").asText(""));
            long slot = content.path("slot").asLong(-1);
            if (block.length() != 64 || slot < 0) {
                throw new IllegalStateException("txs/" + txHash + " names no block hash and slot");
            }
            com.bloxbean.cardano.yaci.helper.model.Transaction found = null;
            for (var candidate : fetch(slot, block)) {
                if (candidate.getTxHash().equals(txHash)) found = candidate;
            }
            if (found == null) throw new IllegalStateException("block " + block + " does not hold " + txHash);
            txs.put(txHash, found);
            return Optional.of(found);
        }

        private synchronized List<com.bloxbean.cardano.yaci.helper.model.Transaction> fetch(long slot, String hash)
                throws Exception {
            for (int attempt = 0; ; attempt++) {
                if (sync == null || !sync.isRunning()) {
                    sync = new com.bloxbean.cardano.yaci.helper.BlockRangeSync(host, port, NETWORK_MAGIC);
                    sync.start(new com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener() {
                        @Override
                        public void onBlock(com.bloxbean.cardano.yaci.core.model.Era era,
                                            com.bloxbean.cardano.yaci.core.model.Block block,
                                            List<com.bloxbean.cardano.yaci.helper.model.Transaction> txs) {
                            var waiting = pending;
                            if (waiting != null) waiting.complete(txs);
                        }

                        @Override
                        public void noBlockFound(com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point from,
                                                 com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point to) {
                            var waiting = pending;
                            if (waiting != null) waiting.completeExceptionally(
                                    new IllegalStateException("no block at " + from));
                        }
                    });
                }
                pending = new java.util.concurrent.CompletableFuture<>();
                var point = new com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point(slot, hash);
                try {
                    sync.fetch(point, point);
                    return pending.get(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception failure) {
                    try {
                        sync.stop();
                    } catch (RuntimeException ignored) {
                        // reopened on the next attempt
                    }
                    sync = null;
                    if (attempt >= 2) throw failure;
                }
            }
        }
    }

    // ------------------------------------------------------------------ the DevKit throughput pilot

    /**
     * {@code tp ...}: the load tool of {@code devkit-throughput-pilot.sh} ({@code DEVKIT_THROUGHPUT_PILOT.md}). Its
     * load accounts are keys derived from an index (and {@code GW_KEYSET}, {@code GW_SEED_SALT}); they hold no L1
     * funds, only ledger balances transferred to them. Intents are submitted at a fixed offered rate with many in
     * flight ({@code GW_TP_INFLIGHT}, default 512; signing on {@code GW_TP_SIGNERS} threads, default 8), round-robin
     * over {@code GW_TP_INGRESS} (comma-separated {@code /api/v1/app-chain/} bases, default {@code GW_APP}). Every
     * {@code sampleEvery}-th accepted submission is followed on the receipts route of {@code GW_APP} until its receipt
     * is indexed (submit-to-final latency, polled every 200 ms).
     * <pre>
     *   tp register &lt;first&gt; &lt;count&gt; &lt;rate&gt;
     *   tp fund &lt;wallet&gt; &lt;first&gt; &lt;count&gt; &lt;lovelace&gt; &lt;units&gt; &lt;rate&gt;
     *   tp load &lt;seconds&gt; &lt;rate&gt; &lt;senders&gt; &lt;recipients&gt; &lt;sampleEvery&gt; &lt;samples.jsonl&gt;
     *           [label]
     *   tp deposits &lt;out.jsonl&gt; &lt;user:vault:qty&gt;...          (one deposit each, submitted together)
     *   tp withdrawals &lt;out.jsonl&gt; &lt;spacingMs&gt; &lt;user:vault:amount:vaultLovelace&gt;...
     *   tp blocks &lt;fromHeight&gt; &lt;toHeight&gt; &lt;out.jsonl&gt;
     *   tp pubstats &lt;fileStoreDir&gt;     (every change set's and checkpoint's size and entries, one JSON line each)
     * </pre>
     * L1 times come from {@code DEVKIT_STORE} (Yaci Store, default {@code http://localhost:8080/api/v1/}).
     */
    static final class ThroughputPilot {
        static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .executor(java.util.concurrent.Executors.newFixedThreadPool(16, ThroughputPilot::daemon)).build();
        static final Map<Integer, Account> ACCOUNTS = new java.util.concurrent.ConcurrentHashMap<>();

        record Account(byte[] seed, byte[] pub, byte[] raw, byte[] accountId) {
        }

        record Intent(Hash32 id, byte[] request) {
        }

        /** Every pool of the tool runs daemon threads, so the command exits when it is done. */
        static Thread daemon(Runnable task) {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }

        static Account account(int index) {
            return ACCOUNTS.computeIfAbsent(index, i -> {
                byte[] seed = Blake2bUtil.blake2bHash256(cat(ascii("yano-x-throughput-pilot"), new byte[] {
                        (byte) KEYSET, (byte) SEED_SALT, (byte) (i >>> 24), (byte) (i >>> 16), (byte) (i >>> 8),
                        (byte) (int) i}));
                byte[] pub = KeyGenUtil.getPublicKeyFromPrivateKey(seed);
                byte[] raw = new Address(AddressProvider.getEntAddress(Credential.fromKey(
                        Blake2bUtil.blake2bHash224(pub)), Networks.testnet()).getAddress()).getBytes();
                return new Account(seed, pub, raw, WalletAuthorizer.accountId(CardanoCredential.fromAddress(raw)));
            });
        }

        static Account wallet(String name) {
            return new Account(seed(name), pub(name), rawAddress(name), accountId(name));
        }

        static Intent intent(IntentEnvelopeV1.Domain domain, String topic, Account from, String action, byte[] body) {
            byte[] nonce = new byte[16];
            java.util.concurrent.ThreadLocalRandom.current().nextBytes(nonce);
            byte[] envelope = new IntentEnvelopeV1(domain, action, from.accountId(), new IntentEnvelopeV1.Owner(),
                    nonce, System.currentTimeMillis() + 300_000, body).encode();
            byte[][] cose = signData(from.seed(), from.pub(), from.raw(), envelope);
            byte[] message = new PaymentsMessageV1.Owner(cose[0], cose[1]).encode();
            String request = "{\"topic\":\"" + topic + "\",\"bodyHex\":\"" + HEX.formatHex(message) + "\"}";
            return new Intent(GatewayIds.intentId(envelope), request.getBytes(StandardCharsets.UTF_8));
        }

        static void run(String[] args) throws Exception {
            IntentEnvelopeV1.Domain domain = intentDomain();
            String topic = intentTopic();
            switch (args[0]) {
                case "register" -> {
                    int first = Integer.parseInt(args[1]);
                    System.out.println(drive(Double.parseDouble(args[3]), Integer.parseInt(args[2]), 0,
                            i -> intent(domain, topic, account(first + i), "REGISTER_ACCOUNT",
                                    PaymentsBodies.REGISTER_ACCOUNT), 50, null, "register"));
                }
                case "fund" -> {
                    Account from = wallet(args[1]);
                    int first = Integer.parseInt(args[2]);
                    BigInteger lovelace = new BigInteger(args[4]);
                    BigInteger units = new BigInteger(args[5]);
                    AssetId ada = asset(0);
                    AssetId token = asset(1);
                    System.out.println(drive(Double.parseDouble(args[6]), 2 * Integer.parseInt(args[3]), 0,
                            i -> intent(domain, topic, from, AssetPaymentsContract.TRANSFER,
                                    new PaymentsBodies.Transfer(i % 2 == 0 ? ada : token,
                                            account(first + i / 2).accountId(), i % 2 == 0 ? lovelace : units)
                                            .encode()), 50, null, "fund"));
                }
                case "load" -> {
                    long seconds = Long.parseLong(args[1]);
                    double rate = Double.parseDouble(args[2]);
                    int senders = Integer.parseInt(args[3]);
                    int recipients = Integer.parseInt(args[4]);
                    int sampleEvery = Integer.parseInt(args[5]);
                    Path out = Path.of(args[6]);
                    BigInteger amount = BigInteger.ONE;
                    AssetId[] assets = {asset(0), asset(1)};
                    for (int i = 0; i < Math.max(senders, recipients); i++) account(i);
                    System.out.println(drive(rate, 0, seconds * 1000, i -> {
                        int sender = i % senders;
                        // A recipient other than the sender, spread over the recipients (a fixed stride).
                        int recipient = (int) ((sender + 1 + (long) (i / senders) * 7919) % recipients);
                        if (recipient == sender) recipient = (recipient + 1) % recipients;
                        return intent(domain, topic, account(sender), AssetPaymentsContract.TRANSFER,
                                new PaymentsBodies.Transfer(assets[(i / senders) % 2], account(recipient).accountId(),
                                        amount).encode());
                    }, sampleEvery, out, args.length > 7 ? args[7] : "load"));
                }
                case "deposits" -> deposits(Path.of(args[1]), Arrays.copyOfRange(args, 2, args.length));
                case "withdrawals" -> withdrawals(Path.of(args[1]), Long.parseLong(args[2]),
                        Arrays.copyOfRange(args, 3, args.length));
                case "blocks" -> blocks(Long.parseLong(args[1]), Long.parseLong(args[2]), Path.of(args[3]));
                case "pubstats" -> pubStats(Path.of(args[1]));
                default -> throw new IllegalArgumentException("tp register|fund|load|deposits|withdrawals|blocks"
                        + "|pubstats");
            }
        }

        static List<String> ingress() {
            String list = System.getenv().getOrDefault("GW_TP_INGRESS", app());
            List<String> out = new ArrayList<>();
            for (String base : list.split(",")) out.add(base.endsWith("/") ? base : base + "/");
            return out;
        }

        static long percentile(List<Long> sorted, double p) {
            return sorted.isEmpty() ? -1 : sorted.get(Math.max(0, (int) Math.ceil(p * sorted.size()) - 1));
        }

        static ObjectNode distribution(List<Long> values) {
            List<Long> sorted = new ArrayList<>(values);
            sorted.sort(null);
            ObjectNode out = JSON.createObjectNode();
            out.put("n", sorted.size());
            if (sorted.isEmpty()) return out;
            out.put("min", sorted.get(0));
            out.put("p50", percentile(sorted, 0.50));
            out.put("p95", percentile(sorted, 0.95));
            out.put("p99", percentile(sorted, 0.99));
            out.put("max", sorted.get(sorted.size() - 1));
            return out;
        }

        static JsonNode tip() {
            try {
                return JSON.readTree(get(app() + "tip"));
            } catch (Exception unavailable) {
                return JSON.createObjectNode().put("error", unavailable.getClass().getSimpleName());
            }
        }

        /**
         * Submits {@code count} intents (or as many as {@code durationMs} allows) at {@code rate} per second, and
         * follows every {@code sampleEvery}-th accepted one to its receipt. Returns the run's summary.
         */
        static String drive(double rate, long count, long durationMs, java.util.function.IntFunction<Intent> make,
                            int sampleEvery, Path samplesOut, String label) throws Exception {
            List<String> bases = ingress();
            int maxInFlight = Integer.parseInt(System.getenv().getOrDefault("GW_TP_INFLIGHT", "512"));
            java.util.concurrent.Semaphore inFlight = new java.util.concurrent.Semaphore(maxInFlight);
            java.util.concurrent.ExecutorService signers = java.util.concurrent.Executors.newFixedThreadPool(
                    Integer.parseInt(System.getenv().getOrDefault("GW_TP_SIGNERS", "8")), ThroughputPilot::daemon);
            java.util.concurrent.ScheduledExecutorService pollers =
                    java.util.concurrent.Executors.newScheduledThreadPool(8, ThroughputPilot::daemon);
            Map<String, java.util.concurrent.atomic.AtomicLong> statuses =
                    new java.util.concurrent.ConcurrentHashMap<>();
            List<Long> postMs = java.util.Collections.synchronizedList(new ArrayList<>());
            List<ObjectNode> samples = java.util.Collections.synchronizedList(new ArrayList<>());
            java.util.concurrent.atomic.AtomicLong pending = new java.util.concurrent.atomic.AtomicLong();
            java.util.concurrent.atomic.AtomicLong accepted = new java.util.concurrent.atomic.AtomicLong();
            long backpressure = 0;
            JsonNode tipBefore = tip();
            long start = System.currentTimeMillis();
            long n = 0;
            while (true) {
                long elapsed = System.currentTimeMillis() - start;
                if (durationMs > 0 && elapsed >= durationMs || count > 0 && n >= count) break;
                long due = (long) (elapsed * rate / 1000.0) + 1;
                if (count > 0) due = Math.min(due, count);
                if (n >= due) {
                    java.util.concurrent.locks.LockSupport.parkNanos(500_000);
                    continue;
                }
                if (!inFlight.tryAcquire()) {
                    backpressure++;
                    inFlight.acquire();
                }
                final int index = (int) n++;
                signers.execute(() -> {
                    Intent intent;
                    try {
                        intent = make.apply(index);
                    } catch (RuntimeException failed) {
                        inFlight.release();
                        statuses.computeIfAbsent("build " + failed.getClass().getSimpleName(),
                                k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
                        return;
                    }
                    String base = bases.get(index % bases.size());
                    long submitMs = System.currentTimeMillis();
                    long t0 = System.nanoTime();
                    HttpRequest request = HttpRequest.newBuilder(URI.create(base + "messages"))
                            .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                            .header("X-API-Key", API_KEY).POST(HttpRequest.BodyPublishers.ofByteArray(intent.request()))
                            .build();
                    CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete((response, error) -> {
                        inFlight.release();
                        postMs.add((System.nanoTime() - t0) / 1_000_000);
                        int status = error != null ? -1 : response.statusCode();
                        String key = status >= 200 && status < 300 ? String.valueOf(status)
                                : status + " " + (error != null ? error.getClass().getSimpleName()
                                        : response.body().replaceAll("\\s+", " ")
                                                .substring(0, Math.min(100, response.body().length())));
                        statuses.computeIfAbsent(key, k -> new java.util.concurrent.atomic.AtomicLong())
                                .incrementAndGet();
                        if (status >= 200 && status < 300) {
                            long seq = accepted.incrementAndGet();
                            if (samplesOut != null && seq % sampleEvery == 0) {
                                pending.incrementAndGet();
                                pollers.schedule(new ReceiptPoll(intent.id(), submitMs, pollers, samples, pending),
                                        200, java.util.concurrent.TimeUnit.MILLISECONDS);
                            }
                        }
                    });
                });
            }
            long submitEnd = System.currentTimeMillis();
            inFlight.tryAcquire(maxInFlight, 120, java.util.concurrent.TimeUnit.SECONDS);
            long drainEnd = System.currentTimeMillis();
            JsonNode tipAfter = tip();
            long waitUntil = System.currentTimeMillis() + 240_000;
            while (pending.get() > 0 && System.currentTimeMillis() < waitUntil) Thread.sleep(200);
            signers.shutdownNow();
            pollers.shutdownNow();
            List<Long> finality = new ArrayList<>();
            Map<String, Integer> outcomes = new TreeMap<>();
            List<Long> recordBytes = new ArrayList<>();
            synchronized (samples) {
                for (ObjectNode sample : samples) {
                    outcomes.merge(sample.path("outcome").asText("TIMEOUT") + (sample.path("reason").isTextual()
                            && !sample.path("reason").asText().isEmpty() ? "(" + sample.path("reason").asText() + ")"
                            : ""), 1, Integer::sum);
                    if (sample.has("finalMs")) finality.add(sample.path("finalMs").asLong());
                    if (sample.has("recordBytes")) recordBytes.add(sample.path("recordBytes").asLong());
                }
                if (samplesOut != null) {
                    StringBuilder lines = new StringBuilder();
                    for (ObjectNode sample : samples) lines.append(sample.toString()).append('\n');
                    Files.writeString(samplesOut, lines.toString());
                }
            }
            ObjectNode out = JSON.createObjectNode();
            out.put("label", label);
            out.put("targetRate", rate);
            out.put("startMs", start);
            out.put("submitEndMs", submitEnd);
            out.put("submitted", n);
            out.put("offeredPerS", 1000.0 * n / Math.max(1, submitEnd - start));
            out.put("acceptedHttp", accepted.get());
            out.put("acceptedHttpPerS", 1000.0 * accepted.get() / Math.max(1, drainEnd - start));
            out.put("generatorBackpressure", backpressure);
            out.set("httpStatuses", JSON.valueToTree(new TreeMap<>(statuses)));
            synchronized (postMs) {
                out.set("postMs", distribution(postMs));
            }
            out.set("submitToFinalMs", distribution(finality));
            out.set("sampleOutcomes", JSON.valueToTree(outcomes));
            out.set("receiptRecordBytes", distribution(recordBytes));
            out.set("tipBefore", tipBefore);
            out.set("tipAfter", tipAfter);
            return out.toString();
        }

        /** Follows one submitted intent until its receipt is indexed (or 180 s pass). */
        record ReceiptPoll(Hash32 id, long submitMs, java.util.concurrent.ScheduledExecutorService pollers,
                           List<ObjectNode> samples, java.util.concurrent.atomic.AtomicLong pending)
                implements Runnable {
            @Override
            public void run() {
                long now = System.currentTimeMillis();
                try {
                    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(plugin()
                                    + "payments/receipts/" + id.hex())).timeout(Duration.ofSeconds(30)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    long seen = System.currentTimeMillis();
                    JsonNode view = response.statusCode() == 200 ? JSON.readTree(response.body()) : null;
                    if (view != null && view.path("found").asBoolean(false)) {
                        ObjectNode sample = JSON.createObjectNode();
                        sample.put("intentId", id.hex());
                        sample.put("submitMs", submitMs);
                        sample.put("seenMs", seen);
                        sample.put("finalMs", seen - submitMs);
                        sample.put("outcome", view.path("receipt").path("outcome").asText());
                        sample.put("reason", view.path("receipt").path("reason").asText(""));
                        sample.put("height", view.path("receipt").path("height").asLong());
                        sample.put("rootKind", view.path("root").path("kind").asText());
                        sample.put("recordBytes", view.path("proof").path("recordCborHex").asText("").length() / 2);
                        samples.add(sample);
                        pending.decrementAndGet();
                        return;
                    }
                } catch (Exception transientFailure) {
                    // retried below
                }
                if (now - submitMs > 180_000) {
                    ObjectNode sample = JSON.createObjectNode();
                    sample.put("intentId", id.hex());
                    sample.put("submitMs", submitMs);
                    sample.put("outcome", "TIMEOUT");
                    samples.add(sample);
                    pending.decrementAndGet();
                    return;
                }
                try {
                    pollers.schedule(this, 200, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.RejectedExecutionException closed) {
                    pending.decrementAndGet();
                }
            }
        }

        static String store() {
            String base = System.getenv().getOrDefault("DEVKIT_STORE", "http://localhost:8080/api/v1/");
            return base.endsWith("/") ? base : base + "/";
        }

        /** The L1 block of a transaction as Yaci Store sees it: {block, blockTimeMs}, or null while it has none. */
        static ObjectNode l1Tx(String hash) {
            try {
                HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(store() + "txs/" + hash))
                        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) return null;
                JsonNode tx = JSON.readTree(response.body());
                if (!tx.has("block_height") && !tx.has("block")) return null;
                ObjectNode out = JSON.createObjectNode();
                out.put("block", tx.path("block_height").asLong(tx.path("block").asLong()));
                // Yaci Store's txs/{h} has no block time: the slot's start (1 s slots from the slot-zero time).
                out.put("blockTimeMs", tx.has("block_time") ? tx.path("block_time").asLong() * 1000
                        : Long.parseLong(need("genesis-time-ms")) + tx.path("slot").asLong() * slotLengthMs());
                out.put("slot", tx.path("slot").asLong());
                return out;
            } catch (Exception unavailable) {
                return null;
            }
        }

        /** Deposits (one per user, submitted together), each followed until the ledger records it. */
        static void deposits(Path out, String[] specs) throws Exception {
            List<ObjectNode> rows = new ArrayList<>();
            for (String spec : specs) {
                String[] p = spec.split(":");
                String user = p[0];
                int v = Integer.parseInt(p[1]);
                BigInteger quantity = new BigInteger(p[2]);
                DepositDatumV1 datum = new DepositDatumV1(accountId(user), rawAddress(user), keyHash(user));
                com.bloxbean.cardano.client.plutus.spec.PlutusData plutus =
                        com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum.encode());
                List<Amount> amounts = v == 0 ? List.of(Amount.lovelace(quantity))
                        : List.of(Amount.lovelace(BigInteger.valueOf(2_000_000)), Amount.asset(tokenUnit(), quantity));
                Tx tx = new Tx().payToContract(need("vault." + v + ".address"), amounts, plutus)
                        .from(walletAddress(user));
                long submitMs = System.currentTimeMillis();
                String hash = submit("tp-deposit-" + user + "-" + v + "-" + submitMs, builder().compose(tx)
                        .mergeOutputs(false).withSigner(SignerProviders.signerFrom(secret(user))));
                ObjectNode row = JSON.createObjectNode();
                row.put("user", user);
                row.put("vault", v);
                row.put("quantity", quantity.toString());
                row.put("tx", hash);
                row.put("submitMs", submitMs);
                rows.add(row);
            }
            long deadline = System.currentTimeMillis() + 600_000;
            while (System.currentTimeMillis() < deadline) {
                boolean done = true;
                for (ObjectNode row : rows) {
                    if (row.has("recordedMs")) continue;
                    done = false;
                    long now = System.currentTimeMillis();
                    if (!row.has("l1SeenMs")) {
                        ObjectNode l1 = l1Tx(row.path("tx").asText());
                        if (l1 != null) {
                            row.put("l1SeenMs", now);
                            row.setAll(l1);
                        }
                    }
                    JsonNode record = JSON.readTree(depositRecord(row.path("vault").asInt(), row.path("tx").asText(),
                            0));
                    if (record.has("status")) {
                        row.put("recordedMs", System.currentTimeMillis());
                        row.put("status", record.path("status").asText());
                        row.put("recordHeight", record.path("height").asLong());
                        if (!row.has("l1SeenMs")) {
                            ObjectNode l1 = l1Tx(row.path("tx").asText());
                            if (l1 != null) row.setAll(l1);
                        }
                    }
                }
                if (done) break;
                Thread.sleep(250);
            }
            StringBuilder lines = new StringBuilder();
            for (ObjectNode row : rows) {
                if (row.has("recordedMs") && row.has("blockTimeMs")) {
                    row.put("l1BlockToCreditedMs", row.path("recordedMs").asLong() - row.path("blockTimeMs").asLong());
                    row.put("submitToCreditedMs", row.path("recordedMs").asLong() - row.path("submitMs").asLong());
                }
                if (row.has("recordedMs") && row.has("l1SeenMs")) {
                    row.put("l1SeenToCreditedMs", row.path("recordedMs").asLong() - row.path("l1SeenMs").asLong());
                }
                lines.append(row.toString()).append('\n');
                System.out.println(row);
            }
            Files.writeString(out, lines.toString(), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        }

        /** Withdrawals, one every {@code spacingMs}, each followed through reservation, Settle on L1 and PAID. */
        static void withdrawals(Path out, long spacingMs, String[] specs) throws Exception {
            List<ObjectNode> rows = new ArrayList<>();
            for (String spec : specs) {
                String[] p = spec.split(":");
                int v = Integer.parseInt(p[1]);
                byte[] body = new PaymentsBodies.RequestWithdrawal(vaultId(v), rawAddress(p[0]), new BigInteger(p[2]),
                        new BigInteger(p[3])).encode();
                ObjectNode submitted = submitIntent(p[0], AssetPaymentsContract.REQUEST_WITHDRAWAL, body);
                ObjectNode row = JSON.createObjectNode();
                row.put("user", p[0]);
                row.put("vault", v);
                row.put("amount", p[2]);
                row.put("intentId", submitted.path("intentId").asText());
                row.put("submitMs", submitted.path("submittedAtMs").asLong());
                rows.add(row);
                // Every submitted withdrawal is followed while the next one waits its turn.
                long next = System.currentTimeMillis() + spacingMs;
                while (System.currentTimeMillis() < next) {
                    pollWithdrawals(rows);
                    Thread.sleep(500);
                }
            }
            long deadline = System.currentTimeMillis() + 1_200_000;
            while (System.currentTimeMillis() < deadline && !pollWithdrawals(rows)) Thread.sleep(500);
            StringBuilder lines = new StringBuilder();
            for (ObjectNode row : rows) {
                if (row.has("resolvedTx") && !row.path("resolvedTx").asText().isEmpty()) {
                    ObjectNode l1 = l1Tx(row.path("resolvedTx").asText());
                    if (l1 != null) {
                        row.put("settleBlock", l1.path("block").asLong());
                        row.put("settleBlockTimeMs", l1.path("blockTimeMs").asLong());
                        long settleMs = l1.path("blockTimeMs").asLong();
                        row.put("reservedToSettleMs", settleMs - row.path("reservedAtMs").asLong());
                        row.put("settleToPaidSeenMs", row.path("paidSeenMs").asLong() - settleMs);
                    }
                    long paidMs = row.path("paidSeenMs").asLong();
                    row.put("reservedToPaidSeenMs", paidMs - row.path("reservedAtMs").asLong());
                    row.put("submitToPaidSeenMs", row.path("paidSeenMs").asLong() - row.path("submitMs").asLong());
                }
                lines.append(row.toString()).append('\n');
                System.out.println(row);
            }
            Files.writeString(out, lines.toString(), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        }

        /** One pass over the withdrawals still in flight; true once every one is resolved or failed. */
        static boolean pollWithdrawals(List<ObjectNode> rows) throws Exception {
            boolean done = true;
            for (ObjectNode row : rows) {
                if (row.has("paidSeenMs") || row.has("failed")) continue;
                done = false;
                if (!row.has("claimId")) {
                    JsonNode view = JSON.readTree(get(plugin() + "payments/receipts/"
                            + row.path("intentId").asText()));
                    if (!view.path("found").asBoolean(false)) continue;
                    row.put("receiptSeenMs", System.currentTimeMillis());
                    row.put("outcome", view.path("receipt").path("outcome").asText());
                    JsonNode claim = view.path("withdrawals").path(0);
                    if (claim.isMissingNode()) {
                        row.put("failed", view.path("receipt").path("reason").asText("no claim"));
                        continue;
                    }
                    row.put("claimId", claim.path("claimId").asText());
                    row.put("reservedHeight", claim.path("reservedHeight").asLong());
                    row.put("reservedAtMs", claim.path("reservedAtMs").asLong());
                }
                ObjectNode claim = claimJson(Hash32.ofHex(row.path("claimId").asText()));
                String status = claim.path("status").asText();
                if (!status.equals("RESERVED")) {
                    row.put("paidSeenMs", System.currentTimeMillis());
                    row.put("status", status);
                    row.put("resolvedTx", claim.path("resolvedTx").asText(""));
                    row.put("resolvedHeight", claim.path("resolvedHeight").asLong());
                }
            }
            return done;
        }

        /** Every change set (bytes, entries) and checkpoint (parts, bytes, entries) in a file store. */
        static void pubStats(Path store) throws Exception {
            List<Path> files;
            try (var walk = Files.walk(store)) {
                files = walk.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".ysnap")).sorted().toList();
            }
            for (Path file : files) {
                ObjectNode row = JSON.createObjectNode();
                row.put("mtimeMs", Files.getLastModifiedTime(file).toMillis());
                row.put("bytes", Files.size(file));
                String name = store.relativize(file).toString();
                if (name.contains("/cs/")) {
                    row.put("kind", "change-set");
                    try (InputStream in = Files.newInputStream(file)) {
                        row.put("entries", org.yanoproject.x.framework.publication.ChangeSets.read(in, Long.MAX_VALUE)
                                .header().entryCount());
                    }
                } else if (name.endsWith("manifest.ysnap")) {
                    CheckpointManifest manifest = CheckpointManifest.decode(Files.readAllBytes(file));
                    row.put("kind", "checkpoint");
                    row.put("entries", manifest.entryCount());
                    row.put("parts", manifest.parts().size());
                    row.put("partBytes", manifest.parts().stream().mapToLong(CheckpointManifest.PartRef::size).sum());
                } else {
                    continue;
                }
                row.put("name", name.substring(name.lastIndexOf('/', name.lastIndexOf('/') - 1) + 1));
                System.out.println(row);
            }
        }

        /** The block summaries from {@code from} to {@code to} (GW_APP's blocks route), one JSON line each. */
        static void blocks(long from, long to, Path out) throws Exception {
            StringBuilder lines = new StringBuilder();
            long next = from;
            while (next <= to) {
                JsonNode page = JSON.readTree(get(app() + "blocks?from=" + next + "&limit=100"));
                JsonNode list = page.isArray() ? page : page.path("blocks");
                if (!list.isArray() || list.isEmpty()) break;
                long last = next - 1;
                for (JsonNode block : list) {
                    long height = block.path("height").asLong(block.path("blockNumber").asLong());
                    if (height < next || height > to) continue;
                    lines.append(block.toString()).append('\n');
                    last = Math.max(last, height);
                }
                if (last < next) break;
                next = last + 1;
            }
            Files.writeString(out, lines.toString());
        }
    }

    private GatewayDevnet() {
    }
}
