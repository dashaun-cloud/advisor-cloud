package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.stereotype.Component;

@Component
public class Commands {

    private static final int OUTPUT_LIMIT = 2 * 1024 * 1024;

    public record Result(int exitCode, String output) {

        public boolean passed() {
            return exitCode == 0;
        }

        public String require(String operation) {
            if (!passed()) {
                throw new IllegalStateException(operation + " failed (exit " + exitCode + ")");
            }
            return output.strip();
        }

    }

    public Result run(Path dir, Map<String, String> extraEnvironment, Duration timeout, List<String> args) {
        var builder = new ProcessBuilder(args).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().keySet().retainAll(List.of("PATH", "JAVA_HOME", "HOME", "LANG", "LD_LIBRARY_PATH",
                "GIT_EXEC_PATH", "GIT_TEMPLATE_DIR", "GIT_SSL_CAINFO", "TZ", "SSL_CERT_FILE"));
        builder.environment().putAll(extraEnvironment);
        try {
            Process process = builder.start();
            try (var output = process.getInputStream()) {
                process.getOutputStream().close();
                var reader = new FutureTask<>(() -> {
                    byte[] bytes = output.readNBytes(OUTPUT_LIMIT + 1);
                    output.transferTo(java.io.OutputStream.nullOutputStream());
                    if (bytes.length > OUTPUT_LIMIT) {
                        throw new IOException("Tool output exceeded the capture limit");
                    }
                    return new String(bytes, StandardCharsets.UTF_8);
                });
                Thread.startVirtualThread(reader);
                try {
                    if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException(args.getFirst() + " timed out after " + timeout);
                    }
                    return new Result(process.exitValue(), reader.get(5, TimeUnit.SECONDS));
                }
                finally {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    if (process.isAlive()) {
                        process.destroyForcibly();
                    }
                }
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(args.getFirst() + " interrupted", e);
        }
        catch (IOException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Could not run " + args.getFirst(), e);
        }
    }

}
