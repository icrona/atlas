package dev.atlas.payments.adapter.in.grpc;

/** Why a token was not accepted. The text goes to the log and never holds the token. */
final class InvalidTokenException extends Exception {

    private static final long serialVersionUID = 1L;

    InvalidTokenException(String reason) {
        super(reason);
    }
}
