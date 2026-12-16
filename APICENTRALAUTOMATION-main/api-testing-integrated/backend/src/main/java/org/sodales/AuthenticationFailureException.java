package org.sodales;

/**
 * Authentication configuration/credentials have been rejected. This is a run-wide
 * failure (unlike an ordinary API assertion failure) and must leave the FIFO
 * worker free for the next user, without continuing to send more requests.
 */
public final class AuthenticationFailureException extends RuntimeException {
    private final int httpStatus;

    public AuthenticationFailureException(String message, int httpStatus) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public int getHttpStatus() {
        return httpStatus;
    }
}
