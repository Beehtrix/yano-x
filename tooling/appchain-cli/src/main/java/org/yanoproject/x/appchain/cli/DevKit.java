package org.yanoproject.x.appchain.cli;

import org.yanoproject.x.appchain.formats.SealedApp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Yaci DevKit as an application's L1 (ADR-072 D7): members are L1 clients of DevKit's node. How a node reaches DevKit
 * is node-local: its admin URL comes from {@code YANO_APPCHAIN_DEVKIT_URL} (DevKit's default otherwise), and the node
 * address and Yaci Store come from DevKit's admin API. DevKit's genesis files are read from that API, and the sealed
 * file records the SHA-256 of its Shelley genesis as the L1 network genesis id, as for public networks.
 */
final class DevKit {
    static final String NETWORK = "devkit";
    static final String URL_ENVIRONMENT = "YANO_APPCHAIN_DEVKIT_URL";
    static final String DEFAULT_URL = "http://localhost:10000";
    static final String GENESIS_ID = "observation.l1-network-genesis-id";
    static final List<String> ERAS = List.of("shelley", "byron", "alonzo", "conway");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** DevKit's coordinates, from its admin API. */
    record Info(String admin, long magic, String nodeHost, int nodePort, String storeUrl) {
    }

    private DevKit() {
    }

    static boolean is(String network) {
        return NETWORK.equals(network);
    }

    static String adminUrl() {
        String url = System.getenv(URL_ENVIRONMENT);
        url = url == null || url.isBlank() ? DEFAULT_URL : url.strip();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    static Info info() {
        String admin = adminUrl();
        JsonNode devnet = client(admin).get("/local-cluster/api/admin/devnet").orElseThrow(() -> CliException.failure(
                "Cannot reach Yaci DevKit at " + admin + "; start it, or set " + URL_ENVIRONMENT));
        String host = URI.create(admin).getHost();
        int nodePort = devnet.path("nodePort").asInt(3001);
        int storePort = devnet.path("yaciStorePort").asInt(8080);
        return new Info(admin, devnet.path("protocolMagic").asLong(), host, nodePort,
                "http://" + host + ":" + storePort + "/api/v1/");
    }

    /** The bytes of one of DevKit's genesis files. */
    static byte[] genesis(String era) {
        String admin = adminUrl();
        try {
            return client(admin).download("/local-cluster/api/admin/devnet/genesis/" + era);
        } catch (IOException unreachable) {
            throw CliException.failure("Cannot read DevKit's " + era + " genesis from " + admin + ": "
                    + unreachable.getMessage());
        }
    }

    /** The L1 network genesis id DevKit's nodes run: the SHA-256 of its Shelley genesis. */
    static String genesisId() {
        return sha256(genesis("shelley"));
    }

    /** DevKit's network magic, from its Shelley genesis. */
    static long magic(byte[] shelleyGenesis) {
        try {
            JsonNode magic = JSON.readTree(shelleyGenesis).path("networkMagic");
            if (!magic.canConvertToLong()) throw CliException.failure("DevKit's Shelley genesis has no networkMagic");
            return magic.asLong();
        } catch (IOException unreadable) {
            throw CliException.failure("DevKit's Shelley genesis is unreadable: " + unreadable.getMessage());
        }
    }

    /**
     * DevKit's slot clock from its Shelley genesis: slot zero at its system start, its slot length. A script anchor's
     * profile (version 2) needs it sealed on a network without built-in values (ADR-072 D7).
     */
    static Map<String, String> anchorSlotClock(byte[] shelleyGenesis) {
        SlotClock clock = slotClock(shelleyGenesis);
        return Map.of("anchor-profile.slot-zero", Long.toString(clock.zeroSlot()),
                "anchor-profile.slot-zero-time-ms", Long.toString(clock.zeroTimeMs()),
                "anchor-profile.slot-length-ms", Long.toString(clock.lengthMs()));
    }

    /** DevKit's slot clock: slot zero at the Shelley genesis's system start, one slot per {@code slotLength}. */
    record SlotClock(long zeroSlot, long zeroTimeMs, long lengthMs) {
    }

    static SlotClock slotClock(byte[] shelleyGenesis) {
        try {
            JsonNode genesis = JSON.readTree(shelleyGenesis);
            long zeroTime = java.time.Instant.parse(genesis.path("systemStart").asText()).toEpochMilli();
            long length = Math.round(genesis.path("slotLength").asDouble(1.0) * 1000);
            if (length <= 0) throw new IllegalArgumentException("slotLength " + genesis.path("slotLength"));
            return new SlotClock(0, zeroTime, length);
        } catch (IOException | RuntimeException unreadable) {
            throw CliException.failure("DevKit's Shelley genesis has no usable systemStart or slotLength: "
                    + unreadable.getMessage());
        }
    }

    /** The L1 network magic a plan is derived with on {@code network}: a public network's, or DevKit's. */
    static OptionalLong networkMagic(String network) {
        if (is(network)) return OptionalLong.of(magic(genesis("shelley")));
        return org.yanoproject.x.devtools.AppChainGenesisDerivations.networkMagic(network);
    }

    /** This node's copy of DevKit's genesis files. */
    static Path directory(NodeDir node) {
        return node.path("runtime", "devkit");
    }

    /**
     * Writes DevKit's genesis files into this node and refuses unless the Shelley genesis is the one the application
     * was sealed with ({@code sealedId}, or any when the application sealed none). Returns DevKit's network magic.
     */
    static long install(NodeDir node, String sealedId) {
        Path directory = directory(node);
        byte[] shelley = genesis("shelley");
        String id = sha256(shelley);
        if (sealedId != null && !sealedId.equals(id)) {
            throw CliException.failure("The DevKit at " + adminUrl() + " runs Shelley genesis " + id + ", but the"
                    + " application was sealed on DevKit genesis " + sealedId + "; point " + URL_ENVIRONMENT
                    + " at the DevKit the application was sealed on");
        }
        try {
            Files.createDirectories(directory);
            for (String era : ERAS) {
                byte[] bytes = "shelley".equals(era) ? shelley : genesis(era);
                Files.write(directory.resolve(era + "-genesis.json"), bytes);
            }
        } catch (IOException error) {
            throw CliException.failure("Cannot write DevKit's genesis into " + directory + ": " + error.getMessage());
        }
        return magic(shelley);
    }

    /** The genesis id an application sealed for DevKit, from any chain that records one. */
    static String sealedGenesisId(SealedApp.Genesis genesis) {
        return genesis.chains().stream().map(chain -> chain.settings().get(GENESIS_ID))
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** The node-local settings that make this node an L1 client of DevKit's node (as {@code devkit-demo.sh}). */
    static void clientSettings(Map<String, String> local, NodeDir node, Info info) {
        Path directory = directory(node);
        for (String era : ERAS) {
            local.put("yano.genesis." + era + "-genesis-file", directory.resolve(era + "-genesis.json").toString());
        }
        local.put("yano.history.projection.enabled", "false");
        local.put("yano.block-producer.enabled", "false");
        local.put("yano.dev-mode", "false");
        local.put("yano.client.enabled", "true");
        local.put("yano.remote.host", info.nodeHost());
        local.put("yano.remote.port", Integer.toString(info.nodePort()));
        local.put("yano.remote.protocol-magic", Long.toString(info.magic()));
    }

    /** Pays test ADA to an address from DevKit's faucet. */
    static void fund(String address, long ada) {
        client(adminUrl()).post("/local-cluster/api/addresses/topup", Map.of("address", address, "adaAmount", ada));
    }

    static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static NodeClient client(String admin) {
        return new NodeClient(admin, null);
    }
}
