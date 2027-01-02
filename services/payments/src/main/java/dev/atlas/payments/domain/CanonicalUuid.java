package dev.atlas.payments.domain;

import java.util.UUID;
import java.util.regex.Pattern;

final class CanonicalUuid {

    // UUID.fromString also accepts shortened forms such as "1-1-1-1-1".
    private static final Pattern CANONICAL =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private CanonicalUuid() {}

    static UUID parse(String text, String what) {
        if (text == null || !CANONICAL.matcher(text).matches()) {
            throw new IllegalArgumentException(what + " is a UUID");
        }
        return UUID.fromString(text);
    }
}
