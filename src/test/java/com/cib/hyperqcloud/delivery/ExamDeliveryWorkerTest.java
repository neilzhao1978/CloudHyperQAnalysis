package com.cib.hyperqcloud.delivery;

import java.net.URI;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class ExamDeliveryWorkerTest {
    @ParameterizedTest
    @ValueSource(strings = {"https://receiver.example/hyperq", " http://10.0.0.5:8080/exams?key=1 ", "HTTPS://receiver.example"})
    void acceptsAbsoluteHttpEndpoints(String value) {
        assertThat(ExamDeliveryWorker.endpoint(value)).isEqualTo(URI.create(value.trim()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"receiver.example/hyperq", "/exams", "ftp://receiver.example/", "file:///tmp/exams",
            "https://receiver.example/a#fragment", "http://", "https://bad host/"})
    void rejectsOtherEndpoints(String value) {
        assertThatThrownBy(() -> ExamDeliveryWorker.endpoint(value)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Set DELIVERY_ENDPOINT to an absolute http or https URL.");
    }

    @ParameterizedTest
    @CsvSource({
            "INPUT, 郭四姣-20260930-115403-51岁-女.xml, RECORDING_XML",
            "INPUT, 郭四姣-20260930-115403-51岁-女.PDF, SOURCE_PDF",
            "OUTPUT, 郭四姣-20260930-115403-51岁-女_bsp, ANALYSIS_RESULT",
            "OUTPUT, 郭四姣-20260930-115403-51岁-女_vis.xml, REST_VISUALIZATION",
            "OUTPUT, 郭四姣-20260930-115403-51岁-女-R.pdf, REPORT_PDF",
            "OUTPUT, 郭四姣-20260930-115403-51岁-女-S.xlsx, REPORT_EXCEL",
            "OUTPUT, notes.txt, OTHER"})
    void classifiesArtifactsForReceivers(String kind, String fileName, String role) {
        assertThat(ExamDeliveryPayload.role(kind, fileName)).isEqualTo(role);
    }
}
