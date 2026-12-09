package com.cib.hyperqcloud;

import com.cib.hyperqcloud.delivery.ExamDeliveryWorker;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:delivery_payload_log;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "app.worker-enabled=false",
        "app.work-directory=./target/test-delivery-payload-log",
        "app.delivery.token=secret-delivery-token-do-not-log",
        "app.delivery.log-payload=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(WorkflowIntegrationTest.Fakes.class)
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
class ExamDeliveryPayloadLoggingTest {
    private static final String ORG_ID = "00000000-0000-0000-0000-000000000009";
    private static final String SZY_FILE = "唐务秀-20261207-202112-70岁-女-SZY.pdf";
    private static final WorkflowIntegrationTest.Receiver receiver = WorkflowIntegrationTest.Receiver.start();

    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;
    @Autowired ExamDeliveryWorker delivery;

    @DynamicPropertySource
    static void deliveryEndpoint(DynamicPropertyRegistry registry) {
        registry.add("app.delivery.endpoint", () -> receiver.url() + "/exams");
    }

    @Test void logsSentAndReceivedDeliveryJsonWithoutLoggingBearerToken(CapturedOutput output) throws Exception {
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", ORG_ID, "Logging Org");
        String login = http.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"tester\",\"password\":\"test-password-12345\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(login, "$.accessToken");
        String uploaded = http.perform(multipart("/api/szy")
                .file(new MockMultipartFile("file", SZY_FILE, "application/pdf",
                        "%PDF-1.7\nszy report\n%%EOF".getBytes(StandardCharsets.US_ASCII)))
                .param("orgId", ORG_ID)
                .header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String examId = JsonPath.read(uploaded, "$.job.examId");

        receiver.reply = req -> new WorkflowIntegrationTest.Reply(503, "{\"status\":\"ERROR\",\"message\":\"stub busy\"}");
        assertThat(delivery.deliverDue()).isZero();

        db.update("UPDATE exam_delivery SET next_attempt_at = ? WHERE exam_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), examId);
        receiver.reply = WorkflowIntegrationTest.Reply::ok;
        assertThat(delivery.deliverDue()).isEqualTo(1);

        String logs = output.getAll();
        assertThat(logs).contains("sent JSON to " + receiver.url() + "/exams: ");
        assertThat(logs).contains("\"patientName\":\"唐务秀\"");
        assertThat(logs).contains("\"role\":\"SZY_PDF\"");
        assertThat(logs).contains("received HTTP 503 response: {\"status\":\"ERROR\",\"message\":\"stub busy\"}");
        assertThat(logs).contains("received HTTP 200 response: {\"status\":\"OK\",\"examId\":\"" + examId + "\"}");
        assertThat(logs).doesNotContain("secret-delivery-token-do-not-log");
    }
}
