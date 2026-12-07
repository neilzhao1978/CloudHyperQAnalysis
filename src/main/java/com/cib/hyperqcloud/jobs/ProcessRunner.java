package com.cib.hyperqcloud.jobs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class ProcessRunner {
    public int run(List<String> command, Path workingDirectory, Map<String, String> environment,
                   Path log, Duration timeout) throws IOException, InterruptedException, AnalyzerException {
        var builder = new ProcessBuilder(command).directory(workingDirectory.toFile()).redirectErrorStream(true);
        builder.environment().putAll(environment);
        Process process = builder.start();
        Thread drain = Thread.ofVirtual().start(() -> {
            try (var input = process.getInputStream(); var output = Files.newOutputStream(log)) {
                byte[] bytes = new byte[8192];
                long remaining = 1024 * 1024;
                int read;
                while ((read = input.read(bytes)) != -1) {
                    int kept = (int) Math.min(remaining, read);
                    output.write(bytes, 0, kept);
                    remaining -= kept;
                }
            } catch (IOException ignored) { /* The process may close its streams during termination. */ }
        });
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new AnalyzerException("The analyzer exceeded its processing time limit.");
            }
            return process.exitValue();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(child -> { child.destroyForcibly(); });
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            drain.join(1000);
            process.getInputStream().close();
        }
    }
}
