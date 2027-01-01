package online.putl.harness.model;

import online.putl.harness.model.message.AssistantMessage;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Reusable entry point for a single model exchange. No conversation or tool execution state. */
public final class ModelClient {
    private final ModelAdapter adapter;
    private final Optional<ModelRef> defaultModel;

    private ModelClient(ModelAdapter adapter, Optional<ModelRef> defaultModel) {
        this.adapter = Objects.requireNonNull(adapter);
        this.defaultModel = defaultModel;
    }

    public static ModelClient of(ModelAdapter adapter) {
        return new ModelClient(adapter, Optional.empty());
    }

    public static ModelClient of(ModelRef defaultModel, ModelAdapter adapter) {
        return new ModelClient(adapter, Optional.of(defaultModel));
    }

    /** Adapt a synchronous gateway that does not publish progress. */
    public static ModelClient of(Function<ModelRequest, AssistantMessage> generate) {
        Objects.requireNonNull(generate);
        return of((request, output) -> generate.apply(request));
    }

    public ModelCall generate(String prompt) {
        return generate(ModelRequest.text(prompt));
    }

    public Optional<ModelRef> defaultModel() { return defaultModel; }

    public ModelCapabilities capabilities() {
        return defaultModel.map(adapter::capabilities).orElseGet(adapter::capabilities);
    }

    public ModelCapabilities capabilities(ModelRef model) {
        return adapter.capabilities(Objects.requireNonNull(model));
    }

    public ModelCall generate(ModelRequest request) {
        Objects.requireNonNull(request);
        if (request.model().isEmpty() && defaultModel.isPresent()) {
            request = new ModelRequest(defaultModel, request.messages(), request.tools(), request.options());
        }
        return new ModelCall(adapter, request);
    }
}
