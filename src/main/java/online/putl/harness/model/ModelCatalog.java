package online.putl.harness.model;

import online.putl.harness.model.message.AssistantMessage;

import java.util.Map;
import java.util.Set;

/** A fixed allow-list. Both the capabilities and the exchange come from the same registered route. */
public final class ModelCatalog implements ModelAdapter {
    private final Map<ModelRef, ModelAdapter> routes;

    public ModelCatalog(Map<ModelRef, ? extends ModelAdapter> routes) {
        this.routes = Map.copyOf(routes);
        if (routes.isEmpty()) throw new IllegalArgumentException("Empty model catalog");
    }

    public Set<ModelRef> models() { return routes.keySet(); }

    @Override public ModelCapabilities capabilities(ModelRef model) {
        return route(model).capabilities(model);
    }

    @Override public AssistantMessage generate(ModelRequest request, ModelOutput output) throws Exception {
        var model = request.model().orElseThrow(() -> new IllegalArgumentException("Missing model route"));
        return route(model).generate(request, output);
    }

    private ModelAdapter route(ModelRef model) {
        var adapter = routes.get(model);
        if (adapter == null) throw new IllegalArgumentException("Unknown model route");
        return adapter;
    }
}
