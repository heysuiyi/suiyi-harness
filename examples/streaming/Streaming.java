import online.putl.harness.Communication;
import online.putl.harness.Harness;
import online.putl.harness.HarnessRuntime;
import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.core.StreamDelta;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Offline gateway example. Each input event is one UTF-8 data line followed by a blank line. */
public final class Streaming {
    public static void main(String[] args) {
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
        var role = new Role("reader", "return the complete answer", Set.of());
        var harness = Harness.builder().model(gateway).maxTurns(1)
                .workspace(c -> c.communication(new Communication() {
                    @Override public void progress(Role actor, StreamDelta delta) {
                        output.println(delta.source() + " " + delta.text());
                        if (output.checkError()) throw new CancellationException();
                    }
                }))
                .runtime((task, tools) -> List.of(new HarnessRuntime.Stage(role, task,
                        (request, finish) -> !finish.answer().isBlank())))
                .build();
        var result = harness.run("receive");
        output.println(result.status() + " " + result.message());
        if (result.status() != RunResult.Status.COMPLETED) System.exit(1);
    }
}
