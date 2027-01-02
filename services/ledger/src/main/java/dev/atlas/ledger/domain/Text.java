package dev.atlas.ledger.domain;

import java.nio.charset.StandardCharsets;

final class Text {

    private Text() {}

    // A NUL cannot be stored, and an unpaired surrogate would be hashed as "?".
    static boolean isStorable(String text) {
        return text.indexOf('\0') < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }
}
