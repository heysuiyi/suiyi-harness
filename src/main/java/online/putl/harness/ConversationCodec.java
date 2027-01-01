package online.putl.harness;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.jsontype.NamedType;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.databind.util.StdConverter;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import online.putl.harness.ConversationLog.Commit;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.resource.ResourceRef;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.*;

/** Private format. Only named, sealed variants are decoded. No Java class names come from disk. */
final class ConversationCodec {
    private static final ObjectMapper JSON = mapper();

    private ConversationCodec() {}

    static byte[] encode(Commit commit) throws IOException { return JSON.writeValueAsBytes(commit); }

    static Commit decode(byte[] line) throws IOException { return JSON.readValue(line, Commit.class); }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    private interface Tagged {}

    private static ObjectMapper mapper() {
        var time = new SimpleModule();
        time.addSerializer(Instant.class, ToStringSerializer.instance);
        time.addDeserializer(Instant.class, new JsonDeserializer<>() {
            @Override public Instant deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                return Instant.parse(parser.getText());
            }
        });
        var factory = JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                // The trusted log can contain arbitrarily long text or base64 image blocks.
                .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build())
                .build();
        var json = new ObjectMapper(factory)
                .registerModule(new Jdk8Module()).registerModule(time)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .addMixIn(ConversationEntry.Content.class, Tagged.class)
                .addMixIn(Message.class, Tagged.class)
                .addMixIn(AssistantBlock.class, Tagged.class)
                .addMixIn(DataBlock.class, Tagged.class)
                .addMixIn(ResourceHistory.Exchange.class, Tagged.class)
                .addMixIn(ResourceHistory.class, ResourceFormat.class)
                .addMixIn(JsonObject.class, ArgumentFormat.class);
        json.registerSubtypes(
                new NamedType(ConversationEntry.MessageEntry.class, "message"),
                new NamedType(ConversationEntry.Custom.class, "custom"),
                new NamedType(ConversationEntry.Compaction.class, "compaction"),
                new NamedType(UserMessage.class, "user"), new NamedType(SystemMessage.class, "system"),
                new NamedType(AssistantMessage.class, "assistant"), new NamedType(ToolResultMessage.class, "toolResult"),
                new NamedType(TextBlock.class, "text"), new NamedType(ImageBlock.class, "image"),
                new NamedType(ReasoningSummaryBlock.class, "reasoningSummary"), new NamedType(ToolCallBlock.class, "toolCall"),
                new NamedType(ResourceHistory.Read.class, "read"), new NamedType(ResourceHistory.Page.class, "page"));
        return json;
    }

    // ResourceRef is a structured key. Its toString() is neither unique nor a storage format.
    @JsonSerialize(converter = WriteResources.class)
    @JsonDeserialize(converter = ReadResources.class)
    private interface ResourceFormat {}

    private record Alias(ResourceRef ref, String name) {}
    private record Resources(List<Alias> aliases, Map<String, ResourceHistory.Exchange> exchanges) {}

    private static final class WriteResources extends StdConverter<ResourceHistory, Resources> {
        @Override public Resources convert(ResourceHistory value) {
            var aliases = value.aliases().entrySet().stream().map(e -> new Alias(e.getKey(), e.getValue())).toList();
            return new Resources(aliases, value.exchanges());
        }
    }

    private static final class ReadResources extends StdConverter<Resources, ResourceHistory> {
        @Override public ResourceHistory convert(Resources value) {
            var aliases = new HashMap<ResourceRef, String>();
            for (var alias : value.aliases()) {
                if (aliases.put(alias.ref(), alias.name()) != null) throw new IllegalArgumentException("Duplicate alias");
            }
            return new ResourceHistory(aliases, value.exchanges());
        }
    }

    // JSON itself does not distinguish 1, 1L, BigInteger.ONE or decimal scale. Preserve exact
    // types for equality checks on paused tool calls. Tags live outside untrusted argument fields.
    @JsonSerialize(converter = WriteArguments.class)
    @JsonDeserialize(converter = ReadArguments.class)
    private interface ArgumentFormat {}

    private record Arguments(Map<String, Object> fields, Map<String, String> numbers) {}

    private static final class WriteArguments extends StdConverter<JsonObject, Arguments> {
        @Override public Arguments convert(JsonObject value) {
            var numbers = new LinkedHashMap<String, String>();
            return new Arguments(transform(value.values(), "", numbers, true), numbers);
        }
    }

    private static final class ReadArguments extends StdConverter<Arguments, JsonObject> {
        @Override public JsonObject convert(Arguments value) {
            var numbers = new HashMap<>(value.numbers());
            var fields = transform(value.fields(), "", numbers, false);
            if (!numbers.isEmpty()) throw new IllegalArgumentException("Unexpected number tag");
            return JsonObject.of(fields);
        }
    }

    private static Map<String, Object> transform(Map<?, ?> fields, String path, Map<String, String> numbers, boolean write) {
        var result = new LinkedHashMap<String, Object>();
        fields.forEach((key, value) -> {
            String name = (String) key;
            String pointer = path + "/" + name.replace("~", "~0").replace("/", "~1");
            result.put(name, transformValue(value, pointer, numbers, write));
        });
        return result;
    }

    private static Object transformValue(Object value, String path, Map<String, String> numbers, boolean write) {
        if (value instanceof Map<?, ?> nested) return transform(nested, path, numbers, write);
        if (value instanceof List<?> array) {
            var result = new ArrayList<>(array.size());
            for (int i = 0; i < array.size(); i++) {
                result.add(transformValue(array.get(i), path + "/" + i, numbers, write));
            }
            return result;
        }
        if (write) {
            if (!(value instanceof Number) || value instanceof Integer || value instanceof Double) return value;
            numbers.put(path, value instanceof Byte ? "i8" : value instanceof Short ? "i16"
                    : value instanceof Long ? "i64" : value instanceof Float ? "f32"
                    : value instanceof BigInteger ? "integer" : "decimal");
            return value.toString();
        }
        var kind = numbers.remove(path);
        if (kind == null) return value;
        String literal = (String) value;
        return switch (kind) {
            case "i8" -> Byte.valueOf(literal);
            case "i16" -> Short.valueOf(literal);
            case "i64" -> Long.valueOf(literal);
            case "f32" -> Float.valueOf(literal);
            case "integer" -> new BigInteger(literal);
            case "decimal" -> new BigDecimal(literal);
            default -> throw new IllegalArgumentException("Invalid number tag");
        };
    }
}
