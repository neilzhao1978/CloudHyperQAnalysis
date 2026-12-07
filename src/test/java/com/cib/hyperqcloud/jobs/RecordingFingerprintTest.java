package com.cib.hyperqcloud.jobs;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class RecordingFingerprintTest {
    @TempDir Path directory;

    @Test void repackagingAndXmlExtensionCaseDoNotChangeRecordingIdentity() throws Exception {
        Path first = Files.createDirectories(directory.resolve("first"));
        Path second = Files.createDirectories(directory.resolve("second/outer"));
        Path firstXml = Files.writeString(first.resolve("Patient-20261010-080000-45岁-男.xml"), "<r/>");
        Path secondXml = Files.writeString(second.resolve("Patient-20261010-080000-45岁-男.XML"), "<r/>");
        Files.writeString(first.resolve("wave.ful"), "waveform");
        Files.writeString(second.resolve("wave.ful"), "waveform");
        assertThat(RecordingFingerprint.of(firstXml, first))
                .isEqualTo(RecordingFingerprint.of(secondXml, directory.resolve("second")));
    }

    @Test void changedWaveformOrXmlIsADistinctRecording() throws Exception {
        Path xml = Files.writeString(directory.resolve("Patient-20261010-080000-45岁-男.xml"), "<r/>");
        Path waveform = Files.writeString(directory.resolve("wave.ful"), "first waveform");
        String original = RecordingFingerprint.of(xml, directory);
        Files.writeString(waveform, "corrected waveform");
        assertThat(RecordingFingerprint.of(xml, directory)).isNotEqualTo(original);
        Files.writeString(waveform, "first waveform");
        Files.writeString(xml, "<r><data>corrected</data></r>");
        assertThat(RecordingFingerprint.of(xml, directory)).isNotEqualTo(original);
    }
}
