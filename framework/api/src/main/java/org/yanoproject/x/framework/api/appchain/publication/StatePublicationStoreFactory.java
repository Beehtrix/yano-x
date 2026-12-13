package org.yanoproject.x.framework.api.appchain.publication;

/**
 * The {@code state-publication-store} contribution kind (ADR-059 §7 framework addition 14, design Appendix A.3): a
 * store type for published app-chain state, such as {@code file}, {@code s3} or {@code ipfs}. The manifest
 * contribution's name equals {@link #type()}. A node creates one {@link StatePublicationStore} per configured target
 * {@code yano.app-chain.state-publication-stores.<type>.targets.<alias>.*}.
 *
 * <p>Stores are node-local: they never enter consensus. A store must never write a setting it was given (endpoint
 * credentials, tokens) to state, metadata, logs, status or exception messages.</p>
 */
public interface StatePublicationStoreFactory {

    /** The store type, which is also the manifest contribution name. */
    String type();

    /**
     * Creates the store of one target.
     *
     * @throws IllegalArgumentException when the target's settings are invalid; the message names the exact setting
     *                                  to change (see {@link StoreTarget#property(String)}) and never a secret value
     */
    StatePublicationStore create(StoreTarget target);
}
