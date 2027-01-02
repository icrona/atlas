package dev.atlas.payments.adapter.in.ops;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.atlas.payments.application.Readiness;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/**
 * The operations port: {@code GET /livez} and {@code GET /readyz}. It is separate from the gRPC server, so it keeps
 * answering while that server finishes its calls.
 */
public final class OpsServer implements AutoCloseable {

    private final HttpServer server;
    // One thread per request: a slow readiness check must not hold up the liveness check.
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public OpsServer(int port, Readiness readiness) {
        try {
            server = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot listen on the operations port " + port, e);
        }
        server.setExecutor(executor);
        server.createContext("/livez", exchange -> answer(exchange, "/livez", () -> true));
        server.createContext("/readyz", exchange -> answer(exchange, "/readyz", readiness::isReady));
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }

    private static void answer(HttpExchange exchange, String path, BooleanSupplier check) throws IOException {
        try (exchange) {
            if (!exchange.getRequestURI().getPath().equals(path)) {
                exchange.sendResponseHeaders(404, -1);
            } else if (!exchange.getRequestMethod().equals("GET")) {
                exchange.sendResponseHeaders(405, -1);
            } else {
                exchange.sendResponseHeaders(check.getAsBoolean() ? 200 : 503, -1);
            }
        }
    }
}
