package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
public class NativeAnalyzer implements Analyzer {
    private final AppProperties properties;
    private final ProcessRunner runner;
    public NativeAnalyzer(AppProperties properties, ProcessRunner runner) { this.properties = properties; this.runner = runner; }

    @Override
    public List<Path> analyze(AnalysisType type, Path xml, Path jobDirectory) throws Exception {
        Path executable = (type == AnalysisType.STRESS ? properties.stressExecutable() : properties.restExecutable()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(executable)) throw new AnalyzerException("Analyzer executable is missing. Check the configured bundle path.");
        Path reportExecutable = executable.resolveSibling(type == AnalysisType.STRESS ? "HyperQReportCli.exe" : "HyperQReportRestCli.exe");
        if (!Files.isRegularFile(reportExecutable)) throw new AnalyzerException("Report executable is missing. Refresh the configured analyzer bundle.");
        if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows")) throw new AnalyzerException("The supplied analyzers require Windows and .NET Framework 4.8.");
        // Schiller Stress passes a relative FUL name straight to the native reader.
        // The XML's directory is already unique to this job and keeps that reference valid.
        Path engine = xml.toAbsolutePath().getParent();
        // -hqlab: the CLIs' internal switch to analyze without checking or consuming a desktop license test.
        List<String> command = new ArrayList<>(List.of(executable.toString(), "-force", "-hqlab", "-lang", "cn", xml.toAbsolutePath().toString()));
        if (type == AnalysisType.REST) {
            try (var files = Files.list(xml.getParent())) {
                var ful = files.filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".ful")).toList();
                if (ful.size() == 1) command.add(ful.getFirst().toAbsolutePath().toString());
            }
        }
        String engineVariable = type == AnalysisType.STRESS ? "HYPERQCLI_ENGINE_DIR" : "HYPERQRESTCLI_ENGINE_DIR";
        int exit = runner.run(command, executable.getParent(), Map.of(engineVariable, engine.toAbsolutePath().toString()),
                jobDirectory.resolve("analyzer.log"), properties.processTimeout());
        if (exit != 0) {
            throw new AnalyzerException(switch (exit) {
                case 2 -> "The analyzer could not read the recording or waveform.";
                case 3 -> "The analyzer license is unavailable or exhausted.";
                default -> "The analyzer failed (exit code " + exit + "). Check the local job log.";
            });
        }
        String xmlName = xml.getFileName().toString();
        String stem = xmlName.substring(0, xmlName.length() - ".xml".length());
        Path bsp = engine.resolve(stem + "_bsp");
        requireOutput(bsp, "The analyzer exited without creating a non-empty BSP result.");
        List<String> reportCommand = List.of(reportExecutable.toString(), "-force", "-lang", "cn", "-out", engine.toString(), bsp.toString());
        // Report CLIs also initialize the native engine. Keep their relative logs private
        // to this job; templates and resources resolve against the executable directory.
        int reportExit = runner.run(reportCommand, engine, Map.of(), jobDirectory.resolve("report.log"), properties.processTimeout());
        if (reportExit != 0) {
            throw new AnalyzerException("Report generation failed (exit code " + reportExit
                    + "). Check Microsoft Print to PDF and the local report log.");
        }
        String reportStem = stem + (type == AnalysisType.STRESS ? "-S" : "-R");
        requireOutput(engine.resolve(reportStem + ".pdf"), "Report generation did not create a non-empty PDF.");
        requireOutput(engine.resolve(reportStem + ".xlsx"), "Report generation did not create a non-empty Excel report.");
        try (var files = Files.walk(jobDirectory.resolve("input"))) {
            List<Path> outputs = files.filter(Files::isRegularFile).filter(NativeAnalyzer::isOutput).toList();
            for (Path output : outputs) {
                if (Files.size(output) == 0) throw new AnalyzerException("The analyzer produced an empty output file.");
            }
            return outputs;
        }
    }
    private static void requireOutput(Path path, String message) throws Exception {
        if (!Files.isRegularFile(path) || Files.size(path) == 0) throw new AnalyzerException(message);
    }
    static boolean isBsp(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith("_bsp") || name.endsWith(".bsp");
    }
    private static boolean isOutput(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return isBsp(path) || name.endsWith("_vis.xml") || name.endsWith(".pdf") || name.endsWith(".xlsx");
    }
}
