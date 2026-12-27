package io.github.tanmay0922.webhooks;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** A customer's server that can be told to misbehave. */
final class Receiver implements AutoCloseable {
    interface Behaviour {
        void reply(HttpExchange exchange, Request request) throws IOException, InterruptedException;
    }

    record Request(String path, String id, String timestamp, String signature, String body, long atMillis) {}

    final List<Request> requests = new CopyOnWriteArrayList<>();
    final Map<String, AtomicInteger> countById = new ConcurrentHashMap<>();
    final AtomicInteger total = new AtomicInteger();
    final AtomicInteger current = new AtomicInteger();
    final AtomicInteger peak = new AtomicInteger();
    volatile boolean keepRequests = true;
    private final HttpServer server;

    Receiver(Behaviour behaviour) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            int now = current.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try (exchange) {
                var h = exchange.getRequestHeaders();
                Request r = new Request(exchange.getRequestURI().getPath(), h.getFirst("webhook-id"),
                        h.getFirst("webhook-timestamp"), h.getFirst("webhook-signature"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                        System.currentTimeMillis());
                if (keepRequests) {
                    requests.add(r);
                }
                countById.computeIfAbsent(r.id(), k -> new AtomicInteger()).incrementAndGet();
                total.incrementAndGet();
                behaviour.reply(exchange, r);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                current.decrementAndGet();
            }
        });
        server.start();
    }

    static Behaviour status(int code) {
        return (exchange, request) -> exchange.sendResponseHeaders(code, -1);
    }

    URI url(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
