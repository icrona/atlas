package dev.atlas.libs.token;

/** Why a token was not accepted. The text goes to the log and never holds the token. */
public final class TokenRefusedException extends Exception {

    private static final long serialVersionUID = 1L;

    TokenRefusedException(String reason) {
        super(reason);
    }
}
