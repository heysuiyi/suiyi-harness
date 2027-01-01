package online.putl.harness.model.openai;

import online.putl.harness.model.*;
import online.putl.harness.model.internal.HttpModelTransport;
import online.putl.harness.model.message.AssistantMessage;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** One OpenAI-compatible Chat Completions endpoint. Safe to share across concurrent calls. */
public final class OpenAiChatModelAdapter implements ModelAdapter {
    static final String API = "openai-completions";

    private final HttpModelTransport transport;
    private final Supplier<String> apiKey;
    private final OpenAiChatOptions options;

    /** Use the complete endpoint URL. An empty key permits a local server without authentication. */
    public OpenAiChatModelAdapter(URI endpoint, String apiKey) {
        this(HttpClient.newHttpClient(), endpoint, () -> apiKey, Duration.ofMinutes(2), OpenAiChatOptions.defaults());
        Objects.requireNonNull(apiKey);
    }

    public OpenAiChatModelAdapter(HttpClient client, URI endpoint, Supplier<String> apiKey, Duration timeout,
                                  OpenAiChatOptions options) {
        this(new HttpModelTransport(client, endpoint, timeout), apiKey, options);
    }

    private OpenAiChatModelAdapter(HttpModelTransport transport, Supplier<String> apiKey, OpenAiChatOptions options) {
        this.transport = transport;
        this.apiKey = Objects.requireNonNull(apiKey);
        this.options = Objects.requireNonNull(options);
    }

    @Override public ModelCapabilities capabilities() { return options.capabilities(); }

    public OpenAiChatModelAdapter withStreaming(boolean enabled) {
        var c = capabilities();
        var next = new ModelCapabilities(enabled, c.tools(), c.images(), c.textWithToolCall());
        return new OpenAiChatModelAdapter(transport, apiKey, options.withCapabilities(next));
    }

    /** Enable only for routes verified to support text and tool calls in the same assistant message. */
    public OpenAiChatModelAdapter withTextWithToolCall(boolean enabled) {
        var c = capabilities();
        var next = new ModelCapabilities(c.streaming(), c.tools(), c.images(), enabled);
        return new OpenAiChatModelAdapter(transport, apiKey, options.withCapabilities(next));
    }

    @Override public AssistantMessage generate(ModelRequest request, ModelOutput output) throws Exception {
        var model = request.model().orElseThrow(() -> new IllegalArgumentException("Missing model"));
        byte[] body;
        String key;
        try {
            body = ChatRequest.encode(model, request, options);
            key = Objects.requireNonNull(apiKey.get());
        } catch (IOException | RuntimeException invalid) {
            throw new ModelTransportException(ModelTransportException.Kind.CONFIGURATION);
        }
        Map<String, String> headers = key.isEmpty() ? Map.of() : Map.of("Authorization", "Bearer " + key);
        return transport.post(body, headers, capabilities().streaming(), output, new ChatResponse(model, output));
    }
}
