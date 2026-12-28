package online.putl.harness.client;

import online.putl.harness.resource.Citation;
import online.putl.harness.resource.ResourceRef;
import online.putl.harness.runtime.tool.Tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** One model decision. A batch contains independent calls with all arguments already known. */
public sealed interface Decision {
    /** The adapter owns the lifetime and immutability of any attached DTOs. */
    final class Data {
        private static final Data EMPTY = new Data(null, null);
        private final Object value;
        private final Object metadata;
        private final List<String> sourceIds;
        private final List<Citation> citations;

        private Data(Object value, Object metadata) {
            this(value, metadata, List.of(), List.of());
        }

        private Data(Object value, Object metadata, List<String> sourceIds, List<Citation> citations) {
            this.value = value;
            this.metadata = metadata;
            this.sourceIds = sourceIds;
            this.citations = citations;
        }

        public Object value() { return value; }
        public Object metadata() { return metadata; }

        private Data withMetadata(Object metadata) {
            return new Data(value, Objects.requireNonNull(metadata), sourceIds, citations);
        }

        @Override public String toString() { return "[redacted]"; }
    }

    Data data();

    /** Host-only per-call measurements. They are never passed to another model or tool. */
    Decision withMetadata(Object metadata);

    record Use(Tool.Call call, Data data) implements Decision {
        public Use {
            Objects.requireNonNull(call);
            Objects.requireNonNull(data);
        }

        public Use(Tool.Call call) { this(call, Data.EMPTY); }

        @Override public Use withMetadata(Object metadata) {
            return new Use(call, data.withMetadata(metadata));
        }

        /** Bind the private argument to this dispatch only. The call contains public fields only. */
        public Use withInput(Object input) {
            return new Use(call, new Data(Objects.requireNonNull(input), data.metadata()));
        }
    }

    static Batch batch(Tool.Call... calls) {
        return new Batch(java.util.Arrays.stream(calls).map(Use::new).toList());
    }

    record Batch(List<Use> calls, Data data) implements Decision {
        public Batch {
            calls = List.copyOf(calls);
            if (calls.size() < 2) throw new IllegalArgumentException("A batch requires at least two calls");
            if (data.value() != null || !data.sourceIds.isEmpty() || !data.citations.isEmpty()
                    || calls.stream().anyMatch(use -> use.data().metadata() != null)) {
                throw new IllegalArgumentException("Attach model metadata once, to the batch");
            }
        }

        public Batch(List<Use> calls) { this(calls, Data.EMPTY); }

        @Override public Batch withMetadata(Object metadata) {
            return new Batch(calls, data.withMetadata(metadata));
        }
    }

    record Finish(String answer, Map<String, String> changes, Data data) implements Decision {
        public Finish {
            Objects.requireNonNull(answer);
            changes = Map.copyOf(changes);
            Objects.requireNonNull(data);
        }

        public Finish(String answer, Map<String, String> changes) {
            this(answer, changes, Data.EMPTY);
        }

        public Finish(String answer) {
            this(answer, Map.of());
        }

        @Override public Finish withMetadata(Object metadata) {
            return new Finish(answer, changes, data.withMetadata(metadata));
        }

        public Finish withValue(Object value) {
            return new Finish(answer, changes, new Data(Objects.requireNonNull(value), data.metadata(),
                    data.sourceIds, data.citations));
        }

        /** The model selects source tokens, never physical identities. */
        public Finish citing(String... sourceIds) {
            return new Finish(answer, changes, new Data(data.value, data.metadata, List.of(sourceIds), List.of()));
        }

        public List<String> sourceIds() { return data.sourceIds; }

        /** The runtime resolves fresh copies for stage acceptance and successful delivery. */
        public List<Citation> citations() { return data.citations; }

        public Optional<Finish> resolveCitations(Function<String, Optional<Citation>> resolve) {
            if (data.sourceIds.isEmpty()) return Optional.of(this);
            var unique = new LinkedHashMap<ResourceRef, Citation>();
            for (String id : data.sourceIds) {
                var result = resolve.apply(id);
                if (result.isEmpty()) return Optional.empty();
                var citation = result.get();
                unique.putIfAbsent(citation.ref(), citation);
            }
            return Optional.of(new Finish(answer, changes, new Data(data.value, data.metadata,
                    data.sourceIds, List.copyOf(unique.values()))));
        }

        public <T> Optional<T> value(Class<T> type) {
            return Optional.ofNullable(data.value()).filter(type::isInstance).map(type::cast);
        }
    }

    record Ask(String question, Data data) implements Decision {
        public Ask {
            if (question.isBlank()) throw new IllegalArgumentException("Missing question");
            Objects.requireNonNull(data);
        }

        public Ask(String question) { this(question, Data.EMPTY); }

        @Override public Ask withMetadata(Object metadata) {
            return new Ask(question, data.withMetadata(metadata));
        }
    }
}
