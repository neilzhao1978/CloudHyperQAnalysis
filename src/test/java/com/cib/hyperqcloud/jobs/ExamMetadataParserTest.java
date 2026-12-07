package com.cib.hyperqcloud.jobs;

import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
                "郭四姣-20260930-115403-51岁-F.xml", "郭四姣-20260230-115403-女-51岁.xml",
                "郭四姣-20260930-246000-女-51岁.xml", "郭四姣-20260930-115403-女-131岁.xml",
                "郭四姣-20260930-115403-女-051岁.xml", "郭四姣-20260930-115403-F-51岁.xml",
                "郭四姣-20260930-115403-女-51.xml", "郭四姣 -20260930-115403-女-51岁.xml",
                "郭四姣-20260930-115403-女-51岁.xml.tmp"}) {
            assertThatThrownBy(() -> parser.parse(Path.of(fileName)))
                    .as(fileName).isInstanceOf(InvalidPackageException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"男-48岁", "女-0岁", "男-130岁"})
    void acceptsGenderBeforeAgeAndPreservesExactStem(String demographics) {
        String stem = "冠脉狭窄合缺血案例一-20211103-155311-" + demographics;
        var metadata = parser.parse(Path.of(stem + ".XmL"));
        assertThat(metadata.patientName()).isEqualTo("冠脉狭窄合缺血案例一");
        assertThat(metadata.sex()).isEqualTo(demographics.startsWith("男") ? "M" : "F");
        assertThat(metadata.ageYears()).isEqualTo(Integer.parseInt(demographics.substring(2, demographics.length() - 1)));
        assertThat(metadata.examTime()).isEqualTo(LocalDateTime.of(2021, 11, 3, 15, 53, 11));
        assertThat(metadata.recordingStem()).isEqualTo(stem);
        assertThat(parser.parsePdf(stem + ".PdF")).isEqualTo(metadata);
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
