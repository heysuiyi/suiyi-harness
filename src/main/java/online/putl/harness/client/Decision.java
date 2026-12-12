package online.putl.harness.client;

import online.putl.harness.runtime.tool.Tool;

import java.util.Map;
import java.util.Objects;

/** Normalized, single action from a model or a deterministic policy. */
public sealed interface Decision {
    record Use(Tool.Call call) implements Decision {
        public Use { Objects.requireNonNull(call); }
    }

    record Finish(String answer, Map<String, String> changes) implements Decision {
        public Finish {
            Objects.requireNonNull(answer);
            changes = Map.copyOf(changes);
        }

        public Finish(String answer) {
            this(answer, Map.of());
        }
    }

    record Ask(String question) implements Decision {
        public Ask {
            if (question.isBlank()) throw new IllegalArgumentException("Missing question");
        }
    }
}
