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

    @Test void parsesCctFilenameWithFixedSuffix() {
        var metadata = parser.parseCct("杨柳芳-20261208-110105-33岁-女-CCT.xls");
        assertThat(metadata.patientName()).isEqualTo("杨柳芳");
        assertThat(metadata.sex()).isEqualTo("F");
        assertThat(metadata.ageYears()).isEqualTo(33);
        assertThat(metadata.examTime()).isEqualTo(LocalDateTime.of(2026, 12, 8, 11, 1, 5));
        assertThat(metadata.recordingStem()).isEqualTo("杨柳芳-20261208-110105-33岁-女-CCT");

        var reversed = parser.parseCct("郑海中-20261204-161952-男-59岁-CCT.XLS");
        assertThat(reversed.patientName()).isEqualTo("郑海中");
        assertThat(reversed.sex()).isEqualTo("M");
        assertThat(reversed.ageYears()).isEqualTo(59);
        assertThat(reversed.recordingStem()).isEqualTo("郑海中-20261204-161952-男-59岁-CCT");

        for (String bad : new String[] {
                "1.xls", "杨柳芳-20261208-110105-33岁-女.xls", "杨柳芳-20261208-110105-33岁-女-CCT.xlsx",
                "杨柳芳-20260230-110105-33岁-女-CCT.xls", "杨柳芳-20261208-110105-131岁-女-CCT.xls"
        }) {
            assertThatThrownBy(() -> parser.parseCct(bad)).as(bad).isInstanceOf(InvalidPackageException.class);
        }
    }

    @Test void parsesSzyFilenameWithFixedSuffix() {
        var metadata = parser.parseSzy("唐务秀-20261207-202112-70岁-女-SZY.pdf");
        assertThat(metadata.patientName()).isEqualTo("唐务秀");
        assertThat(metadata.sex()).isEqualTo("F");
        assertThat(metadata.ageYears()).isEqualTo(70);
        assertThat(metadata.examTime()).isEqualTo(LocalDateTime.of(2026, 12, 7, 20, 21, 12));
        assertThat(metadata.recordingStem()).isEqualTo("唐务秀-20261207-202112-70岁-女-SZY");

        var reversed = parser.parseSzy("唐务秀-20261207-202112-女-70岁-SZY.PDF");
        assertThat(reversed.patientName()).isEqualTo("唐务秀");
        assertThat(reversed.sex()).isEqualTo("F");
        assertThat(reversed.ageYears()).isEqualTo(70);
        assertThat(reversed.recordingStem()).isEqualTo("唐务秀-20261207-202112-女-70岁-SZY");

        for (String bad : new String[] {
                "2.pdf", "唐务秀-20261207-202112-70岁-女.pdf", "唐务秀-20261207-202112-70岁-女-SZY.xls",
                "唐务秀-20260230-202112-70岁-女-SZY.pdf", "唐务秀-20261207-202112-131岁-女-SZY.pdf"
        }) {
            assertThatThrownBy(() -> parser.parseSzy(bad)).as(bad).isInstanceOf(InvalidPackageException.class);
        }
    }
}
