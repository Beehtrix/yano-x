package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The two interchangeable nullifier-shard validators (ADR-059 D8c, r23). Both enforce the same rules on the same
 * datum, redeemer and parameters {@code (seedTxId, seedIndex)}; they differ only in their compiled bytes, so the shard
 * script hash and address depend on the backend. A deployment selects one with {@code shard-backend}, and the choice
 * is part of every member's pinned identity.
 *
 * <p>Carrier-token provenance: a shard script is its own one-shot thread policy, so its hash is the shard thread
 * policy id the vault pins, the shards' enterprise address, and the policy of the tokens {@code [i] ‖ vaultScriptHash}
 * it mints there with the empty root.
 *
 * <ul>
 *   <li>{@link #JULC} (default): {@code AssetShardValidator}, julc-compiled, with Yano X's copy of the MPF library.</li>
 *   <li>{@link #AIKEN}: {@code asset_shard.ak}, aiken-lang/merkle-patricia-forestry v2.1.0 behind Yano X's own
 *       proof-shape checks, the same rules as the julc backend.</li>
 * </ul>
 *
 * The templates are the on-chain module's committed artifacts, copied into this library at build time.
 */
public enum ShardBackend {
    JULC("julc", "AssetShardValidator.plutus.json", "ProgrammableShardValidator.plutus.json"),
    AIKEN("aiken", "AssetShardValidatorAiken.plutus.json", "ProgrammableShardValidatorAiken.plutus.json");

    /** The backend when {@code shard-backend} is not set. */
    public static final ShardBackend DEFAULT = JULC;

    static final String TEMPLATE_DIRECTORY = "META-INF/yano/asset-gateway/shard-templates/";
    private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

    private final String id;
    private final String resource;
    private final String programmableResource;
    private volatile byte[] template;
    private volatile byte[] programmableTemplate;

    ShardBackend(String id, String resource, String programmableResource) {
        this.id = id;
        this.resource = TEMPLATE_DIRECTORY + resource;
        this.programmableResource = TEMPLATE_DIRECTORY + programmableResource;
    }

    /** The setting value: {@code julc} or {@code aiken}. */
    public String id() {
        return id;
    }

    /** Parses a {@code shard-backend} value (case-sensitive, trimmed); a blank or absent value is the default. */
    public static ShardBackend parse(String value) {
        if (value == null || value.isBlank()) return DEFAULT;
        String trimmed = value.trim();
        for (ShardBackend backend : values()) {
            if (backend.id.equals(trimmed)) return backend;
        }
        throw new IllegalArgumentException("shard-backend must be julc or aiken, not '" + trimmed + "'");
    }

    /** The shard script of one vault: the parameterized program, its hash and its enterprise address. */
    public record ShardScript(ShardBackend backend, byte[] flat, byte[] scriptHash, byte[] address) {
        public ShardScript {
            Objects.requireNonNull(backend, "backend");
            flat = flat.clone();
            scriptHash = scriptHash.clone();
            address = address.clone();
        }

        @Override
        public byte[] flat() {
            return flat.clone();
        }

        @Override
        public byte[] scriptHash() {
            return scriptHash.clone();
        }

        @Override
        public byte[] address() {
            return address.clone();
        }

        /** The script as the ledger stores it (CBOR byte string of the flat program), hex. */
        public String scriptCborHex() {
            return HexFormat.of().formatHex(FlatTemplates.cborBytes(flat));
        }
    }

    /**
     * The shard script of a vault (D4 step 4): this backend's template applied to its bootstrap seed outpoint
     * {@code (seedTxId, seedIndex)}, its Plutus V3 hash (also the shard thread policy id) and its enterprise address
     * on {@code addressNetworkId}.
     */
    public ShardScript derive(byte[] seedTxId, long seedIndex, int addressNetworkId) {
        return derive(template(), seedTxId, seedIndex, addressNetworkId);
    }

    /**
     * The shard binding variant of a CIP-113 vault (ADR-061 D5): this backend's {@code ProgrammableShardValidator}
     * applied to its seed outpoint; it binds to the withdrawal of the custody script its tokens name instead of a
     * vault input. The native shard is unchanged.
     */
    public ShardScript deriveProgrammable(byte[] seedTxId, long seedIndex, int addressNetworkId) {
        byte[] loaded = programmableTemplate;
        if (loaded == null) programmableTemplate = loaded = load(programmableResource);
        return derive(loaded, seedTxId, seedIndex, addressNetworkId);
    }

    /**
     * The shard script of the seed {@code seed}: the CIP-113 binding variant when {@code programmable}, the native
     * shard otherwise. The custody type and this backend select the template, so a pin of another kind or backend differs.
     */
    public ShardScript derive(ResolvedOutput.Outpoint seed, boolean programmable, int addressNetworkId) {
        Objects.requireNonNull(seed, "shard seed");
        return programmable ? deriveProgrammable(seed.txId().bytes(), seed.index(), addressNetworkId)
                : derive(seed.txId().bytes(), seed.index(), addressNetworkId);
    }

    /**
     * Startup's check of a pinned shard: {@code shardScriptHash} must be this backend's shard (native or the CIP-113
     * variant) of {@code seed}; otherwise an {@link IllegalArgumentException} naming {@code field}.
     */
    public void requireDerived(ResolvedOutput.Outpoint seed, boolean programmable, int addressNetworkId,
                               byte[] shardScriptHash, String field) {
        byte[] derived = derive(seed, programmable, addressNetworkId).scriptHash();
        if (!Arrays.equals(derived, shardScriptHash)) {
            throw new IllegalArgumentException(field + " is not the " + id + (programmable ? " CIP-113" : " native")
                    + " shard of its seed " + seed + " (expected " + HexFormat.of().formatHex(derived)
                    + "; check shard-backend, the custody type and the seed)");
        }
    }

    /** A shard seed setting, {@code <tx hash>#<index>}. */
    public static ResolvedOutput.Outpoint parseSeed(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        String trimmed = value.trim();
        int hash = trimmed.indexOf('#');
        try {
            if (hash != 64) throw new IllegalArgumentException("not an outpoint");
            int index = Integer.parseInt(trimmed.substring(hash + 1));
            if (index < 0 || index > 65_535) throw new IllegalArgumentException("index");
            return new ResolvedOutput.Outpoint(org.yanoproject.x.assets.contracts.Hash32.ofHex(
                    trimmed.substring(0, hash)), index);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(field + " must be <tx hash>#<index>", invalid);
        }
    }

    private ShardScript derive(byte[] template, byte[] seedTxId, long seedIndex, int addressNetworkId) {
        if (seedTxId == null || seedTxId.length != 32) {
            throw new IllegalArgumentException("seed transaction id must be 32 bytes");
        }
        if (seedIndex < 0) throw new IllegalArgumentException("seed index is non-negative");
        if (addressNetworkId < 0 || addressNetworkId > 15) {
            throw new IllegalArgumentException("address network id is 0..15");
        }
        byte[] flat = FlatTemplates.applyData(template, FlatTemplates.cborBytes(seedTxId),
                FlatTemplates.cborUnsigned(seedIndex));
        byte[] hash = scriptHash(flat);
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | addressNetworkId);
        System.arraycopy(hash, 0, address, 1, 28);
        return new ShardScript(this, flat, hash, address);
    }

    /** The thread token name of shard {@code shardIndex} of the vault {@code vaultScriptHash}: {@code [i] ‖ V}. */
    public static byte[] shardTokenName(int shardIndex, byte[] vaultScriptHash) {
        if (shardIndex < 0 || shardIndex > 15) throw new IllegalArgumentException("shard index is 0..15");
        if (vaultScriptHash == null || vaultScriptHash.length != 28) {
            throw new IllegalArgumentException("vault script hash must be 28 bytes");
        }
        byte[] name = new byte[29];
        name[0] = (byte) shardIndex;
        System.arraycopy(vaultScriptHash, 0, name, 1, 28);
        return name;
    }

    /** The shard index a thread token name {@code [i] ‖ vaultScriptHash} names, or -1 for any other name. */
    public static int shardIndexOf(byte[] name, byte[] vaultScriptHash) {
        if (name == null || name.length != 29 || (name[0] & 0xff) > 15) return -1;
        return Arrays.equals(name, 1, 29, vaultScriptHash, 0, vaultScriptHash.length) ? name[0] & 0xff : -1;
    }

    /** The Plutus V3 script hash: {@code blake2b-224(0x03 ‖ CBOR bytes(flat))}. */
    static byte[] scriptHash(byte[] flat) {
        byte[] script = FlatTemplates.cborBytes(flat);
        byte[] tagged = new byte[script.length + 1];
        tagged[0] = 3;
        System.arraycopy(script, 0, tagged, 1, script.length);
        return Blake2bUtil.blake2bHash224(tagged);
    }

    /** The unparameterized template's flat program. */
    byte[] template() {
        byte[] loaded = template;
        if (loaded == null) {
            loaded = load(resource);
            template = loaded;
        }
        return loaded;
    }

    private static byte[] load(String resource) {
        try (InputStream in = ShardBackend.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("shard template missing from the classpath: " + resource);
            Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            // The envelope wraps the script bytes in one more CBOR byte string; the script bytes wrap the flat program.
            return unwrapBytes(unwrapBytes(HexFormat.of().parseHex(matcher.group(1))));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    /** The payload of one definite-length CBOR byte string that is the whole of {@code cbor}. */
    static byte[] unwrapBytes(byte[] cbor) {
        if (cbor.length == 0 || (cbor[0] & 0xe0) != 0x40) throw new IllegalArgumentException("not a CBOR byte string");
        int argument = cbor[0] & 0x1f;
        int header;
        long length;
        if (argument < 24) {
            header = 1;
            length = argument;
        } else if (argument == 24) {
            header = 2;
            length = cbor[1] & 0xff;
        } else if (argument == 25) {
            header = 3;
            length = ((cbor[1] & 0xff) << 8) | (cbor[2] & 0xff);
        } else if (argument == 26) {
            header = 5;
            length = ((long) (cbor[1] & 0xff) << 24) | ((cbor[2] & 0xff) << 16) | ((cbor[3] & 0xff) << 8)
                    | (cbor[4] & 0xff);
        } else {
            throw new IllegalArgumentException("unsupported CBOR byte-string length");
        }
        if (header + length != cbor.length) throw new IllegalArgumentException("CBOR byte string length mismatch");
        byte[] payload = new byte[(int) length];
        System.arraycopy(cbor, header, payload, 0, payload.length);
        return payload;
    }
}
