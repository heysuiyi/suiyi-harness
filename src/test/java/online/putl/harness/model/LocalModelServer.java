package online.putl.harness.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

final class LocalModelServer implements AutoCloseable {
    private final HttpServer server;
    private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();

    record Request(String method, Headers headers, JsonNode body) {}

    LocalModelServer(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/model", exchange -> {
            try (exchange) {
                var body = new ObjectMapper().readTree(exchange.getRequestBody());
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestHeaders(), body));
                handler.handle(exchange);
            }
        });
        server.start();
    }

    static LocalModelServer reply(int status, String type, String text) throws IOException {
        return new LocalModelServer(exchange -> {
            var bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        });
    }

    URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/model"); }
    Request received() { return requests.remove(); }
    int pending() { return requests.size(); }

    @Override public void close() { server.stop(0); }
}
