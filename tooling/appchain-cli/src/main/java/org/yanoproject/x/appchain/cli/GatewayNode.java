package org.yanoproject.x.appchain.cli;

import org.yanoproject.x.appchain.formats.SealedApp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import com.bloxbean.cardano.client.common.model.Network;
import org.yanoproject.x.appchain.formats.Ed25519;
import org.yanoproject.x.appchain.gateway.Wallets;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;

/**
 * A gateway chain's node-local executor settings (ADR-072 D5): the L1 slot clock, which every member needs to bound
 * what it co-signs, and the reference-script outpoints {@code gateway verify} writes after deploy. They live in
 * {@code gateway/<app>/<chain>.node.json} and reach {@code config/node.yaml} through {@link NodeConfig}, like the
 * anchoring role; {@code config/local.yaml} stays the operator's own.
 */
final class GatewayNode {
    static final String EXECUTOR = "effects.executors.asset-settlement.";
    static final String SEED_TX = "gateway.seed-tx";
    static final String EXECUTOR_ENABLED = "effects.executor.enabled";
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private GatewayNode() {
    }

    static boolean planned(SealedApp.ChainGenesis chain) {
        return chain.settings().containsKey(SEED_TX);
    }

    static Path file(NodeDir node, String app, String chain) {
        return node.path("gateway", app, chain + ".node.json");
    }

    /** The executor settings this node adds for a planned chain, keys relative to the chain prefix. */
    static Map<String, String> chainSettings(NodeDir node, String network, String app,
                                             SealedApp.ChainGenesis chain) {
        Map<String, String> settings = new TreeMap<>();
        if (!planned(chain)) return settings;
        // ADR-072 D5: every member runs the settlement executor from the start: it co-signs, runs the forced-inbox
        // guard and reconciliation, and settles once gateway verify or gateway role has written its outpoints.
        settings.put(EXECUTOR_ENABLED, "true");
        Map<String, String> clock = slotClock(node, network);
        clock.forEach((key, value) -> settings.put(EXECUTOR + key, value));
        // A DevKit seal bounds the anchor's validity by DevKit's forecast horizon; Settle, Accept and relayed Exit
        // transactions take the same bound (their 600-slot default reaches past it), within what the executor allows.
        String horizonBound = chain.settings().get("anchor.validity-slots");
        if (DevKit.is(network) && horizonBound != null) {
            settings.put(EXECUTOR + "validity-window-slots", Long.toString(settlementWindow(Long.parseLong(horizonBound),
                    Long.parseLong(clock.get("slot.length-ms")))));
        }
        stored(node, app, chain.id()).forEach((key, value) -> settings.put(EXECUTOR + key, value));
        return settings;
    }

    /** The executor's bounds on a settlement window: at least 10 slots, at most 10 minutes of slots. */
    static long settlementWindow(long horizonSlots, long slotLengthMs) {
        return Math.max(10, Math.min(horizonSlots, 600_000 / slotLengthMs));
    }

    /** The stored executor settings (relative to {@code effects.executors.asset-settlement.}). */
    static Map<String, String> stored(NodeDir node, String app, String chain) {
        Path file = file(node, app, chain);
        if (!Files.isRegularFile(file)) return Map.of();
        try {
            return JSON.readValue(file.toFile(), new TypeReference<TreeMap<String, String>>() { });
        } catch (IOException error) {
            throw CliException.failure("Cannot read " + file + ": " + error.getMessage());
        }
    }

    static void store(NodeDir node, String app, String chain, Map<String, String> values) {
        Map<String, String> merged = new TreeMap<>(stored(node, app, chain));
        merged.putAll(values);
        replace(node, app, chain, merged);
    }

    private static void replace(NodeDir node, String app, String chain, Map<String, String> values) {
        try {
            NodeDir.write(file(node, app, chain), JSON.writeValueAsString(new TreeMap<>(values)) + "\n");
        } catch (IOException error) {
            throw CliException.failure("Cannot write " + file(node, app, chain) + ": " + error.getMessage());
        }
    }

    /** The settlement roles {@code gateway role} sets (ADR-072 D5 step 10); every member co-signs without one. */
    enum Role {
        OWNER, RELAYER;

        static Role of(String text) {
            return switch (text == null ? "" : text) {
                case "owner" -> OWNER;
                case "relayer" -> RELAYER;
                default -> throw CliException.usage("gateway role takes owner or relayer");
            };
        }
    }

    /**
     * The stored executor settings with {@code role} added: the owner builds and submits with its fee wallet (and
     * relays with the same wallet when it relays); a relaying non-owner pays its relayed exits from it. Both keep the
     * latest TTL they submitted in {@code pendingTtlFile}, so a restart does not wait out the longest window.
     */
    static Map<String, String> withRole(Map<String, String> stored, Role role, String feeKeyFile,
                                        String pendingTtlFile) {
        Map<String, String> settings = new TreeMap<>(stored);
        settings.put("pending-ttl-file", pendingTtlFile);
        if (role == Role.OWNER) {
            settings.put("owner", "true");
            settings.put("fee-wallet.key-file", feeKeyFile);
            settings.remove("exit-relayer.fee-wallet.key-file");
        } else {
            settings.put("exit-relayer.enabled", "true");
            if (!"true".equals(settings.get("owner"))) settings.put("exit-relayer.fee-wallet.key-file", feeKeyFile);
        }
        return settings;
    }

