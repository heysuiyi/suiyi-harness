package online.putl.example.coding;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;

/** A command runs with the user's OS privileges. The working directory is not a sandbox. */
final class Shell {
    private static final Set<String> PASSTHROUGH = Set.of("PATH", "JAVA_HOME", "SYSTEMROOT", "TEMP", "TMP");
    private static final int MAX_BYTES = 12_000;
    private final Path root;
    private final Duration timeout;
    private final Secrets secrets;

    Shell(Project project, Duration timeout, Secrets secrets) {
        this.root = project.root();
        this.timeout = timeout;
        this.secrets = secrets;
    }

    record Result(boolean success, String text) {}

    Result run(String command, BooleanSupplier cancelled) throws Exception {
        if (cancelled.getAsBoolean()) throw new CancellationException();
        if (command.isBlank()) return new Result(false, "Empty command");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        var args = windows
                ? List.of(System.getenv("SystemRoot") + "\\System32\\cmd.exe", "/d", "/c", command)
                : List.of("/bin/sh", "-c", command);
        var builder = new ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true);
        builder.environment().keySet().removeIf(key -> !PASSTHROUGH.contains(key.toUpperCase(java.util.Locale.ROOT)));
        Process process = builder.start();
        Thread cleanup = new Thread(() -> stop(process), "assistant-shell-stop");
        try {
            Runtime.getRuntime().addShutdownHook(cleanup);
            process.getOutputStream().close();
            var output = new FutureTask<>(() -> collect(process.getInputStream()));
            var reader = new Thread(output, "assistant-shell-output");
            reader.setDaemon(true);
            reader.start();
            long start = System.nanoTime();
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                if (System.nanoTime() - start >= timeout.toNanos()) return new Result(false, "Command timed out");
            }
            return new Result(process.exitValue() == 0,
                    "Exit " + process.exitValue() + "\n" + secrets.check(output.get(1, TimeUnit.SECONDS)));
        } finally {
            stop(process);
            try { Runtime.getRuntime().removeShutdownHook(cleanup); }
            catch (IllegalStateException ignored) { /* JVM is already shutting down. */ }
        }
    }

    private static String collect(InputStream input) throws IOException {
        try (input) {
            byte[] data = input.readNBytes(MAX_BYTES + 1);
            if (data.length <= MAX_BYTES) return new String(data, UTF_8);
            input.transferTo(java.io.OutputStream.nullOutputStream());
            return new String(data, 0, MAX_BYTES, UTF_8) + "\n[truncated]";
        }
    }

    private static void stop(Process process) {
        if (!process.isAlive()) return;
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        // On Windows the process holds its working directory until it actually exits.
        try { process.waitFor(2, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
