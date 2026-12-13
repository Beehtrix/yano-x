package org.yanoproject.x.framework.publication;

import java.util.HexFormat;

/**
 * Deterministic store keys of published objects, under {@code v1/<namespace>/}: they work in any HTTP or S3 store,
 * wherever the objects are hosted.
 * <ul>
 *   <li>{@code v1/<ns>/cs/<baseRootHex>-<stateRootHex>.ysnap}: a change set;</li>
 *   <li>{@code v1/<ns>/cp/<stateRootHex>/manifest.ysnap}: a checkpoint manifest;</li>
 *   <li>{@code v1/<ns>/cp/<stateRootHex>/part-<index>.ysnap}: a checkpoint part.</li>
 * </ul>
 */
public final class PublicationKeys {
    private static final HexFormat HEX = HexFormat.of();

    private PublicationKeys() {
    }

    public static String changeSet(PublicationIdentity identity, byte[] baseRoot, byte[] stateRoot) {
        return prefix(identity) + "cs/" + hex32(baseRoot) + "-" + hex32(stateRoot) + ".ysnap";
    }

    public static String manifest(PublicationIdentity identity, byte[] stateRoot) {
        return prefix(identity) + "cp/" + hex32(stateRoot) + "/manifest.ysnap";
    }

    public static String part(PublicationIdentity identity, byte[] stateRoot, int index) {
        if (index < 0) {
            throw new IllegalArgumentException("part index must not be negative");
        }
        return prefix(identity) + "cp/" + hex32(stateRoot) + "/part-" + index + ".ysnap";
    }

    private static String prefix(PublicationIdentity identity) {
        return "v1/" + identity.namespaceHex() + "/";
    }

    private static String hex32(byte[] value) {
        if (value == null || value.length != 32) {
            throw new IllegalArgumentException("roots must be 32 bytes");
        }
        return HEX.formatHex(value);
    }
}
