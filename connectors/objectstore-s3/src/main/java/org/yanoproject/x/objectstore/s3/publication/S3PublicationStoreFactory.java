package org.yanoproject.x.objectstore.s3.publication;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

/**
 * The {@code s3} state-publication store type (ADR-059 D8g §7, design Appendix A.3): an S3-compatible bucket such as
 * AWS S3, MinIO or RustFS.
 *
 * <pre>
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.endpoint          the S3 API origin (writes)
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.bucket            the bucket
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.prefix            optional key prefix
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.region            default us-east-1
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.path-style        default true (MinIO, RustFS)
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.access-key-file   writes: files holding the keys
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.secret-key-file
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.read-base-url     anonymous reads: the URL where
 *                                                                              the deterministic keys resolve
 * yano.app-chain.state-publication-stores.s3.targets.&lt;alias&gt;.allow-insecure-http  plain HTTP off loopback (demo)
 * </pre>
 *
 * <p>Writes are {@code PutObject} with {@code If-None-Match: *} and a SHA-256 checksum, so an object is never
 * replaced; a conflict whose stored bytes are the same counts as success. Reads are anonymous GETs on
 * {@code read-base-url} plus the key, exactly what an exit app or auditor without credentials does. A target with
 * credentials also lists its objects ({@code ListObjectsV2}, every page) and reads them back with a signed
 * {@code GetObject}, which the state history archive needs (ADR-076 D7); its key needs {@code s3:ListBucket} and
 * {@code s3:GetObject} as well as {@code s3:PutObject}.</p>
 */
public final class S3PublicationStoreFactory implements StatePublicationStoreFactory {
    public static final String TYPE = "s3";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public StatePublicationStore create(StoreTarget target) {
        return S3PublicationStore.of(target);
    }
}
