package dev.atlas.payments.config;

import org.springframework.core.env.Environment;

final class RequiredSettings {

    private RequiredSettings() {}

    static String require(Environment environment, String name) {
        var value = environment.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable " + name);
        }
        return value;
    }
}
