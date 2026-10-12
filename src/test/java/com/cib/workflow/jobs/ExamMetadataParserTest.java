package com.cib.workflow.jobs;

import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExamMetadataParserTest {
    private final ExamMetadataParser parser = new ExamMetadataParser();

    @Test void readsDemographicsFromFilename() {
        var metadata = parser.parse(Path.of("郭四姣-20260930-115403-51岁-女.xml"));
        assertThat(metadata.patientId()).isNull();
        assertThat(metadata.patientName()).isEqualTo("郭四姣");
        assertThat(metadata.birthDate()).isNull();
        assertThat(metadata.ageYears()).isEqualTo(51);
        assertThat(metadata.sex()).isEqualTo("F");
        assertThat(metadata.examTime()).isEqualTo(LocalDateTime.of(2026, 9, 30, 11, 54, 3));
    }

    @Test void rejectsInvalidNamesAndDates() {
        for (String fileName : new String[] {"recording.xml", "郭四姣-20260230-115403-51岁-女.xml",
                "郭四姣-20260930-246000-51岁-女.xml", "郭四姣-20260930-115403-131岁-女.xml",
                "郭四姣-20260930-115403-51岁-F.xml"}) {
            assertThatThrownBy(() -> parser.parse(Path.of(fileName)))
                    .as(fileName).isInstanceOf(InvalidPackageException.class);
        }
    }

    @Test void pdfUsesIdenticalDemographicsAndStrictExtension() {
        assertThat(parser.parsePdf(Path.of("郭四姣-20260930-115403-51岁-女.PDF")))
                .isEqualTo(parser.parse(Path.of("郭四姣-20260930-115403-51岁-女.XML")));
        for (String name : new String[] {"recording.pdf", "郭四姣-20260230-115403-51岁-女.pdf",
                "郭四姣-20260930-115403-131岁-女.pdf", "郭四姣-20260930-115403-51岁-女.xml"}) {
            assertThatThrownBy(() -> parser.parsePdf(Path.of(name))).isInstanceOf(InvalidPackageException.class);
        }
        assertThatThrownBy(() -> parser.parse(Path.of("郭四姣-20260930-115403-51岁-女.pdf")))
                .isInstanceOf(InvalidPackageException.class);
    }
}
