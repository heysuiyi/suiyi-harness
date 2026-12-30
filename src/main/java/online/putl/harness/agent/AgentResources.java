package online.putl.harness.agent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Exact, host-selected classpath resources. No discovery or model-supplied paths. */
final class AgentResources {
    private AgentResources() {}

    static String id(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9-]*")) {
            throw new IllegalArgumentException("Invalid agent or skill ID");
        }
        return name;
    }

    static String read(Class<?> anchor, String path) {
        var loader = anchor.getClassLoader();
        if (loader == null) throw new IllegalArgumentException("Missing application class loader for " + path);
        try {
            var matches = loader.getResources(path);
            if (!matches.hasMoreElements()) throw new IllegalArgumentException("Missing resource: " + path);
            var resource = matches.nextElement();
            if (matches.hasMoreElements()) throw new IllegalArgumentException("Ambiguous resource: " + path);
            try (var stream = resource.openStream()) {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(stream.readAllBytes()))
                        .toString().replace("\r\n", "\n");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read UTF-8 resource: " + path, e);
        }
    }
}
