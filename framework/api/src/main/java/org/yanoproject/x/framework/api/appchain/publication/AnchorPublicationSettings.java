package org.yanoproject.x.framework.api.appchain.publication;

import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * This node's state-publication and proof-pruning settings for one chain (ADR-059 §7 framework addition 12),
 * handed to a state machine through
 * {@link AppStateMachineContext#anchorPublication()}.
 *
 * <p>They are node configuration, never consensus: a machine may only validate against them, from its
 * {@code init} on, for example refusing to start a co-signing node without publication in a {@code published} chain.
 * {@link #coSigning()} is known only from {@code init} on: the runtime decides it when it wires the node's L1
 * access, after the machine is constructed, so a check made at construction would see every node as not co-signing.
 * Every refusal must name the exact setting to change; {@link #property(String)} gives its full name.</p>
 *
 * @param coSigning       this node runs the script-anchor co-sign verifier: every member with L1 access, whatever
 *                        its follower settings; known from {@code init} on
 * @param anchoring       this node leads anchoring ({@code anchor.enabled=true})
 * @param enabled         {@value #ENABLED}: the publish check on a member, publication on the leader
 * @param minRetrievable  {@value #MIN_RETRIEVABLE}: distinct stores a change set must be read back from
 * @param stores          the store targets named by {@value #STORES}, in configuration order
 * @param mirror          {@value #MIRROR}: upload and pin this node's own exports
 * @param publishTimeoutMs {@value #PUBLISH_TIMEOUT_MS}
 * @param verifyTimeoutMs {@value #VERIFY_TIMEOUT_MS}
 * @param proofPruning    {@value #PROOF_PRUNING}: this node prunes MPF proofs
 * @param anchorFloor     {@value #ANCHOR_FLOOR}: pruning keeps proofs from the latest L1-stable anchor on
 * @param l1NetworkMagic  the protocol magic of the L1 network this node follows, when known
 */
public record AnchorPublicationSettings(boolean coSigning,
                                        boolean anchoring,
                                        boolean enabled,
                                        int minRetrievable,
                                        List<Store> stores,
                                        boolean mirror,
                                        long publishTimeoutMs,
                                        long verifyTimeoutMs,
                                        boolean proofPruning,
                                        boolean anchorFloor,
                                        OptionalLong l1NetworkMagic) {

    /** Settings are relative to {@code yano.app-chain.} (or {@code yano.app-chain.chains[i].}). */
    public static final String PROPERTY_ROOT = "yano.app-chain.";
    public static final String ENABLED = "anchor.publication.enabled";
    public static final String STORES = "anchor.publication.stores";
    public static final String MIN_RETRIEVABLE = "anchor.publication.min-retrievable";
    public static final String MIRROR = "anchor.publication.mirror";
    public static final String PUBLISH_TIMEOUT_MS = "anchor.publication.publish-timeout-ms";
    public static final String VERIFY_TIMEOUT_MS = "anchor.publication.verify-timeout-ms";
    public static final String PROOF_PRUNING = "state.proof-pruning.enabled";
    public static final String ANCHOR_FLOOR = "state.proof-pruning.l1-stable-anchor-floor";
    /** Store targets: {@code state-publication-stores.<type>.targets.<alias>.<field>}. */
    public static final String STORE_TARGETS = "state-publication-stores.";

    public static final int DEFAULT_MIN_RETRIEVABLE = 2;
    public static final long DEFAULT_TIMEOUT_MS = 600_000;

    public AnchorPublicationSettings {
        stores = List.copyOf(Objects.requireNonNull(stores, "stores"));
        Objects.requireNonNull(l1NetworkMagic, "l1NetworkMagic");
        if (minRetrievable < 1) {
            throw new IllegalArgumentException(property(MIN_RETRIEVABLE) + " must be at least 1");
        }
        if (publishTimeoutMs < 1 || verifyTimeoutMs < 1) {
            throw new IllegalArgumentException("publication timeouts must be positive");
        }
    }

    /** The full property name of a setting, for messages: {@code yano.app-chain.<suffix>}. */
    public static String property(String suffix) {
        return PROPERTY_ROOT + Objects.requireNonNull(suffix, "suffix");
    }

    /** The full property name of one field of a store target. */
    public static String storeProperty(Store store, String field) {
        return property(STORE_TARGETS + store.type() + ".targets." + store.alias() + "." + field);
    }

    /** Distinct store targets, counted by {@link Store#targetId()}. */
    public long distinctTargets() {
        return stores.stream().map(Store::targetId).distinct().count();
    }

    /** True when at least one target is declared independent of the members. */
    public boolean anyIndependent() {
        return stores.stream().anyMatch(Store::independent);
    }

    /** True when there is at least one target and every target is a local {@code file} store. */
    public boolean fileOnly() {
        return !stores.isEmpty() && stores.stream().allMatch(store -> Store.FILE.equals(store.type()));
    }

    /**
     * One configured store target.
     *
     * @param alias       the alias {@value #STORES} names
     * @param type        the store type, such as {@code s3}, {@code ipfs} or {@code file}
     * @param targetId    the target identity distinct stores are counted by (defaults to {@code type/alias})
     * @param independent {@code independent=true}: the operator declares the store run independently of the members
     */
    public record Store(String alias, String type, String targetId, boolean independent) {
        public static final String FILE = "file";

        public Store {
            Objects.requireNonNull(alias, "alias");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(targetId, "targetId");
            if (alias.isBlank() || type.isBlank() || targetId.isBlank()) {
                throw new IllegalArgumentException("store alias, type and target id must not be blank");
            }
        }
    }
}
