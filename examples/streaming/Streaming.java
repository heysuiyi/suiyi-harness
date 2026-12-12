import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Offline gateway example. Each input event is one UTF-8 data line followed by a blank line. */
public final class Streaming {
    public static void main(String[] args) {
        var space = new Workspace("receive text", "read only", Map.of());
        var runtime = new AgentRuntime(space, new ContextAssembler(1024, b -> b.text().length(), List.of()));
        var role = new Role("reader", "return the complete answer", Set.of(), Set.of());

        StreamingModelClient gateway = (request, emit) -> {
            var answer = new StringBuilder();
            try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8.newDecoder()))) {
                while (!request.cancelled().getAsBoolean()) {
                    String line = input.readLine();
                    if (line == null) throw new EOFException("Missing terminal event");
                    if (!line.startsWith("data: ") || !"".equals(input.readLine())) {
                        throw new IOException("Incomplete or unsupported event");
                    }
                    String text = line.substring("data: ".length());
                    if (text.equals("[DONE]")) return new Decision.Finish(answer.toString());
                    if (text.length() > 8192 - answer.length()) throw new IOException("Answer too long");
                    answer.append(text);
                    emit.accept(text);
                }
                throw new CancellationException();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        };

        var output = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        var result = runtime.agent(new AgentProfile(role, Set.of()), Environment.empty(),
                        new ToolRegistry(List.of()), gateway)
                .requiring((request, finish) -> !finish.answer().isBlank())
                .runStreaming("receive", 1, delta -> {
                    output.println(delta.source() + " " + delta.text());
                    if (output.checkError()) throw new CancellationException();
                });
        output.println(result.status() + " " + result.message());
        if (result.status() != RunResult.Status.COMPLETED) System.exit(1);
    }
}