    /**
     * The settlement fee wallet in {@code secrets/}, created when there is none. Only when this call creates the key, it
     * also writes the wallet's pending-TTL file (the name the executor reads: {@code <base>.<chain>.<first 4 bytes of
     * the key hash>}) with slot 0: a key created now has submitted nothing, so the executor's first start has nothing
     * to wait out. It writes none when the chain already has such a file for any wallet, and never over one. A key
     * that was already there gets no file, and the executor keeps its no-file startup grace.
     */
    static Wallets.Wallet feeWallet(NodeDir node, Network network, String chainId, Path pendingTtlBase,
                                    java.util.function.Consumer<Path> created) {
        Path key = node.path("secrets", GatewayCommand.FEE_KEY);
        if (Files.isRegularFile(key)) return Wallets.wallet(NodeDir.read(key).strip(), network);
        String seed = Ed25519.newSeed();
        NodeDir.writeSecret(key, seed + "\n");
        created.accept(key);
        Wallets.Wallet wallet = Wallets.wallet(seed, network); // the key generated here, never one found on disk
        Path file = pendingTtlFile(pendingTtlBase, chainId, wallet.address());
        try {
            Files.createDirectories(file.getParent());
            // A record of any earlier fee wallet on this chain (a key removed and created again on a node that built
            // settlements) may still have transactions to land: the executor then keeps its no-file grace.
            String chainPrefix = file.getFileName().toString();
            chainPrefix = chainPrefix.substring(0, chainPrefix.lastIndexOf('.') + 1);
            try (var siblings = Files.list(file.getParent())) {
                String prefix = chainPrefix;
                if (siblings.anyMatch(other -> other.getFileName().toString().startsWith(prefix))) return wallet;
            }
            Files.writeString(file, "0\n", StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        } catch (java.nio.file.FileAlreadyExistsException kept) {
            // never overwritten: the executor's own record wins
        } catch (IOException error) {
            throw CliException.failure("Cannot write " + file + ": " + error.getMessage());
        }
        return wallet;
    }

    /** The executor's pending-TTL file for {@code chainId} and the fee wallet at {@code address}. */
    static Path pendingTtlFile(Path base, String chainId, String address) {
        byte[] bytes = new com.bloxbean.cardano.client.address.Address(address).getBytes();
        return base.resolveSibling(base.getFileName() + "." + chainId.replaceAll("[^A-Za-z0-9._-]", "_") + "."
                + java.util.HexFormat.of().formatHex(bytes, 1, 5));
    }

    /** Records {@code role} in this node's executor settings for the chain. */
    static void role(NodeDir node, String app, String chain, Role role, String feeKeyFile, String pendingTtlFile) {
        replace(node, app, chain, withRole(stored(node, app, chain), role, feeKeyFile, pendingTtlFile));
    }

    /**
     * The settlement executor's settings this node runs a planned chain with, keys relative to
     * {@code effects.executors.asset-settlement.}: the sealed pins, the slot clock and what verify and role stored.
     */
    static Map<String, String> executorSettings(NodeDir node, String network, String app,
                                                SealedApp.ChainGenesis chain) {
        Map<String, String> settings = new TreeMap<>();
        chain.nodeSettings().forEach((key, value) -> {
            if (key.startsWith(EXECUTOR)) settings.put(key.substring(EXECUTOR.length()), value);
        });
        chainSettings(node, network, app, chain).forEach((key, value) -> {
            if (key.startsWith(EXECUTOR)) settings.put(key.substring(EXECUTOR.length()), value);
        });
        return settings;
    }

    /** The chain's genesis data-availability mode and checkpoint interval, as the ledger reads them (ADR-059 r28). */
    static org.yanoproject.x.assets.contracts.ExitManifestV1.DataAvailability dataAvailability(
            SealedApp.ChainGenesis chain) {
        String prefix = "machines.asset-payments.data-availability.";
        String interval = chain.settings().getOrDefault(prefix + "checkpoint-interval-blocks", "86400");
        try {
            return new org.yanoproject.x.assets.contracts.ExitManifestV1.DataAvailability(
                    chain.settings().getOrDefault(prefix + "mode", "member-retention"), Long.parseLong(interval));
        } catch (NumberFormatException invalid) {
            throw CliException.failure("Chain " + chain.id() + " seals a checkpoint interval that is not a number: "
                    + interval);
        }
    }

    /**
     * The L1 slot clock of the network: a public network's Shelley start, or DevKit's from its genesis (slot zero at
     * its system start).
     */
    static Map<String, String> slotClock(NodeDir node, String network) {
        long zeroTime;
        long zeroSlot;
        long length = 1000;
        switch (network) {
            case "mainnet" -> {
                zeroTime = 1_596_059_091_000L;
                zeroSlot = 4_492_800L;
            }
            case "preprod" -> {
                zeroTime = 1_655_769_600_000L;
                zeroSlot = 86_400L;
            }
            case "preview" -> {
                zeroTime = 1_666_656_000_000L;
                zeroSlot = 0;
            }
            case DevKit.NETWORK -> {
                Path shelley = DevKit.directory(node).resolve("shelley-genesis.json");
                DevKit.SlotClock clock;
                try {
                    clock = DevKit.slotClock(Files.readAllBytes(shelley));
                } catch (IOException error) {
                    throw CliException.failure("Cannot read DevKit's Shelley genesis " + shelley + ": "
                            + error.getMessage());
                }
                zeroTime = clock.zeroTimeMs();
                zeroSlot = clock.zeroSlot();
                length = clock.lengthMs();
            }
            default -> throw CliException.failure("A gateway runs on devkit, preview, preprod or mainnet, not "
                    + network);
        }
        return Map.of("slot.zero-time-ms", Long.toString(zeroTime), "slot.zero-slot", Long.toString(zeroSlot),
                "slot.length-ms", Long.toString(length));
    }
}
