package com.cib.hyperqcloud.jobs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.springframework.stereotype.Component;

@Component
public class RecordingInspector {
    public AnalysisType inspect(Path xml, Path root) throws IOException {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setXMLResolver((a, b, c, d) -> { throw new XMLStreamException("External resources are forbidden"); });
        boolean effective = false;
        boolean exercise = false;
        String low = null, high = null, exerciseTime = null;
        AnalysisType detected = null;
        StringBuilder content = new StringBuilder();
        try (var input = Files.newInputStream(xml)) {
            var reader = factory.createXMLStreamReader(input);
            try {
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                        throw new InvalidPackageException("XML entities and document types are not allowed.");
                    }
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        content.setLength(0);
                        String element = reader.getLocalName();
                        if (element.equals("effectiveTime")) { effective = true; low = null; high = null; exerciseTime = null; }
                        if (effective && element.equals("exerciseTime")) exerciseTime = reader.getAttributeValue(null, "value");
                        if (effective && element.equals("low")) low = reader.getAttributeValue(null, "value");
                        if (effective && element.equals("high")) high = reader.getAttributeValue(null, "value");
                    } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                        if (content.length() < 4096) content.append(reader.getText(), 0, Math.min(reader.getTextLength(), 4096 - content.length()));
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        String value = content.toString().trim();
                        if (reader.getLocalName().equals("rectype") && value.equalsIgnoreCase("EXERCISE_ECG")) exercise = true;
                        if (value.toLowerCase(Locale.ROOT).endsWith(".ful") || reader.getLocalName().equalsIgnoreCase("external_reference")) {
                            validateWaveform(value, xml, root);
                        }
                        if (reader.getLocalName().equals("effectiveTime")) {
                            effective = false;
                            if (detected == null) detected = fromEffectiveTime(exerciseTime, low, high);
                        }
                        content.setLength(0);
                    }
                }
            } finally { reader.close(); }
        } catch (XMLStreamException e) {
            throw new InvalidPackageException("The recording XML is malformed or contains external entities.");
        }
        return exercise ? AnalysisType.STRESS : detected == null ? AnalysisType.REST : detected;
    }

    private AnalysisType fromEffectiveTime(String exercise, String low, String high) {
        if (exercise != null) return "0 0".equals(exercise.trim()) ? AnalysisType.REST : AnalysisType.STRESS;
        if (low != null && high != null) {
            try {
                var format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
                return Duration.between(LocalDateTime.parse(low, format), LocalDateTime.parse(high, format)).toMinutes() > 8
                        ? AnalysisType.STRESS : AnalysisType.REST;
            } catch (RuntimeException ignored) { /* Preserve the legacy Rest fallback. */ }
        }
        return AnalysisType.REST;
    }

    private void validateWaveform(String value, Path xml, Path root) {
        String normalized = value.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains(":")) throw new InvalidPackageException("Waveform references must be relative paths inside the ZIP.");
        Path path = xml.getParent().resolve(normalized).normalize().toAbsolutePath();
        if (!path.startsWith(root.toAbsolutePath().normalize()) || !Files.isRegularFile(path)) {
            throw new InvalidPackageException("A referenced waveform is missing or outside the ZIP.");
        }
    }
}
