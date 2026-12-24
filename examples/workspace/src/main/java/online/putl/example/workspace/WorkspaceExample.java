package online.putl.example.workspace;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Local, single-user demo. No filesystem paths, credentials or model tokens come from the browser. */
public final class WorkspaceExample implements AutoCloseable {
    private final HttpServer server;
    private final Guide guide;

    WorkspaceExample(Guide guide, int port) throws IOException {
        this.guide = guide;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Content-Security-Policy", "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'");
            headers.set("Cache-Control", "no-store");
            var path = exchange.getRequestURI().getPath();
            var request = exchange.getRequestHeaders();
            var origin = request.getFirst("Origin");
            String host = "http://" + request.getFirst("Host");
            if ((!url().equals(host) && !host.equals("http://localhost:" + server.getAddress().getPort()))
                    || origin != null && !origin.equals(host)) {
                send(exchange, 403, "text/plain", "Local requests only");
                return;
            }
            try {
                if ("POST".equals(exchange.getRequestMethod()) && path.equals("/api/ask")) {
                    byte[] body = exchange.getRequestBody().readNBytes(1501);
                    if (body.length > 1500) throw new IllegalArgumentException();
                    String key = request.getFirst("X-Section");
                    var reply = guide.ask(new String(body, UTF_8), key == null ? "" : key);
                    var activity = reply.activity().stream().map(k -> quote(k.name())).collect(Collectors.joining(","));
                    send(exchange, 200, "application/json", "{\"status\":" + quote(reply.status().name())
                            + ",\"message\":" + quote(reply.message()) + ",\"turns\":" + reply.turns()
                            + ",\"choices\":" + sections(reply.choices()) + ",\"sources\":" + sections(reply.citations())
                            + ",\"activity\":[" + activity + "]}");
                } else if (!"GET".equals(exchange.getRequestMethod())) {
                    send(exchange, 405, "text/plain", "Unsupported method");
                } else if (path.equals("/api/sections")) {
                    send(exchange, 200, "application/json", sections(guide.browse()));
                } else if (path.startsWith("/api/sections/")) {
                    var section = guide.open(path.substring("/api/sections/".length()));
                    send(exchange, 200, "application/json", "{\"text\":" + quote(section.text()) + "}");
                } else if (Set.of("/", "/app.js", "/style.css", "/icon.svg").contains(path)) {
                    var file = path.equals("/") ? "/index.html" : path;
                    try (var input = WorkspaceExample.class.getResourceAsStream("/web" + file)) {
                        if (input == null) throw new IOException("Missing web asset");
                        var type = switch (path) {
                            case "/" -> "text/html";
                            case "/style.css" -> "text/css";
                            case "/icon.svg" -> "image/svg+xml";
                            default -> "text/javascript";
                        };
                        send(exchange, 200, type, new String(input.readAllBytes(), UTF_8));
                    }
                } else {
                    send(exchange, 404, "text/plain", "Not found");
                }
            } catch (SecurityException inaccessible) {
                send(exchange, 404, "text/plain", "Section unavailable");
            } catch (IllegalArgumentException malformed) {
                send(exchange, 400, "text/plain", "Invalid request");
            }
        }
    }

    private static String sections(List<Manual.Section> items) {
        return items.stream().map(s -> "{\"key\":" + quote(s.key()) + ",\"file\":" + quote(s.file())
                + ",\"title\":" + quote(s.title()) + ",\"line\":" + s.line()
                + ",\"edition\":" + quote(s.edition().substring(0, 8)) + "}").collect(Collectors.joining(",", "[", "]"));
    }

    private static String quote(String text) {
        var value = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') value.append('\\').append(c);
            else if (c < 32) value.append(String.format("\\u%04x", (int) c));
            else value.append(c);
        }
        return value.append('"').toString();
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override public void close() {
        server.stop(1);
        guide.close();
    }

    public static void main(String[] args) throws IOException {
        var guide = new Guide(Manual.load(), new Manual.Reader(Set.copyOf(Manual.FILES)));
        var server = new WorkspaceExample(guide, args.length == 0 ? 0 : Integer.parseInt(args[0]));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        System.out.println("Workspace ready at " + server.url() + "/");
    }
}
