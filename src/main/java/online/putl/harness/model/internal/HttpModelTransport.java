package online.putl.harness.model.internal;

import online.putl.harness.model.ModelOutput;
import online.putl.harness.model.ModelTransportException;
import online.putl.harness.model.message.AssistantMessage;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;

import static online.putl.harness.model.ModelTransportException.Kind.*;

/** Internal HTTP lifecycle shared by provider codecs. Never forwards a bearer secret on redirects. */
public final class HttpModelTransport {
    private static final int RESPONSE_LIMIT = 16 * 1024 * 1024;

    private final HttpClient client;
    private final URI endpoint;
    private final Duration timeout;

    public HttpModelTransport(HttpClient client, URI endpoint, Duration timeout) {
        this.client = Objects.requireNonNull(client);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.timeout = Objects.requireNonNull(timeout);
        if (client.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("Model HTTP client must disable redirects");
        }
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null
                || !("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))) {
            throw new IllegalArgumentException("Expected an HTTP(S) model endpoint");
        }
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Invalid timeout");
    }

    @FunctionalInterface
    public interface Decoder {
        AssistantMessage decode(InputStream body, boolean streaming) throws IOException;
    }

    public AssistantMessage post(byte[] body, Map<String, String> headers, boolean stream, ModelOutput output,
                                 Decoder decoder) throws InterruptedException, ModelTransportException {
        if (output.isCancelled()) throw new CancellationException();
        var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            headers.forEach(request::header);
        } catch (IllegalArgumentException invalid) {
            throw new ModelTransportException(CONFIGURATION);
        }
        long start = System.nanoTime();
        CompletableFuture<HttpResponse<InputStream>> pending;
        try {
            pending = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (RuntimeException failure) {
            throw new ModelTransportException(CONNECTION);
        }
        var cancel = output.onCancel(() -> pending.cancel(true));
        try (cancel) {
            var response = pending.get();
            var input = response.body();
            var close = output.onCancel(() -> closeQuietly(input));
            try (input; close) {
                int status = response.statusCode();
                if (status < 200 || status >= 300) throw new ModelTransportException(status);
                // A compatible gateway may send a complete JSON message even when asked for SSE.
                var type = response.headers().firstValue("content-type").orElse("").split(";", 2)[0].trim();
                boolean sse = stream && !"application/json".equalsIgnoreCase(type);
                long remaining = timeout.toNanos() - (System.nanoTime() - start);
                return decode(input, remaining, sse, decoder);
            }
        } catch (InterruptedException interrupted) {
            if (!pending.cancel(true)) pending.thenAccept(response -> closeQuietly(response.body()));
            throw interrupted;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (ExecutionException failure) {
            var kind = failure.getCause() instanceof HttpTimeoutException ? TIMEOUT : CONNECTION;
            throw new ModelTransportException(kind);
        } catch (ModelTransportException failure) {
            throw failure;
        } catch (Exception failure) {
            if (output.isCancelled()) throw new CancellationException();
            throw new ModelTransportException(CONNECTION);
        }
    }

    // BodyHandlers.ofInputStream completes at headers. Bound body reads with the same deadline.
    private static AssistantMessage decode(InputStream body, long remaining, boolean sse, Decoder decoder)
            throws ModelTransportException {
        if (remaining <= 0) throw new ModelTransportException(TIMEOUT);
        var deadline = new CompletableFuture<Void>();
        deadline.orTimeout(remaining, TimeUnit.NANOSECONDS).exceptionally(timeout -> {
            closeQuietly(body);
            return null;
        });
        try {
            var result = decoder.decode(new LimitedInputStream(body), sse);
            if (!deadline.complete(null)) throw new ModelTransportException(TIMEOUT);
            return result;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException invalid) {
            throw new ModelTransportException(deadline.isCompletedExceptionally() ? TIMEOUT : PROTOCOL);
        } finally {
            deadline.complete(null);
        }
    }

    private static void closeQuietly(InputStream input) {
        try { input.close(); } catch (IOException ignored) { }
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private int remaining = RESPONSE_LIMIT;

        private LimitedInputStream(InputStream input) { super(input); }

        @Override public int read() throws IOException {
            int value = super.read();
            if (value != -1) count(1);
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            int n = super.read(bytes, offset, length);
            if (n > 0) count(n);
            return n;
        }

        private void count(int n) throws IOException {
            remaining -= n;
            if (remaining < 0) throw new IOException("Model response size exceeded");
        }
    }
}
