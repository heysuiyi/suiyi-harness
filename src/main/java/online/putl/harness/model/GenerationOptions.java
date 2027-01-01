package online.putl.harness.model;

import java.util.*;

/** Explicit generation choices. Adapters must reject unsupported choices rather than ignore them. */
public record GenerationOptions(
        OptionalDouble temperature,
        OptionalInt maxOutputTokens,
        OptionalDouble topP,
        List<String> stopSequences,
        Optional<String> reasoningEffort,
        Optional<ToolChoice> toolChoice,
        Optional<ResponseFormat> responseFormat) {

    public enum ToolChoice { AUTO, NONE, REQUIRED }
    public enum ResponseFormat { TEXT, JSON_OBJECT }

    public GenerationOptions {
        Objects.requireNonNull(temperature);
        Objects.requireNonNull(maxOutputTokens);
        Objects.requireNonNull(topP);
        Objects.requireNonNull(reasoningEffort);
        Objects.requireNonNull(toolChoice);
        Objects.requireNonNull(responseFormat);
        if (temperature.isPresent() && (!Double.isFinite(temperature.getAsDouble()) || temperature.getAsDouble() < 0)) {
            throw new IllegalArgumentException("Invalid temperature");
        }
        if (topP.isPresent() && !(topP.getAsDouble() >= 0 && topP.getAsDouble() <= 1)) {
            throw new IllegalArgumentException("Invalid topP");
        }
        if (maxOutputTokens.orElse(1) < 1) throw new IllegalArgumentException("Invalid output token limit");
        stopSequences = List.copyOf(stopSequences);
        if (stopSequences.stream().anyMatch(String::isEmpty)) throw new IllegalArgumentException("Empty stop sequence");
        if (reasoningEffort.filter(String::isBlank).isPresent()) throw new IllegalArgumentException("Empty effort");
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private OptionalDouble temperature = OptionalDouble.empty();
        private OptionalInt output = OptionalInt.empty();
        private OptionalDouble topP = OptionalDouble.empty();
        private List<String> stops = List.of();
        private String effort;
        private ToolChoice choice;
        private ResponseFormat format;

        public Builder temperature(double value) { temperature = OptionalDouble.of(value); return this; }
        public Builder maxOutputTokens(int value) { output = OptionalInt.of(value); return this; }
        public Builder topP(double value) { topP = OptionalDouble.of(value); return this; }
        public Builder stopSequences(String... values) { stops = List.of(values); return this; }
        public Builder reasoningEffort(String value) { effort = Objects.requireNonNull(value); return this; }
        public Builder toolChoice(ToolChoice value) { choice = Objects.requireNonNull(value); return this; }
        public Builder responseFormat(ResponseFormat value) { format = Objects.requireNonNull(value); return this; }

        public GenerationOptions build() {
            return new GenerationOptions(temperature, output, topP, stops, Optional.ofNullable(effort),
                    Optional.ofNullable(choice), Optional.ofNullable(format));
        }
    }

    @Override public String toString() { return "GenerationOptions[maxOutputTokens=" + maxOutputTokens + "]"; }
}
