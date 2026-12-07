package com.cib.hyperqcloud.jobs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class ProcessRunnerTest {
    @TempDir Path temp;
    private List<String> command(String mode, Path path) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return List.of(java, "-cp", Path.of("target/test-classes").toAbsolutePath().toString(),
                Fixture.class.getName(), mode, path.toString());
    }
    @Test void passesPathsWithSpacesWithoutShellExpansionAndCapturesExitCode() throws Exception {
        Path output = temp.resolve("recording with spaces.txt");
        int code = new ProcessRunner().run(command("write", output), temp, Map.of(), temp.resolve("log"), Duration.ofSeconds(10));
        assertThat(code).isEqualTo(7);
        assertThat(Files.readString(output)).isEqualTo("complete");
        assertThat(Files.readString(temp.resolve("log"))).contains("done");
    }
    @Test void terminatesProcessOnTimeout() {
        assertThatThrownBy(() -> new ProcessRunner().run(command("sleep", temp), temp, Map.of(),
                temp.resolve("log"), Duration.ofMillis(400))).isInstanceOf(AnalyzerException.class).hasMessageContaining("time limit");
    }
    public static class Fixture {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("sleep")) Thread.sleep(30_000);
            else {
                Files.writeString(Path.of(args[1]), "complete");
                System.out.println("done");
                System.exit(7);
            }
        }
    }
}
