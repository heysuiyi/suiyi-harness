package online.putl.example.workspace;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceExampleTest {
    @Test void browserReadsOnlyTheAllowedProjectionAndCanReopenAQuotedResult() throws Exception {
        var manual = new Manual(Map.of("allowed.md", "## 可见\n有引号 \"x\"\n第二行", "internal.md", "## 禁止\n机密"));
        var guide = new Guide(manual, new Manual.Reader(Set.of("allowed.md")));
        var client = HttpClient.newHttpClient();
        var body = HttpResponse.BodyHandlers.ofString();
        try (var server = new WorkspaceExample(guide, 0)) {
            var list = URI.create(server.url() + "/api/sections");
            var json = client.send(HttpRequest.newBuilder(list).build(), body).body();
            assertTrue(json.contains("可见"));
            assertFalse(json.contains("internal"));
            assertFalse(json.contains("第二行"));
            String key = guide.browse().get(0).key();
            var request = HttpRequest.newBuilder(URI.create(server.url() + "/api/ask"))
                    .POST(HttpRequest.BodyPublishers.ofString("这里讲了什么？")).header("X-Section", key);
            var reply = client.send(request.build(), body);
            assertEquals(200, reply.statusCode());
            assertTrue(reply.body().contains("\"status\":\"COMPLETED\""));
            assertTrue(reply.body().contains("有引号 \\\"x\\\"\\u000a\\u000a第二行"));
            assertTrue(reply.body().contains(key));
            assertFalse(reply.body().contains("source="));
            assertEquals(403, client.send(request.header("Origin", "https://example.org").build(), body).statusCode());
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(list + "/" + key)).build(), body).statusCode());
            assertEquals(404, client.send(HttpRequest.newBuilder(URI.create(list + "/internal.md")).build(), body).statusCode());
        }
    }
}
