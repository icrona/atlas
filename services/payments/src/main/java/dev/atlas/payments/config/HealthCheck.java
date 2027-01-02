package dev.atlas.payments.config;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;

/**
 * Asks the instance in the same container whether it is ready, for {@code payments healthcheck}. The image has no curl
 * or wget. It starts no Spring context and uses only the JDK, because it runs every few seconds inside the
 * container's memory limit.
 */
final class HealthCheck {

    private static final int DEFAULT_OPS_PORT = 8081;
    private static final int TIMEOUT_MILLIS = 2000;

    private HealthCheck() {}

    /** The exit code: 0 when ready, 1 when not. {@code opsPort} is the value of PAYMENTS_OPS_PORT, or null. */
    static int run(String opsPort) {
        try {
            var port = opsPort == null || opsPort.isBlank() ? DEFAULT_OPS_PORT : Integer.parseInt(opsPort.strip());
            var status = readyz(port);
            if (status == HttpURLConnection.HTTP_OK) {
                return 0;
            }
            System.err.println("not ready: /readyz answered " + status);
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("not ready: " + e);
        }
        return 1;
    }

    private static int readyz(int port) throws IOException {
        var url = URI.create("http://127.0.0.1:" + port + "/readyz").toURL();
        // No proxy: the request never leaves the container.
        var connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        try {
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }
}
