package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

@EnabledOnOs(OS.WINDOWS)
class NativeAnalyzerTest {
    @TempDir Path temp;
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"STRESS", "REST"})
    void generatesReportsWithPrivateEngineDirectoryAndUnmodifiedPathArguments(AnalysisType type) throws Exception {
        Fixture fixture = prepare(type);
        Path ful = Files.writeString(fixture.input().resolve("recording.ful"), "waveform");
        List<List<String>> calls = new ArrayList<>();
        ProcessRunner runner = new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, Duration timeout) throws java.io.IOException {
                calls.add(command);
                assertThat(timeout).isEqualTo(Duration.ofSeconds(10));
                if (calls.size() == 1) {
                    List<String> expected = new ArrayList<>(List.of(fixture.executable().toString(), "-force", "-hqlab", "-lang", "cn", fixture.xml().toString()));
                    if (type == AnalysisType.REST) expected.add(ful.toString());
                    assertThat(command).containsExactlyElementsOf(expected);
                    assertThat(working).isEqualTo(fixture.executable().getParent());
                    String engineVariable = type == AnalysisType.STRESS ? "HYPERQCLI_ENGINE_DIR" : "HYPERQRESTCLI_ENGINE_DIR";
                    assertThat(environment).containsExactly(entry(engineVariable, fixture.input().toString()));
                    assertThat(Path.of(environment.get(engineVariable)).resolve("recording.ful")).isEqualTo(ful);
                    assertThat(log).isEqualTo(temp.resolve("analyzer.log"));
                    Files.writeString(fixture.bsp(), "<result/>");
                    if (type == AnalysisType.REST) Files.writeString(fixture.input().resolve("recording_vis.xml"), "<visualization/>");
                } else {
                    assertThat(command).containsExactly(fixture.reportExecutable().toString(), "-force", "-lang", "cn", "-out", fixture.input().toString(), fixture.bsp().toString());
                    assertThat(working).isEqualTo(fixture.input());
                    assertThat(environment).isEmpty();
                    assertThat(log).isEqualTo(temp.resolve("report.log"));
                    Files.writeString(fixture.pdf(), "%PDF-1.7");
                    Files.writeString(fixture.excel(), "workbook");
                }
                return 0;
            }
        };
        List<Path> outputs = new NativeAnalyzer(fixture.config(), runner).analyze(type, fixture.xml(), temp);
        assertThat(calls).hasSize(2);
        assertThat(outputs).contains(fixture.bsp(), fixture.pdf(), fixture.excel()).doesNotContain(fixture.xml(), ful);
        assertThat(outputs).hasSize(type == AnalysisType.REST ? 4 : 3);
    }

    @Test void missingReportExecutableStopsBeforeAnalysisConsumesALicense() throws Exception {
        Fixture fixture = prepare(AnalysisType.STRESS);
        Files.delete(fixture.reportExecutable());
        ProcessRunner runner = new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, Duration timeout) {
                fail("Analysis must not start with an incomplete bundle");
                return 0;
            }
        };
        assertThatThrownBy(() -> new NativeAnalyzer(fixture.config(), runner).analyze(AnalysisType.STRESS, fixture.xml(), temp))
                .isInstanceOf(AnalyzerException.class).hasMessageContaining("Report executable is missing");
    }

    @Test void analysisFailureDoesNotStartReporting() throws Exception {
        Fixture fixture = prepare(AnalysisType.STRESS);
        ProcessRunner runner = new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, Duration timeout) {
                assertThat(command.getFirst()).isEqualTo(fixture.executable().toString());
                return 3;
            }
        };
        assertThatThrownBy(() -> new NativeAnalyzer(fixture.config(), runner).analyze(AnalysisType.STRESS, fixture.xml(), temp))
                .isInstanceOf(AnalyzerException.class).hasMessageContaining("license");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingOrEmptyBspStopsBeforeReporting(boolean empty) throws Exception {
        Fixture fixture = prepare(AnalysisType.STRESS);
        ProcessRunner runner = new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, Duration timeout) throws java.io.IOException {
                assertThat(command.getFirst()).isEqualTo(fixture.executable().toString());
                if (empty) Files.createFile(fixture.bsp());
                return 0;
            }
        };
        assertThatThrownBy(() -> new NativeAnalyzer(fixture.config(), runner).analyze(AnalysisType.STRESS, fixture.xml(), temp))
                .isInstanceOf(AnalyzerException.class).hasMessageContaining("BSP");
    }

    @Test void failedReportProcessFailsTheJob() throws Exception {
        Fixture fixture = prepare(AnalysisType.REST);
        ProcessRunner runner = new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, Duration timeout) throws java.io.IOException {
                if (command.getFirst().equals(fixture.executable().toString())) {
                    Files.writeString(fixture.bsp(), "<result/>");
                    return 0;
                }
                return 2;
            }
        };
        assertThatThrownBy(() -> new NativeAnalyzer(fixture.config(), runner).analyze(AnalysisType.REST, fixture.xml(), temp))
                .isInstanceOf(AnalyzerException.class).hasMessageContaining("Report generation failed (exit code 2)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing PDF", "empty PDF", "missing Excel", "empty Excel"})
    void successfulExitWithMissingOrEmptyReportFailsTheJob(String outcome) throws Exception {
        Fixture fixture = prepare(AnalysisType.STRESS);
        ProcessRunner runner = new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, Duration timeout) throws java.io.IOException {
                if (command.getFirst().equals(fixture.executable().toString())) Files.writeString(fixture.bsp(), "<result/>");
                else {
                    if (!outcome.equals("missing PDF")) Files.writeString(fixture.pdf(), outcome.equals("empty PDF") ? "" : "%PDF-1.7");
                    if (!outcome.equals("missing Excel")) Files.writeString(fixture.excel(), outcome.equals("empty Excel") ? "" : "workbook");
                }
                return 0;
            }
        };
        assertThatThrownBy(() -> new NativeAnalyzer(fixture.config(), runner).analyze(AnalysisType.STRESS, fixture.xml(), temp))
                .isInstanceOf(AnalyzerException.class).hasMessageContaining(outcome.endsWith("PDF") ? "PDF" : "Excel");
    }

    private Fixture prepare(AnalysisType type) throws Exception {
        Path input = Files.createDirectories(temp.resolve("input/nested recording"));
        String stem = "测试病人-20261008-120000-51岁-女";
        Path xml = Files.writeString(input.resolve(stem + ".xml"), "<recording/>");
        Path bin = Files.createDirectories(temp.resolve("bundle with spaces"));
        Path executable = Files.writeString(bin.resolve("analyzer.exe"), "placeholder");
        Path reportExecutable = Files.writeString(bin.resolve(type == AnalysisType.STRESS ? "HyperQReportCli.exe" : "HyperQReportRestCli.exe"), "placeholder");
        String reportStem = stem + (type == AnalysisType.STRESS ? "-S" : "-R");
        var config = new AppProperties(null, null, temp, Duration.ofSeconds(10), 1000, 100, 10,
                false, executable, executable, null, null);
        return new Fixture(input, xml, input.resolve(stem + "_bsp"), executable, reportExecutable,
                input.resolve(reportStem + ".pdf"), input.resolve(reportStem + ".xlsx"), config);
    }

    private record Fixture(Path input, Path xml, Path bsp, Path executable, Path reportExecutable,
                           Path pdf, Path excel, AppProperties config) { }
}
