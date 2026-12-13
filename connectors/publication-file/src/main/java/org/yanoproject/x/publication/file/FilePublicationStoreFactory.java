package org.yanoproject.x.publication.file;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

/**
 * The {@code file} state-publication store type (ADR-059 D8g §7, design §4.1): a local directory, for demos and
 * tests only. On a single machine every member and the exit app point at the same shared directories, for example
 * {@code <demo>/stores/a} and {@code <demo>/stores/b} with {@code min-retrievable = 2}.
 *
 * <pre>
 * yano.app-chain.state-publication-stores.file.targets.&lt;alias&gt;.directory       where objects are written and read
 * yano.app-chain.state-publication-stores.file.targets.&lt;alias&gt;.read-base-url   optional: read over HTTP instead
 * yano.app-chain.state-publication-stores.file.targets.&lt;alias&gt;.target-id       optional: distinct-store id
 * </pre>
 *
 * <p>A {@code file} target never outlives the operators and can never be declared {@code independent}; the node
 * refuses that flag, and on a mainnet domain it never counts toward {@code min-retrievable}.</p>
 */
public final class FilePublicationStoreFactory implements StatePublicationStoreFactory {
    public static final String TYPE = "file";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public StatePublicationStore create(StoreTarget target) {
        if (target.independent()) {
            throw new IllegalArgumentException("a local file store can never be independent of the members: set "
                    + target.property("independent") + "=false");
        }
        return FilePublicationStore.of(target);
    }
}
