package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Cip113Requirements;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.internal.PlutusDataReader;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * What a builder or member reads of a pinned CIP-113 deployment from its own L1 view (ADR-061 D10 rules 2, 6 and 7,
 * D13 step 3b): the live protocol-params UTxO, the registry nodes, and the substandard adapter of the vault's asset.
 * Every read authenticates by token, never by address alone, and never throws on L1 content.
 *
 * <ul>
 *   <li>The params UTxO is the one output carrying the params policy's {@code ProtocolParams} token.</li>
 *   <li>A registry node is an output carrying one token of the registry node policy whose name is the node's key
 *       (the origin node's name is empty), with a {@code RegistryNode} datum: {@code Constr 0 [key, next,
 *       minting_logic, transfer_logic, third_party_logic, unfracking_logic, global_state_cs]}.</li>
 * </ul>
 */
public final class Cip113L1 {
    /** The Yano X test substandard of the devnet drill: its hook takes {@code Constr 0 []} and no state. */
    public static final String TEST_SUBSTANDARD = "yano-x-test";

    private static final byte[] UNIT = {(byte) 0xd8, 0x79, (byte) 0x80};

    private Cip113L1() {
    }

    /** The live params UTxO among {@code outputs}: exactly one output carries the token, or none is live. */
    public static Optional<ResolvedOutput> params(List<ResolvedOutput> outputs, byte[] paramsPolicy) {
        AssetId token = AssetId.of(paramsPolicy, ProgrammableVaultTxAssembler.PROTOCOL_PARAMS_NAME);
        List<ResolvedOutput> found = outputs.stream().filter(out -> BigInteger.ONE.equals(out.quantityOf(token)))
                .toList();
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    /** The registry node {@code out} carries, authenticated by its registry token; empty for anything else. */
    public static Optional<Cip113Requirements.RegistryNode> registryNode(ResolvedOutput out,
                                                                         byte[] registryNodePolicy) {
        if (out.inlineDatum().isEmpty()) return Optional.empty();
        if (!(PlutusDataReader.read(out.inlineDatum().get()) instanceof PlutusDataReader.Constr node)
                || node.index() != 0 || node.fields().size() != 7
                || !(node.fields().get(0) instanceof byte[] key) || !(node.fields().get(1) instanceof byte[] next)
                || !(node.fields().get(6) instanceof byte[] globalState)) {
            return Optional.empty();
        }
        byte[] tokenName = null;
        for (Map.Entry<AssetId, BigInteger> asset : out.assets().entrySet()) {
            if (!Arrays.equals(asset.getKey().policyId(), registryNodePolicy)) continue;
            if (tokenName != null || !BigInteger.ONE.equals(asset.getValue())) return Optional.empty();
            tokenName = asset.getKey().assetName();
        }
        if (tokenName == null || !Arrays.equals(tokenName, key)) return Optional.empty();
        // The origin node names no transfer logic (an empty key credential); it is only ever a covering node.
        Cip113Requirements.Credential transfer = credential(node.fields().get(3))
                .orElse(new Cip113Requirements.Credential(false, new byte[28]));
        return Optional.of(new Cip113Requirements.RegistryNode(new ProgrammableDepositDatumV1.Outpoint(
                out.outpoint().txId(), out.outpoint().index()), key, next, transfer, globalState));
    }

    /** The registry over {@code outputs}, the outputs at the registry address in this node's view. */
    public static Cip113Requirements.Registry registry(List<ResolvedOutput> outputs, byte[] registryNodePolicy) {
        List<Cip113Requirements.RegistryNode> nodes = new ArrayList<>();
        for (ResolvedOutput out : outputs) registryNode(out, registryNodePolicy).ifPresent(nodes::add);
        return new Cip113Requirements.Registry() {
            @Override
            public Optional<Cip113Requirements.RegistryNode> node(byte[] policy) {
                return nodes.stream().filter(node -> Arrays.equals(node.key(), policy)).findFirst();
            }

            @Override
            public Optional<Cip113Requirements.RegistryNode> covering(byte[] policy) {
                return nodes.stream().filter(node -> node.covers(policy)).findFirst();
            }
        };
    }

    /**
     * The builder's L1 for the assembler: the registry over {@code registryOutputs}, and outpoint reads from
     * {@code resolve}.
     */
    public static ProgrammableVaultTxAssembler.L1 l1(List<ResolvedOutput> registryOutputs, byte[] registryNodePolicy,
                                                     Function<ResolvedOutput.Outpoint, Optional<ResolvedOutput>>
                                                             resolve) {
        Cip113Requirements.Registry registry = registry(registryOutputs, registryNodePolicy);
        return new ProgrammableVaultTxAssembler.L1() {
            @Override
            public Optional<Cip113Requirements.RegistryNode> node(byte[] policy) {
                return registry.node(policy);
            }

            @Override
            public Optional<Cip113Requirements.RegistryNode> covering(byte[] policy) {
                return registry.covering(policy);
            }

            @Override
            public Optional<ResolvedOutput> resolve(ProgrammableDepositDatumV1.Outpoint outpoint) {
                if (outpoint.index() > Integer.MAX_VALUE) return Optional.empty();
                return resolve.apply(new ResolvedOutput.Outpoint(outpoint.txId(), (int) outpoint.index()));
            }
        };
    }

    /**
     * The substandard adapter of the vault asset's policy (D10 rule 7). The Yano X test substandard's hook takes
     * {@code Constr 0 []} and no state. Any other substandard has no adapter in this release, so a transaction with
     * its policy cannot be assembled ({@link Cip113Requirements.Unassemblable}), and a member refuses to sign one.
     */
    public static Cip113Requirements.Adapter adapter(String substandard, byte[] assetPolicy) {
        byte[] policy = assetPolicy.clone();
        if (!TEST_SUBSTANDARD.equals(substandard)) return (p, node) -> Optional.empty();
        return (p, node) -> Arrays.equals(p, policy)
                ? Optional.of(new Cip113Requirements.HookCall(UNIT, List.of())) : Optional.empty();
    }

    /** ADR-066 listing refusals of issuer controls for a CIP-113 asset. */
    public static final String NO_ADAPTER = "NO_ADAPTER";
    public static final String NOT_THE_ASSET_NODE = "NOT_THE_ASSET_NODE";
    public static final String THIRD_PARTY_LOGIC_PERMISSIONLESS = "THIRD_PARTY_LOGIC_PERMISSIONLESS";
    public static final String THIRD_PARTY_LOGIC_NOT_REVIEWED = "THIRD_PARTY_LOGIC_NOT_REVIEWED";
    /** The node's transfer hook is one the adapter or the assembler cannot run (a key credential, or none). */
    public static final String TRANSFER_HOOK_UNSUPPORTED = "TRANSFER_HOOK_UNSUPPORTED";

    /**
     * The token-specific third-party logic credential of a registry node ({@code third_party_logic}, field 4), or
     * empty when the node is not an authenticated registry node or the field is not a 28-byte credential (an empty
     * credential, as a node that registers none carries).
     */
    public static Optional<Cip113Requirements.Credential> thirdPartyLogic(ResolvedOutput out,
                                                                          byte[] registryNodePolicy) {
        if (registryNode(out, registryNodePolicy).isEmpty()) return Optional.empty();
        PlutusDataReader.Constr node = (PlutusDataReader.Constr) PlutusDataReader.read(out.inlineDatum().get());
        return credential(node.fields().get(4));
    }

    /**
     * ADR-066 D1, D2 and 061-D12 requirement 1, the <b>listing check</b> members run before they admit a genesis that
     * declares issuer controls on a CIP-113 asset (node-local, never consensus: the ledger cannot read L1 logic).
     * Controls are offered only when the substandard has a working Yano X adapter that serves the asset's registry
     * node, the node's transfer hook is a script the assembler runs, and the node permissions its third-party logic
     * to a designated admin set: a verification-key credential, or a script credential the members reviewed
     * ({@code reviewedScripts}, 28-byte hashes). An empty or missing credential is
     * permissionless and refused, as is a node that is not {@code assetPolicy}'s. That permissioned third-party logic
     * is what lets the issuer move a holder's balance on L1, so it also backs a declared {@code FORCED_TRANSFER}.
     *
     * @return the refusal, or empty when the controls may be listed
     */
    public static Optional<String> controlsListingRefusal(String substandard, byte[] assetPolicy,
                                                          ResolvedOutput registryNodeOut, byte[] registryNodePolicy,
                                                          List<byte[]> reviewedScripts) {
        if (!TEST_SUBSTANDARD.equals(substandard)) return Optional.of(NO_ADAPTER);
        Optional<Cip113Requirements.RegistryNode> node = registryNode(registryNodeOut, registryNodePolicy);
        if (node.isEmpty() || !Arrays.equals(node.get().key(), assetPolicy)) return Optional.of(NOT_THE_ASSET_NODE);
        // K3: a deposit, Settle or Exit runs the node's transfer hook through the adapter; the assembler refuses a
        // key-credential hook (ProgrammableVaultTxAssembler), and the adapter must serve this node.
        if (!node.get().transferLogic().script()) return Optional.of(TRANSFER_HOOK_UNSUPPORTED);
        if (adapter(substandard, assetPolicy).call(assetPolicy, node.get()).isEmpty()) {
            return Optional.of(NO_ADAPTER);
        }
        Optional<Cip113Requirements.Credential> thirdParty = thirdPartyLogic(registryNodeOut, registryNodePolicy);
        if (thirdParty.isEmpty()) return Optional.of(THIRD_PARTY_LOGIC_PERMISSIONLESS);
        if (!thirdParty.get().script()) return Optional.empty();
        byte[] hash = thirdParty.get().hash();
        return reviewedScripts.stream().anyMatch(reviewed -> Arrays.equals(reviewed, hash)) ? Optional.empty()
                : Optional.of(THIRD_PARTY_LOGIC_NOT_REVIEWED);
    }

    /** ADR-066 D6a: the L1 KYC checks the substandard's adapter runs ({@code NONE} for the test substandard). */
    public static String l1KycChecks(String substandard) {
        return Cip113Requirements.l1KycChecks(substandard);
    }

    private static Optional<Cip113Requirements.Credential> credential(Object field) {
        if (!(field instanceof PlutusDataReader.Constr credential) || credential.index() > 1
                || credential.fields().size() != 1 || !(credential.fields().getFirst() instanceof byte[] hash)
                || hash.length != 28) {
            return Optional.empty();
        }
        return Optional.of(new Cip113Requirements.Credential(credential.index() == 1, hash));
    }
}
