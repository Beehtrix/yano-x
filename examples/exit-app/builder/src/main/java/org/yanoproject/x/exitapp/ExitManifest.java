package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The deployment manifest ({@value #FORMAT}): everything the builder needs that is neither on L1 nor in a state proof.
 * The hoster pins exactly one at startup; no request can change it. Byte values are lowercase hex, addresses are
 * bech32 as the deployment tooling prints them, amounts are decimal strings, outpoints are {@code txId#index}. It
 * holds no secret. {@link Deployment#of} checks every field and every value that can be derived from others, and
 * {@link ManifestDerivations} re-derives the pinned scripts from their parameters.
 *
 * <p>Naming rule the web app relies on: every script address a user transaction may pay is under a key ending in
 * {@code address} (or {@code addresses}); the anchor's pins are under {@code anchor}; other L1 locations the builder
 * reads but a user transaction never pays (the CIP-113 params and registry) are named {@code ...UtxoAt}.
 *
 * @param networkId        the L1 network id (address header)
 * @param networkMagic     the L1 network magic
 * @param chainId          the app chain id
 * @param slotConfig       the Shelley-era slot conversion of the L1 ({@code time = zeroTimeMs + (slot - zeroSlot) *
 *                         slotLengthMs}), checked against the L1 tip at startup
 * @param chain            the rest of the app chain's identity and the {@code GatewayDomain} derived from it
 * @param anchor           the pinned anchor thread
 * @param exitMode         the pinned exit-mode thread and its timeouts (ADR-059 D8g §3, §8)
 * @param forcedInbox      the forced-withdrawal inbox (D8g R1)
 * @param keys             the ledger's record key prefixes, and its component id on a composite chain
 * @param profile          the custody profile shared by every vault
 * @param dedicatedVaults  the dedicated native vaults (ADA and token), each with its own shards
 * @param openVault        the ADR-065 open vault, or null
 * @param cip113Vaults     the ADR-061 CIP-113 vaults
 * @param dataAvailability the chain's genesis data-availability settings (ADR-059 D8g §7, r28), optional: where exit
 *                         proofs come from once the operators are gone, and the checkpoint interval of published data
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ExitManifest(String format, Integer networkId, Long networkMagic, String chainId,
                           TimeConfig slotConfig, Chain chain, Anchor anchor,
                           ExitMode exitMode, ForcedInbox forcedInbox, Keys keys, Profile profile,
                           List<DedicatedVault> dedicatedVaults, OpenVault openVault,
                           List<Cip113Vault> cip113Vaults, DataAvailability dataAvailability) {
    public static final String FORMAT = "yano-x-exit-manifest/v1";

    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(SerializationFeature.INDENT_OUTPUT);

    public ExitManifest {
        dedicatedVaults = dedicatedVaults == null ? List.of() : List.copyOf(dedicatedVaults);
        cip113Vaults = cip113Vaults == null ? List.of() : List.copyOf(cip113Vaults);
    }

    public record TimeConfig(long zeroTimeMs, long zeroSlot, long slotLengthMs) {
        /** The L1 time of the start of {@code slot}. */
        public long slotToMs(long slot) {
            return zeroTimeMs + (slot - zeroSlot) * slotLengthMs;
        }

        /** The slot that contains {@code ms}. */
        public long msToSlot(long ms) {
            return zeroSlot + Math.floorDiv(ms - zeroTimeMs, slotLengthMs);
        }
    }

    /**
     * @param genesisId    the app ledger's effective state genesis id, which the anchor datum carries
     * @param domainId     {@code GatewayIds.domainId(networkId, networkMagic, chainId, genesisId, applicationId,
     *                     domainProfile, domainVersion)}
     */
    public record Chain(String genesisId, String applicationId, String domainProfile,
                        long domainVersion, String commitmentProfile, String formatFingerprint, String domainId) {
    }

    /**
     * @param applicationId the application id the anchor datum carries (the chain's state machine id), when it is not
     *                      {@code chain.applicationId}: {@code declarative-composite} on a composite chain
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Anchor(String policyId, String assetName, String scriptHash, String applicationId) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExitMode(String policyId, String scriptHash, String address, long heartbeatTimeoutMs,
                           long forcedDeadlineMs, long maxPauseMs, String referenceScript) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ForcedInbox(String policyId, String address, long maxMintWindowMs, String referenceScript) {
    }

    /**
     * The ledger's record key prefixes, hex: the vault, inbox and exit-mode scripts' key parameters (ADR-059 V2).
     * {@code componentId} is the payments component's id on a composite chain and absent on a standalone one; the
     * prefixes are derived from it ({@code ProofKeyLayout}, ADR-066 D8), and {@link Deployment#of} checks them.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Keys(String claimPrefix, String depositPrefix, String exitPrefix, String domainStatusKey,
                       String forcedPrefix, String componentId) {
        /** A standalone chain's keys. */
        public Keys(String claimPrefix, String depositPrefix, String exitPrefix, String domainStatusKey,
                    String forcedPrefix) {
            this(claimPrefix, depositPrefix, exitPrefix, domainStatusKey, forcedPrefix, null);
        }
    }

    public record Profile(int maxSettleBatch, int maxExitBatch, long exitDelayFloorMs, long exitDelayCeilingMs,
                          String shardBackend) {
    }

    /** A shard: its own thread policy, so {@code policyId} is {@code scriptHash}, derived from {@code seed}. */
    public record Shard(String policyId, String scriptHash, String address, String seed) {
    }

    /** Reference-script outpoints; {@code delegate} only for the open vault. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Refs(String vault, String shard, String delegate) {
    }

    /** @param unit {@code lovelace} or the token's policy id followed by its asset name, hex */
    public record DedicatedVault(int index, String unit, String vaultId, String scriptHash, String address,
                                 String continuationFloor, Shard shard, Refs referenceScripts) {
    }

    public record Lane(String unit, String laneId) {
    }

    public record OpenVault(String vaultId, String backend, String scriptHash, String address, String exitDelegateHash,
                            String continuationFloor, Shard shard, Refs referenceScripts, List<Lane> lanes) {
        public OpenVault {
            lanes = lanes == null ? List.of() : List.copyOf(lanes);
        }
    }

    /**
     * @param scriptHash       the custody script {@code h}
     * @param exitDelegateHash the exit delegate {@code e}
     * @param address          the vault smart wallet {@code base(Script(PLB), Script(h))}
     */
    public record Cip113Vault(int index, String unit, String vaultId, long ordinal, String backend, String scriptHash,
                              String exitDelegateHash, String address, String continuationFloor,
                              int maxInlineDatumBytes, Shard shard, Refs referenceScripts,
                              Cip113Deployment deployment, List<ApprovedTuple> approvedTuples) {
        public Cip113Vault {
            approvedTuples = approvedTuples == null ? List.of() : List.copyOf(approvedTuples);
        }
    }

    /**
     * The pinned CIP-113 deployment (ADR-061 D12) the vault lives in.
     *
     * @param paramsUtxoAt     the address of the protocol-params output (read, never paid)
     * @param registryUtxosAt  the address of the registry nodes (read, never paid)
     * @param referenceScripts the reference-script outpoints of PLB, the dispatcher, the transfer delegate and the
     *                         transfer hooks a vault transaction runs
     * @param hookScriptHashes the transfer hooks of the registered policies a vault transaction may withdraw from
     */
    public record Cip113Deployment(String plbHash, String paramsPolicy, String registryNodePolicy,
                                   String paramsUtxoAt, String registryUtxosAt, String substandard,
                                   List<String> referenceScripts, List<String> hookScriptHashes) {
        public Cip113Deployment {
            referenceScripts = referenceScripts == null ? List.of() : List.copyOf(referenceScripts);
            hookScriptHashes = hookScriptHashes == null ? List.of() : List.copyOf(hookScriptHashes);
        }
    }

    /** One approved wiring tuple (ADR-061 D10): the params fields 0 to 3 and the delegates paired with them. */
    public record ApprovedTuple(String dispatcher, String issuanceLogic, String transfer, String thirdParty, int keys,
                                String transferDelegate, String thirdPartyDelegate, String unfrackingDelegate) {
    }

    /**
     * The chain's genesis {@code machines.asset-payments.data-availability.*} settings (ADR-059 D8g §7, r28).
     *
     * @param mode                     {@code published}, {@code member-retention} or {@code none}
     * @param checkpointIntervalBlocks {@code K}, the checkpoint interval of published data; optional, 86,400 when
     *                                 absent (the genesis default)
     * @param notices                  optional: the store notices of the trust label's data-availability field, as the
     *                                 chain's {@code info.trust.dataAvailability.notices} states them (for example
     *                                 {@code local files only (demo)}, {@code no independent store declared}); at most
     *                                 8, each at most 200 characters
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DataAvailability(String mode, Long checkpointIntervalBlocks, List<String> notices) {
        public DataAvailability(String mode, Long checkpointIntervalBlocks) {
            this(mode, checkpointIntervalBlocks, null);
        }
    }

    public static ExitManifest read(Path file) throws IOException {
        return parse(Files.readAllBytes(file));
    }

    public static ExitManifest parse(byte[] json) throws IOException {
        return JSON.readValue(json, ExitManifest.class);
    }

    public String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
