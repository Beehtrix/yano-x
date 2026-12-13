package org.yanoproject.x.framework.publication.internal;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Reads a composite chain's physical state key back into its component id and component-local key. The layout is
 * {@code CompositeCommitmentV1.componentKey} (composition contracts):
 * {@code "yano-composite-state-v1\0" ‖ u8 len(id) ‖ id ‖ u16 len(local) ‖ local}. A parity test pins it against
 * that owner; this module cannot depend on it.
 */
public final class CompositeKeyLayout {
    private static final byte[] DOMAIN = "yano-composite-state-v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern COMPONENT_ID = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    private CompositeKeyLayout() {
    }

    /** A physical key split into its component and local key. */
    public record ComponentKey(String componentId, byte[] localKey) {
    }

    /** The component and local key of {@code physicalKey}, or empty when it is not a component key. */
    public static Optional<ComponentKey> split(byte[] physicalKey) {
        if (physicalKey == null || physicalKey.length < DOMAIN.length + 1 + 1 + 2 + 1
                || !Arrays.equals(physicalKey, 0, DOMAIN.length, DOMAIN, 0, DOMAIN.length)) {
            return Optional.empty();
        }
        int offset = DOMAIN.length;
        int idLength = physicalKey[offset++] & 0xff;
        if (idLength == 0 || offset + idLength + 2 > physicalKey.length) {
            return Optional.empty();
        }
        String id = new String(physicalKey, offset, idLength, StandardCharsets.US_ASCII);
        if (!COMPONENT_ID.matcher(id).matches()) {
            return Optional.empty();
        }
        offset += idLength;
        int localLength = ((physicalKey[offset] & 0xff) << 8) | (physicalKey[offset + 1] & 0xff);
        offset += 2;
        if (localLength == 0 || offset + localLength != physicalKey.length) {
            return Optional.empty();
        }
        return Optional.of(new ComponentKey(id, Arrays.copyOfRange(physicalKey, offset, physicalKey.length)));
    }
}
