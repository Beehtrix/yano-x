package org.yanoproject.x.framework.publication;

/** Published data could not be found or failed a check against L1. */
public class PublicationException extends RuntimeException {
    public PublicationException(String message) {
        super(message);
    }

    public PublicationException(String message, Throwable cause) {
        super(message, cause);
    }
}
