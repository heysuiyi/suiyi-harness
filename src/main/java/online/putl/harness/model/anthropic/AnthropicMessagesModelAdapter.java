package online.putl.harness.model.anthropic;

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

/** A Messages API endpoint for text, user images and client-side tools. */
public final class AnthropicMessagesModelAdapter implements ModelAdapter {
    static final String API = "anthropic-messages";
    private final HttpModelTransport transport;
    private final Supplier<String> apiKey;
    private final ModelCapabilities capabilities;
    private final int defaultMaxTokens;

    public AnthropicMessagesModelAdapter(URI endpoint, String apiKey) {
        this(HttpClient.newHttpClient(), endpoint, () -> apiKey, Duration.ofMinutes(2),
                new ModelCapabilities(true, true, true, true), 4096);
        Objects.requireNonNull(apiKey);
    }

    public AnthropicMessagesModelAdapter(HttpClient client, URI endpoint, Supplier<String> apiKey, Duration timeout,
                                        ModelCapabilities capabilities, int defaultMaxTokens) {
        this(new HttpModelTransport(client, endpoint, timeout), apiKey, capabilities, defaultMaxTokens);
    }

    private AnthropicMessagesModelAdapter(HttpModelTransport transport, Supplier<String> apiKey,
                                         ModelCapabilities capabilities, int defaultMaxTokens) {
        if (defaultMaxTokens < 1) throw new IllegalArgumentException("Invalid output token limit");
        this.transport = transport;
        this.apiKey = Objects.requireNonNull(apiKey);
        this.capabilities = Objects.requireNonNull(capabilities);
        this.defaultMaxTokens = defaultMaxTokens;
    }

    @Override public ModelCapabilities capabilities() { return capabilities; }

    public AnthropicMessagesModelAdapter withStreaming(boolean enabled) {
        var next = new ModelCapabilities(enabled, capabilities.tools(), capabilities.images(),
                capabilities.textWithToolCall());
        return new AnthropicMessagesModelAdapter(transport, apiKey, next, defaultMaxTokens);
    }

    @Override public AssistantMessage generate(ModelRequest request, ModelOutput output) throws Exception {
        var model = request.model().orElseThrow(() -> new IllegalArgumentException("Missing model"));
        byte[] body;
        String key;
        try {
            body = MessagesRequest.encode(model, request, capabilities, defaultMaxTokens);
            key = Objects.requireNonNull(apiKey.get());
            if (key.isBlank()) throw new IllegalArgumentException("Missing API key");
        } catch (IOException | RuntimeException invalid) {
            throw new ModelTransportException(ModelTransportException.Kind.CONFIGURATION);
        }
        return transport.post(body, Map.of("x-api-key", key, "anthropic-version", "2023-06-01"),
                capabilities.streaming(), output, new MessagesResponse(model, output));
    }
}
