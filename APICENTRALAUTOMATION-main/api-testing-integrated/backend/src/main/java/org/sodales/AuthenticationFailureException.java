package org.sodales;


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
