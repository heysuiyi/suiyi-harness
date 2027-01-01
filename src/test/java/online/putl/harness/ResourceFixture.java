package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.Tool;

import java.util.Map;

/** Single-run resource scenarios. Tests of shared handles or sessions manage their own lifetime. */
final class ResourceFixture {
    static final Tool.Spec INSPECT = new Tool.Spec("inspect", "inspect", Map.of("ref", "target"));

    static RunResult runInWorkspace(Harness app, String task) {
        return runInWorkspace(app, new TaskRequest(task));
    }

    static RunResult runInWorkspace(Harness app, TaskRequest task) {
        try (var handle = app.openWorkspace("w", "owner"); var session = handle.conversation()) {
            return session.prompt(task).result();
        }
    }

    static String first(TurnRequest request) { return request.resources().targets().get(0).token(); }

    static Decision.Use inspect(String id, String ref) {
        return new Decision.Use(new Tool.Call(id, "inspect", Map.of("ref", ref)));
    }
}
