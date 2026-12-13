package org.yanoproject.x.exitapp;

/** The request is malformed (HTTP 400, {@code BAD_REQUEST}); nothing was read from L1 on its behalf. */
public final class BadRequest extends RuntimeException {
    public BadRequest(String message) {
        super(message);
    }
}
