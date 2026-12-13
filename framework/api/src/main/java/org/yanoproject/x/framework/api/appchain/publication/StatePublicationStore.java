package org.yanoproject.x.framework.api.appchain.publication;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * One publication store target (ADR-059 D8g §7, design Appendix A.3). Objects are immutable and named by
 * deterministic keys ({@code v1/<namespace>/cs/<base>-<root>.ysnap}, {@code v1/<namespace>/cp/<root>/...}); IPFS
 * stores also address them by CID. There is no delete: nodes never delete published objects.
 *
 * <p>Implementations must be safe for concurrent use, bound every read by {@code maxBytes}, and never put a credential
 * or other secret setting into an exception message, a log line or status.</p>
 */
public interface StatePublicationStore extends AutoCloseable {

    /** Keys are lowercase ASCII paths without empty or dot segments. */
    Pattern KEY = Pattern.compile("v[0-9]+(/[a-z0-9][a-z0-9._-]*)+");

    /** True when this node can write to the store (it has write settings). */
    boolean canWrite();

    /**
     * True when this target has a read endpoint. A target without one can never count toward
     * {@code min-retrievable}; the node warns at startup and names the setting to add.
     */
    default boolean canRead() {
        return true;
    }

    /** The setting that gives this target its read endpoint, for the startup warning. */
    default String readEndpointSetting() {
        return "read-base-url";
    }

    /**
     * Writes {@code file} under {@code key}, create-only and idempotent: when the key already holds the same bytes the
     * call succeeds with {@link PutResult.Outcome#ALREADY_PRESENT}; when it holds different bytes it fails.
     *
     * @param contentHash blake2b-256 of the bytes
     * @param size        the file's size
     * @param cid         the in-house UnixFS CID of the bytes (IPFS stores compare it with what they report)
     */
    PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException;

    /** Pins {@code cid} (IPFS mirrors); empty when the store has no pinning. */
    default Optional<String> pin(byte[] cid) throws IOException {
        return Optional.empty();
    }

    /**
     * Opens the object for reading (the store's READ endpoint), by key, or by {@code cid} for content-addressed
     * stores. Empty when the object is not there (or, for a content-addressed store, when no CID is given).
     * The returned stream yields at most {@code maxBytes} bytes and fails beyond that.
     */
    Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException;

    @Override
    void close();

    /** Refuses a key outside {@link #KEY}, so no store can be steered outside its directory or prefix. */
    static String requireKey(String key) {
        Objects.requireNonNull(key, "key");
        if (key.length() > 512 || !KEY.matcher(key).matches() || key.contains("..")) {
            throw new IllegalArgumentException("invalid publication object key");
        }
        return key;
    }

    /**
     * The outcome of a put.
     *
     * @param outcome     created now, or already there with the same bytes
     * @param reportedCid the CID the store itself reports for the bytes (IPFS), when it reports one
     */
    record PutResult(Outcome outcome, Optional<String> reportedCid) {
        public enum Outcome { CREATED, ALREADY_PRESENT }

        public PutResult {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(reportedCid, "reportedCid");
        }

        public static PutResult created() {
            return new PutResult(Outcome.CREATED, Optional.empty());
        }

        public static PutResult alreadyPresent() {
            return new PutResult(Outcome.ALREADY_PRESENT, Optional.empty());
        }
    }
}
