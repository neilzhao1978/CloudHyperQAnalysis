package com.cib.hyperqcloud;

import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// Runs the real background workers: analysis, PDF storage, and the dedicated exam-delivery thread.
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:delivery_thread;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "app.worker-enabled=true", "app.work-directory=./target/test-delivery-thread", "app.delivery.poll-interval=200ms"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(WorkflowIntegrationTest.Fakes.class)
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
class ExamDeliveryThreadTest {
    private static final String ORG_ID = "00000000-0000-0000-0000-000000000003";
    private static final String STEM = "郭四姣-20260930-115403-51岁-女";
    private static final WorkflowIntegrationTest.Receiver receiver = WorkflowIntegrationTest.Receiver.start();
    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;

    @DynamicPropertySource
    static void deliveryEndpoint(DynamicPropertyRegistry registry) {
        registry.add("app.delivery.endpoint", () -> receiver.url() + "/exams");
    }

    @Test void deliveryThreadSendsFinishedExamsWithoutBlockingOnOtherWork(CapturedOutput output) throws Exception {
        assertThat(Thread.getAllStackTraces().keySet()).extracting(Thread::getName).contains("exam-delivery");
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", ORG_ID, "Thread Organization");
        String body = http.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"tester\",\"password\":\"test-password-12345\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.accessToken");
        byte[] zip;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry(STEM + ".xml"));
            archive.write("<r><effectiveTime><exerciseTime value=\"0 0\"/></effectiveTime></r>".getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            zip = bytes.toByteArray();
        }
        body = http.perform(multipart("/api/jobs").file(new MockMultipartFile("file", "recording.zip", "application/zip", zip))
                .param("orgId", ORG_ID).header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String exam = JsonPath.read(body, "$.job.examId");
        http.perform(multipart("/api/pdfs").file(new MockMultipartFile("file", STEM + ".pdf", "application/pdf",
                        "%PDF-1.7\nsource PDF\n%%EOF".getBytes(StandardCharsets.US_ASCII)))
                .param("orgId", ORG_ID).header("Authorization", "Bearer " + token)).andExpect(status().isAccepted());

        long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline && !"DELIVERED".equals(deliveryStatus(exam))) Thread.sleep(100);
        assertThat(deliveryStatus(exam)).isEqualTo("DELIVERED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_queue", Integer.class)).isZero();
        assertThat(receiver.requests).hasSize(1);
        assertThat((String) JsonPath.read(receiver.requests.getFirst().body(), "$.exam.id")).isEqualTo(exam);
        assertThat(output.getAll()).doesNotContain("sent JSON to ").doesNotContain("received HTTP ");
    }

    private String deliveryStatus(String examId) {
        return db.queryForList("SELECT status FROM exam_delivery WHERE exam_id = ?", String.class, examId)
                .stream().findFirst().orElse(null);
    }
}
