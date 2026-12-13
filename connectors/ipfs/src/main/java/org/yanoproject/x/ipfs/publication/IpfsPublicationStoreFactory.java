package org.yanoproject.x.ipfs.publication;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

/**
 * The {@code ipfs} state-publication store type (ADR-059 D8g §7, design Appendix A.3). Optional.
 *
 * <pre>
 * yano.app-chain.state-publication-stores.ipfs.targets.&lt;alias&gt;.api-url            Kubo RPC origin (writes, pins)
 * yano.app-chain.state-publication-stores.ipfs.targets.&lt;alias&gt;.gateway-url        gateway base (reads by CID)
 * yano.app-chain.state-publication-stores.ipfs.targets.&lt;alias&gt;.bearer-token-file  optional RPC bearer token file
 * yano.app-chain.state-publication-stores.ipfs.targets.&lt;alias&gt;.allow-insecure-http plain HTTP off loopback (demo)
 * </pre>
 *
 * <p>Writes call Kubo {@code add} over POST with {@code --cid-version=1 --raw-leaves --chunker=size-1048576
 * --hash=sha2-256}, then a recursive pin, and report the CID Kubo computed. Objects are addressed by the in-house CID
 * that every member computes from the bytes; when Kubo reports a different one, that target is unavailable for the
 * object, and nothing else is affected (the node decides that, never this store).</p>
 */
public final class IpfsPublicationStoreFactory implements StatePublicationStoreFactory {
    public static final String TYPE = "ipfs";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public StatePublicationStore create(StoreTarget target) {
        return IpfsPublicationStore.of(target);
    }
}
