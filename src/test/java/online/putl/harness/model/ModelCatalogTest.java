package online.putl.harness.model;

import online.putl.harness.model.message.AssistantMessage;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ModelCatalogTest {
    @Test void resolvesTheSameImmutableRouteForCapabilitiesAndGeneration() {
        var a = new ModelRef("server-a", "same-name");
        var b = new ModelRef("server-b", "same-name");
        var routes = new HashMap<ModelRef, ModelAdapter>();
        routes.put(a, (request, output) -> AssistantMessage.text("a"));
        var capabilities = new ModelCapabilities(true, true, false, true);
        routes.put(b, new ModelAdapter() {
            @Override public ModelCapabilities capabilities(ModelRef model) {
                assertEquals(b, model);
                return capabilities;
            }

            @Override public AssistantMessage generate(ModelRequest request, ModelOutput output) {
                assertEquals(b, request.model().orElseThrow());
                return AssistantMessage.text("b");
            }
        });

        var catalog = new ModelCatalog(routes);
        var client = ModelClient.of(a, catalog);
        routes.clear();
        assertEquals(Set.of(a, b), catalog.models());
        assertEquals(ModelCapabilities.unknown(), client.capabilities());
        assertEquals(capabilities, client.capabilities(b));
        assertEquals("a", client.generate("default").result().text());
        assertEquals("b", client.generate(ModelRequest.builder().user("override").model(b).build()).result().text());

        var other = new ModelRef("server-a", "other");
        assertThrows(IllegalArgumentException.class, () -> client.capabilities(other));
        assertThrows(ModelException.class, () -> client.generate(ModelRequest.builder().user("x").model(other).build()).result());
        assertThrows(ModelException.class, () -> ModelClient.of(catalog).generate("no default").result());
        assertThrows(IllegalArgumentException.class, () -> new ModelCapabilities(false, false, false, true));
    }
}
