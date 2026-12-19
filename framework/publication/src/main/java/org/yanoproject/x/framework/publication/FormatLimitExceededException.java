package org.yanoproject.x.framework.publication;

/**
 * An object would exceed the 4 GiB format limit ({@link PublicationFormat#MAX_OBJECT_BYTES}). A leader measuring a
 * change set treats it as "too large: choose a lower height", never as a publication failure (ADR-059 G1).
 */
public final class FormatLimitExceededException extends IllegalArgumentException {
    public FormatLimitExceededException(String message) {
        super(message);
    }
}
