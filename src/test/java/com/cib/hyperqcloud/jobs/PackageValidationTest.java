package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class PackageValidationTest {
    @TempDir Path temp;
    private ZipExtractor extractor(long limit) {
        return new ZipExtractor(new AppProperties(null, Duration.ofHours(8), temp, Duration.ofMinutes(10),
                limit, 100, 10, false, temp, temp, null, null));
    }
    private Path archive(Map<String, String> files, Charset charset) throws Exception {
        Path zip = temp.resolve("upload.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip), charset)) {
            for (var file : files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return zip;
    }
    @Test void blocksTraversalAndDoesNotWriteOutsideExtraction() throws Exception {
        Path zip = archive(Map.of("../escape.xml", "<x/>"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> extractor(1000).extract(zip, temp.resolve("input"))).isInstanceOf(InvalidPackageException.class);
        assertThat(temp.resolve("escape.xml")).doesNotExist();
    }
    @Test void limitsActualExpandedBytes() throws Exception {
        Path zip = archive(Map.of("recording.xml", "x".repeat(10000)), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> extractor(100).extract(zip, temp.resolve("input"))).isInstanceOf(InvalidPackageException.class);
    }
    @Test void handlesChineseWindowsZipNames() throws Exception {
        Path zip = archive(Map.of("记录/测试.xml", "<test/>"), Charset.forName("GB18030"));
        assertThat(extractor(1000).extract(zip, temp.resolve("input")).getFileName().toString()).isEqualTo("测试.xml");
    }
    @Test void rejectsCaseCollisionsAndExecutablePayloads() throws Exception {
        Path zip = archive(Map.of("recording.xml", "<x/>", "RECORDING.XML", "<x/>"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> extractor(1000).extract(zip, temp.resolve("case"))).isInstanceOf(InvalidPackageException.class);
        Path executableZip = archive(Map.of("recording.xml", "<x/>", "run.exe", "binary"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> extractor(1000).extract(executableZip, temp.resolve("exe"))).isInstanceOf(InvalidPackageException.class);
    }
    @Test void detectsLegacySchillerAndEdanTypes() throws Exception {
        var inspector = new RecordingInspector();
        assertThat(inspector.inspect(xml("<r><rectype>EXERCISE_ECG</rectype></r>"), temp)).isEqualTo(AnalysisType.STRESS);
        assertThat(inspector.inspect(xml("<r><effectiveTime><exerciseTime value=\"0 0\"/></effectiveTime></r>"), temp)).isEqualTo(AnalysisType.REST);
        assertThat(inspector.inspect(xml("<r><effectiveTime><low value=\"20260101000000\"/><high value=\"20260101001000\"/></effectiveTime></r>"), temp)).isEqualTo(AnalysisType.STRESS);
    }
    @Test void rejectsXxeAndExternalWaveformPaths() throws Exception {
        var inspector = new RecordingInspector();
        Path xxe = xml("<!DOCTYPE r [<!ENTITY x SYSTEM \"file:///private\">]><r>&x;</r>");
        assertThatThrownBy(() -> inspector.inspect(xxe, temp)).isInstanceOf(InvalidPackageException.class);
        Path external = xml("<r><file>C:\\private.ful</file></r>");
        assertThatThrownBy(() -> inspector.inspect(external, temp)).isInstanceOf(InvalidPackageException.class);
    }
    private Path xml(String text) throws Exception {
        Path xml = temp.resolve("recording.xml");
        Files.writeString(xml, text);
        return xml;
    }
}
