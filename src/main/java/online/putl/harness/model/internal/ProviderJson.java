package online.putl.harness.model.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.content.ReasoningSummaryBlock;
import online.putl.harness.model.content.ToolCallBlock;
import online.putl.harness.model.message.AssistantMessage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.OptionalLong;

/** Shared wire format helpers. Limit this API to the bundled adapters. */
public final class ProviderJson {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};

    private ProviderJson() {}

    public static byte[] encode(Object value) throws IOException { return MAPPER.writeValueAsBytes(value); }
    public static String stringify(Object value) throws IOException { return MAPPER.writeValueAsString(value); }
    public static JsonNode read(InputStream input) throws IOException { return MAPPER.readTree(input); }

    /** Neither bundled protocol can safely reconstruct signed or summarized reasoning blocks. */
    public static void checkReplay(AssistantMessage message) {
        if (!message.response().signatures().isEmpty()
                || message.content().stream().anyMatch(ReasoningSummaryBlock.class::isInstance)) {
            throw new IllegalArgumentException("Unsupported reasoning history");
        }
    }

    public static ToolCallBlock call(String id, String name, String arguments) {
        try {
            var data = MAPPER.readValue(arguments, ARGUMENTS);
            if (data != null) return new ToolCallBlock(id, name, JsonObject.of(data));
        } catch (IOException | IllegalArgumentException invalid) {
            // Never expose model-generated argument data in an error.
        }
        return ToolCallBlock.invalid(id, name, "Expected a JSON object as tool arguments");
    }

    public static OptionalLong count(JsonNode node) throws IOException {
        if (node.isMissingNode() || node.isNull()) return OptionalLong.empty();
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 0) throw invalid();
        return OptionalLong.of(node.longValue());
    }

    public static int index(JsonNode node) throws IOException {
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < 0) throw invalid();
        return node.intValue();
    }

    public static String text(JsonNode node) throws IOException {
        if (!node.isTextual()) throw invalid();
        return node.textValue();
    }

    public static IOException invalid() { return new IOException("Invalid provider response"); }

    /** Return true from the handler on the provider-specific terminal event. */
    @FunctionalInterface
    public interface EventHandler {
        boolean accept(JsonNode data) throws IOException;
    }

    public static void events(InputStream input, EventHandler handler) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()));
        var event = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (!event.isEmpty()) event.append('\n');
                event.append(line, line.startsWith("data: ") ? 6 : 5, line.length());
            } else if (line.isEmpty() && !event.isEmpty()) {
                var data = event.toString();
                if ("[DONE]".equals(data)) return;
                if (handler.accept(MAPPER.readTree(data))) return;
                event.setLength(0);
            }
        }
        throw new EOFException("Incomplete event stream");
    }
}
