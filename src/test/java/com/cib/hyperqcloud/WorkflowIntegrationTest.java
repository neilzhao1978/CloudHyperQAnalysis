package com.cib.hyperqcloud;

import com.cib.hyperqcloud.delivery.ExamDeliveryWorker;
import com.cib.hyperqcloud.jobs.*;
import com.cib.hyperqcloud.storage.ObjectStore;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(WorkflowIntegrationTest.Fakes.class)
class WorkflowIntegrationTest {
    private static final String ORG_ID = "00000000-0000-0000-0000-000000000001";
    private static final String OTHER_ORG_ID = "00000000-0000-0000-0000-000000000002";
    private static final String RECORDING_XML = "郭四姣-20260930-115403-51岁-女.xml";
    private static final String RECORDING_PDF = "郭四姣-20260930-115403-51岁-女.pdf";
    private static final Receiver receiver = Receiver.start();
    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;
    @Autowired JobRepository jobs;
    @Autowired JobWorker worker;
    @Autowired ArtifactCleanup cleanup;
    @Autowired com.cib.hyperqcloud.jobs.JobPackages packages;
    @Autowired com.cib.hyperqcloud.jobs.WorkDirectoryCleanup localCleanup;
    @Autowired PdfService pdfs;
    @Autowired PdfRepository pdfRepository;
    @Autowired TestAnalyzer analyzer;
    @Autowired TestStorage storage;
    @Autowired AppProperties properties;
    @Autowired com.cib.hyperqcloud.auth.AuthService auth;
    @Autowired ExamDeliveryWorker delivery;
    @Autowired com.cib.hyperqcloud.delivery.ExamDeliveryRepository deliveries;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @TempDir Path temp;

    // The worker is disabled in tests, so deliveries run only when a test calls deliverDue().
    @DynamicPropertySource
    static void deliveryEndpoint(DynamicPropertyRegistry registry) {
        registry.add("app.delivery.endpoint", () -> receiver.url() + "/exams?key=query-secret");
        registry.add("app.delivery.token", () -> "delivery-secret");
        registry.add("app.delivery.request-timeout", () -> "1s");
    }

    @BeforeEach void clear() {
        // Each test starts with an independent login budget, just like its database fixtures.
        ((java.util.Deque<?>) org.springframework.test.util.ReflectionTestUtils.getField(auth, "attempts")).clear();
        db.update("DELETE FROM exam_queue");
        db.update("DELETE FROM exam_redelivery_request");
        db.update("DELETE FROM exam_delivery");
        db.update("DELETE FROM artifact_cleanup");
        db.update("DELETE FROM exam_artifact");
        db.update("DELETE FROM uploaded_pdf_version");
        db.update("DELETE FROM uploaded_pdf");
        db.update("DELETE FROM analysis_job");
        db.update("DELETE FROM exam");
        db.update("DELETE FROM api_token");
        db.update("DELETE FROM organization");
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", ORG_ID, "Test Organization");
        db.update("DELETE FROM app_user WHERE username <> 'tester'");
        db.update("UPDATE app_user SET password = 'test-password-12345' WHERE username = 'tester'");
        analyzer.type = null;
        analyzer.fail = false;
        analyzer.reportFailure = false;
        analyzer.emptyReport = false;
        analyzer.delegate = null;
        storage.files.clear();
        storage.packages.clear();
        storage.failPackages = false;
        storage.failAfter = Integer.MAX_VALUE;
        storage.invalidOutputUrlAfter = Integer.MAX_VALUE;
        storage.failDelete = false;
        storage.afterUpload = null;
        receiver.requests.clear();
        receiver.reply = Reply::ok;
    }
    private String login() throws Exception {
        String body = http.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"tester\",\"password\":\"test-password-12345\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }
    private String issue(String username) throws Exception {
        return issue(username, ORG_ID);
    }
    private String issue(String username, String orgId) throws Exception {
        String body = http.perform(post("/api/tokens").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + login()).content("{\"username\":\"" + username + "\",\"orgId\":\"" + orgId + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }
    @Test void requiresAuthenticationAndRejectsWrongPassword() throws Exception {
        http.perform(get("/api/jobs")).andExpect(status().isUnauthorized());
        http.perform(get("/api/exams/recent")).andExpect(status().isUnauthorized());
        http.perform(get("/api/exams/history")).andExpect(status().isUnauthorized());
        http.perform(post("/api/jobs").contentType(MediaType.MULTIPART_FORM_DATA)).andExpect(status().isUnauthorized());
        http.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"tester\",\"password\":\"incorrect\"}"))
                .andExpect(status().isUnauthorized());
        db.update("INSERT INTO app_user(username,password) VALUES (?,?)", "other", "another-password");
        http.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"other\",\"password\":\"another-password\"}"))
                .andExpect(status().isUnauthorized());
    }
    @Test void onlyAdminIssuesAndRevokesPlainTextTokens() throws Exception {
        String admin = login();
        String expiresAt = Instant.now().plusSeconds(3600).toString();
        String body = http.perform(post("/api/tokens").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + admin)
                .content("{\"username\":\"client\",\"orgId\":\"" + ORG_ID + "\",\"expiresAt\":\"" + expiresAt + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.token");
        String id = JsonPath.read(body, "$.id");
        assertThat(db.queryForObject("SELECT token_value FROM api_token WHERE id = ?", String.class, id)).isEqualTo(token);
        assertThat(db.queryForObject("SELECT username FROM api_token WHERE id = ?", String.class, id)).isEqualTo("client");
        assertThat(db.queryForObject("SELECT org_id FROM api_token WHERE id = ?", String.class, id)).isEqualTo(ORG_ID);
        assertThat(JsonPath.read(body, "$.organizationName").toString()).isEqualTo("Test Organization");
        assertThat(db.queryForObject("SELECT password FROM app_user WHERE username = 'client'", String.class)).isNull();
        http.perform(get("/api/jobs").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        http.perform(get("/api/tokens").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        http.perform(get("/api/organizations").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        http.perform(post("/api/tokens").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"other\"}"))
                .andExpect(status().isForbidden());
        http.perform(delete("/api/tokens/" + id).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
        http.perform(delete("/api/tokens/" + id).header("Authorization", "Bearer " + admin))
                .andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT revoked_at FROM api_token WHERE id = ?", java.sql.Timestamp.class, id)).isNotNull();
        http.perform(get("/api/jobs").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        http.perform(post("/api/jobs").contentType(MediaType.MULTIPART_FORM_DATA)
                .header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        http.perform(post("/api/auth/logout").header("Authorization", "Bearer " + admin)).andExpect(status().isOk());
        http.perform(get("/api/tokens").header("Authorization", "Bearer " + admin)).andExpect(status().isUnauthorized());
    }
    @Test void requiresOrganizationAndCanCreateOneWithToken() throws Exception {
        String admin = login();
        http.perform(get("/api/organizations")).andExpect(status().isUnauthorized());
        http.perform(get("/api/organizations").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].name").value("Test Organization"));
        http.perform(post("/api/tokens").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"client\"}"))
                .andExpect(status().isBadRequest());
        http.perform(post("/api/tokens").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"client\",\"orgId\":\"missing\"}"))
                .andExpect(status().isBadRequest());
        http.perform(post("/api/tokens").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"client\",\"orgId\":\"" + ORG_ID + "\",\"organizationName\":\"New Org\"}"))
                .andExpect(status().isBadRequest());
        String body = http.perform(post("/api/tokens").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"client\",\"organizationName\":\"New Org\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.organizationName").value("New Org"))
                .andReturn().getResponse().getContentAsString();
        String createdOrgId = JsonPath.read(body, "$.orgId");
        assertThat(db.queryForObject("SELECT org_id FROM api_token WHERE id = ?", String.class,
                (String) JsonPath.read(body, "$.id"))).isEqualTo(createdOrgId);
        http.perform(get("/api/organizations").header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$[1].name").value("Test Organization"))
                .andExpect(jsonPath("$[0].name").value("New Org"));
        http.perform(get("/api/tokens").header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$[0].orgId").value(createdOrgId));
        http.perform(post("/api/tokens").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"client\",\"organizationName\":\"New Org\"}"))
                .andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM api_token WHERE kind = 'API'", Integer.class)).isEqualTo(1);
    }
    @Test void organizationsSupportCreateReadRenameAndDeleteWithoutChangingIds() throws Exception {
        String admin = login();
        String created = http.perform(post("/api/organizations").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"  New Clinic  \"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.name").value("New Clinic"))
                .andExpect(jsonPath("$.examCount").value(0)).andExpect(jsonPath("$.tokenCount").value(0))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(created, "$.id");
        http.perform(get("/api/organizations/" + id).header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("New Clinic"));
        http.perform(put("/api/organizations/" + id).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Renamed Clinic\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.name").value("Renamed Clinic"));
        http.perform(delete("/api/organizations/" + id).header("Authorization", "Bearer " + admin))
                .andExpect(status().isNoContent());
        http.perform(get("/api/organizations/" + id).header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM organization", Integer.class)).isEqualTo(1);
    }

    @Test void organizationCrudIsAdminOnlyForEveryRoute() throws Exception {
        String token = issue("client");
        for (String credential : List.of("", token)) {
            var requests = List.of(get("/api/organizations"), get("/api/organizations/" + ORG_ID),
                    post("/api/organizations").contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"clinic\",\"name\":\"Clinic\"}"),
                    put("/api/organizations/" + ORG_ID).contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"clinic\",\"name\":\"Clinic\"}"),
                    delete("/api/organizations/" + ORG_ID));
            for (var request : requests) {
                if (!credential.isEmpty()) request.header("Authorization", "Bearer " + credential);
                http.perform(request).andExpect(credential.isEmpty() ? status().isUnauthorized() : status().isForbidden());
            }
        }
        assertThat(db.queryForObject("SELECT name FROM organization WHERE id = ?", String.class, ORG_ID)).isEqualTo("Test Organization");
    }

    @Test void organizationIdsCanBeEnteredAndEdited() throws Exception {
        String admin = login();
        http.perform(post("/api/organizations").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\" clinic_01 \",\"name\":\"Clinic\"}"))
                .andExpect(status().isCreated()).andExpect(header().string("Location", "/api/organizations/clinic_01"))
                .andExpect(jsonPath("$.id").value("clinic_01"));
        http.perform(put("/api/organizations/clinic_01").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"Clinic-02\",\"name\":\"Renamed Clinic\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("Clinic-02"))
                .andExpect(jsonPath("$.name").value("Renamed Clinic"));
        http.perform(get("/api/organizations/clinic_01").header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());
        http.perform(get("/api/organizations/Clinic-02").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("Clinic-02"));
    }

    @Test void organizationIdsRejectUnsafeValuesAndConflictsWithoutChangingAssignments() throws Exception {
        String admin = login();
        for (String invalid : List.of("", "   ", "x".repeat(37), "../clinic", "clinic/name", "clinic\\\\name",
                "clinic name", "clinic?name", "clinic#name", "机构", "_clinic", "-clinic")) {
            for (var request : List.of(post("/api/organizations"), put("/api/organizations/" + ORG_ID))) {
                http.perform(request.header("Authorization", "Bearer " + admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"" + invalid + "\",\"name\":\"Clinic\"}"))
                        .andExpect(status().isBadRequest());
            }
        }
        String token = issue("client");
        String job = submit(token, AnalysisType.REST, "AUTO");
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Clinic");
        http.perform(post("/api/organizations").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"" + ORG_ID + "\",\"name\":\"Clinic\"}"))
                .andExpect(status().isConflict());
        http.perform(put("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"" + OTHER_ORG_ID + "\",\"name\":\"Renamed\"}"))
                .andExpect(status().isConflict());
        http.perform(put("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"new-id\",\"name\":\"Other Clinic\"}"))
                .andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT name FROM organization WHERE id = ?", String.class, ORG_ID)).isEqualTo("Test Organization");
        assertThat(auth.authenticate(token).orElseThrow().orgId()).isEqualTo(ORG_ID);
        assertThat(jobs.find(job, "client", ORG_ID, false)).isPresent();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM organization WHERE id = 'new-id'", Integer.class)).isZero();
    }

    @Test void organizationIdChangesPreserveTokensExamsPdfsAndStoredObjects() throws Exception {
        String token = issue("client");
        String revoked = issue("revoked-client");
        db.update("UPDATE api_token SET revoked_at = CURRENT_TIMESTAMP WHERE token_value = ?", revoked);
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Clinic");
        String other = issue("client", OTHER_ORG_ID);
        String job = submit(token, AnalysisType.REST, "AUTO");
        String pdf = submitPdfVersion(token, RECORDING_PDF, null, "first version");
        String version = db.queryForObject("SELECT staging_id FROM uploaded_pdf WHERE id = ?", String.class, pdf);
        assertThat(submitPdfVersion(token, RECORDING_PDF, null, "second version")).isEqualTo(pdf);
        String pending = submitPdf(token, RECORDING_PDF.replace("115403", "120000"), null);
        worker.process(jobs.claimNext().orElseThrow());
        var artifacts = db.queryForList("SELECT * FROM exam_artifact ORDER BY id");
        var history = db.queryForList("SELECT * FROM uploaded_pdf_version ORDER BY version_id");
        String exam = jobs.find(job, "client", ORG_ID, false).orElseThrow().examId();
        String admin = login();
        http.perform(put("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"clinic-01\",\"name\":\"Renamed Clinic\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("clinic-01"))
                .andExpect(jsonPath("$.examCount").value(2)).andExpect(jsonPath("$.tokenCount").value(2));
        assertThat(db.queryForList("SELECT org_id FROM api_token WHERE token_value IN (?,?)", String.class, token, revoked))
                .containsOnly("clinic-01");
        assertThat(auth.authenticate(revoked)).isEmpty();
        assertThat(auth.authenticate(token).orElseThrow().orgId()).isEqualTo("clinic-01");
        assertThat(db.queryForObject("SELECT org_id FROM exam WHERE id = ?", String.class, exam)).isEqualTo("clinic-01");
        assertThat(pdfRepository.find(pending, "client", "clinic-01", false)).isPresent();
        assertThat(db.queryForList("SELECT * FROM exam_artifact ORDER BY id")).isEqualTo(artifacts);
        assertThat(db.queryForList("SELECT * FROM uploaded_pdf_version ORDER BY version_id")).isEqualTo(history);
        http.perform(get("/api/jobs/" + job + "/input/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        http.perform(get("/api/pdfs/" + pdf + "/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        http.perform(get("/api/pdfs/" + pdf + "/versions/" + version + "/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        http.perform(get("/api/jobs/" + job).header("Authorization", "Bearer " + other)).andExpect(status().isNotFound());
        http.perform(get("/api/pdfs/" + pdf).header("Authorization", "Bearer " + other)).andExpect(status().isNotFound());
        assertThat(submit(token, AnalysisType.REST, "AUTO")).isEqualTo(job);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(JsonPath.<String>read(receiver.requests.getFirst().body(), "$.exam.organization.id")).isEqualTo("clinic-01");
        String newJob = submitXml(token, recording(AnalysisType.REST), null, RECORDING_XML.replace("115403", "120000"));
        assertThat(jobs.artifacts(newJob)).allSatisfy(artifact -> assertThat(artifact.objectKey()).startsWith("tests/clinic-01/"));
        assertThat(pdfRepository.find(pending, "client", "clinic-01", false).orElseThrow().status()).isEqualTo("STORED");
        http.perform(delete("/api/organizations/clinic-01").header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict());
    }

    @Test void organizationNamesAreValidatedAndDuplicatesOrMissingIdsAreRejected() throws Exception {
        String admin = login();
        for (String invalid : List.of("", "   ", "x".repeat(151))) {
            for (var request : List.of(post("/api/organizations"), put("/api/organizations/" + ORG_ID))) {
                http.perform(request.header("Authorization", "Bearer " + admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + invalid + "\"}"))
                        .andExpect(status().isBadRequest());
            }
        }
        http.perform(post("/api/organizations").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(post("/api/organizations").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Test Organization\"}"))
                .andExpect(status().isConflict());
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Clinic");
        http.perform(put("/api/organizations/" + OTHER_ORG_ID).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Test Organization\"}"))
                .andExpect(status().isConflict());
        http.perform(put("/api/organizations/missing").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Clinic\"}"))
                .andExpect(status().isNotFound());
        http.perform(delete("/api/organizations/missing").header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());
    }

    @Test void organizationRenamePreservesAssignmentsAndDeleteProtectsExamsAndRevokedTokens() throws Exception {
        String token = issue("client");
        String job = submit(token, AnalysisType.REST, "AUTO");
        String exam = jobs.find(job, "client", ORG_ID, false).orElseThrow().examId();
        String admin = login();
        http.perform(put("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Renamed Clinic\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.examCount").value(1))
                .andExpect(jsonPath("$.tokenCount").value(1));
        http.perform(get("/api/tokens").header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$[0].organizationName").value("Renamed Clinic"));
        assertThat(db.queryForObject("SELECT org_id FROM exam WHERE id = ?", String.class, exam)).isEqualTo(ORG_ID);
        http.perform(delete("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict());
        db.update("UPDATE api_token SET revoked_at = CURRENT_TIMESTAMP WHERE token_value = ?", token);
        http.perform(delete("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict());
        db.update("DELETE FROM api_token WHERE org_id = ?", ORG_ID);
        http.perform(delete("/api/organizations/" + ORG_ID).header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_artifact WHERE job_id = ?", Integer.class, job)).isEqualTo(1);
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Clinic");
        String unusedToken = issue("client", OTHER_ORG_ID);
        db.update("UPDATE api_token SET revoked_at = CURRENT_TIMESTAMP WHERE token_value = ?", unusedToken);
        http.perform(delete("/api/organizations/" + OTHER_ORG_ID).header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict());
    }

    @Test void expiredTokensAndPastExpiryAreRejected() throws Exception {
        String admin = login();
        http.perform(post("/api/tokens").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"client\",\"orgId\":\"" + ORG_ID + "\",\"expiresAt\":\"2000-01-01T00:00:00Z\"}"))
                .andExpect(status().isBadRequest());
        String token = issue("client");
        db.update("UPDATE api_token SET expires_at = TIMESTAMP '2000-01-01 00:00:00' WHERE token_value = ?", token);
        http.perform(get("/api/jobs").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }
    @Test void legacyAdminPasswordBecomesPlainTextAfterLogin() throws Exception {
        db.update("UPDATE app_user SET password = ? WHERE username = 'tester'",
                new BCryptPasswordEncoder().encode("test-password-12345"));
        login();
        assertThat(db.queryForObject("SELECT password FROM app_user WHERE username = 'tester'", String.class))
                .isEqualTo("test-password-12345");
    }
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"STRESS", "REST"})
    void processesRecordingAndPersistsCosUrls(AnalysisType type) throws Exception {
        String token = issue("tester");
        String id = submit(token, type, "AUTO");
        String queued = http.perform(get("/api/jobs/" + id).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.job.status").value("QUEUED"))
                .andExpect(jsonPath("$.job.analysisDurationMs").doesNotExist())
                .andExpect(jsonPath("$.inputs.length()").value(1))
                .andExpect(jsonPath("$.outputs.length()").value(0))
                .andReturn().getResponse().getContentAsString();
        String inputId = JsonPath.read(queued, "$.inputs[0].id");
        String inputKey = jobs.artifacts(id).stream().filter(a -> a.kind().equals("INPUT"))
                .findFirst().orElseThrow().objectKey();
        assertThat(inputKey).contains("/" + ORG_ID + "/郭四姣-20260930-115403-51岁-女/" + id + "/")
                .endsWith(RECORDING_XML);
        assertThat(new String(storage.files.get(inputKey), StandardCharsets.UTF_8)).contains("<");
        http.perform(get("/api/jobs/" + id + "/inputs/" + inputId + "/download")
                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.url").exists());
        http.perform(get("/api/jobs/" + id + "/input/download")
                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.url").exists());
        http.perform(get("/api/jobs/" + id + "/outputs/" + inputId + "/download")
                .header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(analyzer.type).isEqualTo(type);
        int outputCount = type == AnalysisType.REST ? 4 : 3;
        assertThat(storage.files).hasSize(outputCount + 1);
        assertThat(storage.files.keySet()).allMatch(key -> key.startsWith(
                inputKey.substring(0, inputKey.lastIndexOf('/') + 1)));
        String body = http.perform(get("/api/jobs/" + id).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.job.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.job.analysisDurationMs").isNumber())
                .andExpect(jsonPath("$.inputs.length()").value(1))
                .andExpect(jsonPath("$.outputs.length()").value(outputCount)).andReturn().getResponse().getContentAsString();
        String artifactId = JsonPath.read(body, "$.outputs[0].id");
        assertThat(db.queryForList("SELECT object_url FROM exam_artifact", String.class))
                .allMatch(url -> url.startsWith("https://test.cos.example/"));
        assertThat(db.queryForList("SELECT kind FROM exam_artifact", String.class))
                .containsOnly("INPUT", "OUTPUT").hasSize(outputCount + 1);
        assertOutputArtifacts(id, type);
        http.perform(get("/api/jobs/" + id + "/outputs/" + artifactId + "/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.url").exists());
        // The original ZIP is archived beside the stored XML; nothing stays in WORK_DIRECTORY.
        assertThat(jobs.packageKey(id).orElseThrow()).isEqualTo(
                jobs.artifacts(id).stream().filter(a -> a.kind().equals("INPUT")).findFirst().orElseThrow()
                        .objectKey().replaceFirst("/[^/]+$", "/upload.zip"));
        assertThat(Path.of("target/test-jobs", id)).doesNotExist();
    }
    @Test void xmlFilenameDefinesAnIndividualExamAndItsArtifacts() throws Exception {
        String token = issue("tester");
        String rest = submitXml(token, recording(AnalysisType.REST), null, "Alex Chen-20261008-091530-46岁-女.xml");
        String restExam = jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        String stress = submitXml(token, recording(AnalysisType.STRESS), null, "Alex Chen-20261008-103000-46岁-女.xml");
        String stressExam = jobs.find(stress, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(stressExam).isNotEqualTo(restExam);
        assertThat(jobs.artifacts(rest)).hasSize(5).allMatch(a -> a.examId().equals(restExam));
        assertThat(jobs.artifacts(stress)).hasSize(4).allMatch(a -> a.examId().equals(stressExam));
        http.perform(get("/api/exams").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].patientName").value("Alex Chen"))
                .andExpect(jsonPath("$[0].ageYears").value(46))
                .andExpect(jsonPath("$[0].sex").value("F"))
                .andExpect(jsonPath("$[0].type").value("Stress"));
    }
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"STRESS", "REST"})
    void eachTypeCreatesItsOwnExamRegardlessOfRecordingAndUploadOrder(AnalysisType firstType) throws Exception {
        String token = issue("tester");
        String first = submitXml(token, recording(firstType), null, "Exact Name-20261008-153000-46岁-女.xml");
        AnalysisType secondType = firstType == AnalysisType.REST ? AnalysisType.STRESS : AnalysisType.REST;
        String second = submitXml(token, recording(secondType), null, "Exact Name-20261008-080000-46岁-女.XML");
        String firstExam = jobs.find(first, "tester", ORG_ID, false).orElseThrow().examId();
        String secondExam = jobs.find(second, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(secondExam).isNotEqualTo(firstExam);
        worker.process(jobs.claimNext().orElseThrow());
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(db.queryForList("SELECT type FROM exam", String.class)).containsExactlyInAnyOrder("Rest", "Stress");
        assertThat(db.queryForList("SELECT status FROM analysis_job", String.class)).containsOnly("SUCCEEDED");
        assertThat(jobs.artifacts(first)).allMatch(a -> a.examId().equals(firstExam));
        assertThat(jobs.artifacts(second)).allMatch(a -> a.examId().equals(secondExam));
    }
    @ParameterizedTest
    @ValueSource(strings = {
            "郭四娇-20260930-115403-51岁-女.xml",
            "郭四姣-20261001-115403-51岁-女.xml",
            "郭四姣-20260930-115403-52岁-女.xml",
            "郭四姣-20260930-115403-51岁-男.xml"
    })
    void differingFilenameFieldsDoNotGroupAndCannotBeForcedIntoAnExam(String xmlName) throws Exception {
        String token = issue("tester");
        String first = submitXml(token, recording(AnalysisType.REST), null);
        String examId = jobs.find(first, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(submitXmlStatus(token, recording(AnalysisType.STRESS), examId, null, xmlName)).isEqualTo(400);
        String second = submitXml(token, recording(AnalysisType.STRESS), null, xmlName);
        assertThat(jobs.find(second, "tester", ORG_ID, false).orElseThrow().examId()).isNotEqualTo(examId);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isEqualTo(2);
        assertThat(storage.files).hasSize(2);
    }
    @Test void matchingIsCaseSensitive() throws Exception {
        String token = issue("tester");
        String first = submitXml(token, "<r/>", null, "Alex-20261008-080000-46岁-女.xml");
        String second = submitXml(token, "<r/>", null, "alex-20261008-090000-46岁-女.xml");
        assertThat(jobs.find(first, "tester", ORG_ID, false).orElseThrow().examId())
                .isNotEqualTo(jobs.find(second, "tester", ORG_ID, false).orElseThrow().examId());
    }
    @Test void differentUploadersKeepSeparateXmlExamsAndPrivateDownloads() throws Exception {
        String firstToken = issue("tester");
        String secondToken = issue("other");
        String rest = submitXml(firstToken, recording(AnalysisType.REST), null);
        String stress = submitXml(secondToken, recording(AnalysisType.STRESS), null);
        assertThat(jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId())
                .isNotEqualTo(jobs.find(stress, "other", ORG_ID, false).orElseThrow().examId());
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + secondToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].exam.type").value("Stress"))
                .andExpect(jsonPath("$[0].recordings.length()").value(1));
        http.perform(get("/api/jobs/" + rest + "/input/download").header("Authorization", "Bearer " + secondToken))
                .andExpect(status().isNotFound());
    }

    @Test void examHistoryPagesByExamTimeAndKeepsOwnerAndOrganizationScope() throws Exception {
        String token = issue("tester");
        issue("other");
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Second Organization");
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < 25; index++) {
            String id = java.util.UUID.randomUUID().toString();
            ids.add(id);
            var examTime = java.time.LocalDateTime.of(2026, 10, 1, 8, 0).plusDays(index);
            // Reverse creation order to ensure the list uses exam time rather than upload order.
            db.update("INSERT INTO exam(id,username,org_id,patient_name,sex,age_years,exam_time,exam_date,created_at) "
                            + "VALUES (?,'tester',?,'Demo Patient','F',46,?,?,?)", id, ORG_ID,
                    java.sql.Timestamp.valueOf(examTime), java.sql.Date.valueOf(examTime.toLocalDate()),
                    java.sql.Timestamp.from(Instant.parse("2026-10-01T00:00:00Z").minusSeconds(index)));
        }
        for (String username : List.of("tester", "other")) {
            String org = username.equals("tester") ? OTHER_ORG_ID : ORG_ID;
            db.update("INSERT INTO exam(id,username,org_id,patient_name,exam_time,created_at) "
                    + "VALUES (?,?,?,'Hidden Patient','2027-01-01 08:00:00',CURRENT_TIMESTAMP)",
                    java.util.UUID.randomUUID().toString(), username, org);
        }
        String result = http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(20))
                .andExpect(jsonPath("$[0].exam.id").value(ids.getLast()))
                .andExpect(jsonPath("$[19].exam.id").value(ids.get(5)))
                .andExpect(jsonPath("$[0].recordings.length()").value(0))
                .andReturn().getResponse().getContentAsString();
        List<String> returned = JsonPath.read(result, "$[*].exam.id");
        assertThat(returned).containsExactlyElementsOf(ids.subList(5, 25).reversed());
        String firstPage = http.perform(get("/api/exams/history").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.pageSize").value(20)).andExpect(jsonPath("$.total").value(25))
                .andExpect(jsonPath("$.items.length()").value(20))
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<String>>read(firstPage, "$.items[*].exam.id"))
                .containsExactlyElementsOf(returned);
        String secondPage = http.perform(get("/api/exams/history").param("page", "1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.total").value(25)).andExpect(jsonPath("$.items.length()").value(5))
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<String>>read(secondPage, "$.items[*].exam.id"))
                .containsExactlyElementsOf(ids.subList(0, 5).reversed());
        for (String page : List.of("2", "2147483647")) {
            http.perform(get("/api/exams/history").param("page", page).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0))
                    .andExpect(jsonPath("$.total").value(25));
        }
        http.perform(get("/api/exams/history").param("page", "-1").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest());
        http.perform(get("/api/exams/history").param("page", "2").param("size", "10")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.pageSize").value(10))
                .andExpect(jsonPath("$.total").value(25)).andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.items[0].exam.id").value(ids.get(4)));
        for (String size : List.of("0", "-1", "101", "2147483647")) {
            http.perform(get("/api/exams/history").param("size", size).header("Authorization", "Bearer " + token))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test void examHistorySearchFiltersByNameOrganizationDateAndTypeWithinScope() throws Exception {
        String token = issue("tester");
        String admin = login();
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Chengdu Heart_Clinic");
        issue("other", OTHER_ORG_ID);
        record Row(String id, String user, String org, String name, String patientId, String time, String type) { }
        var rows = List.of(
                new Row("10000000-0000-0000-0000-000000000001", "tester", ORG_ID, "徐昌勇", "P-001", "2026-12-03 09:52:02", "Stress"),
                new Row("10000000-0000-0000-0000-000000000002", "tester", ORG_ID, "郭四姣", "P-002", "2026-12-01 23:59:59", "Rest"),
                new Row("10000000-0000-0000-0000-000000000003", "tester", ORG_ID, "Ann 100%", "X_9", "2026-11-30 08:00:00", "Stress"),
                new Row("10000000-0000-0000-0000-000000000004", "other", OTHER_ORG_ID, "徐昌勇", "P-001", "2026-12-02 10:00:00", "Rest"));
        for (Row row : rows) {
            db.update("INSERT INTO exam(id,username,org_id,patient_name,patient_id,exam_time,exam_date,type,created_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)", row.id(), row.user(), row.org(), row.name(),
                    row.patientId(), java.sql.Timestamp.valueOf(row.time()),
                    java.sql.Date.valueOf(row.time().substring(0, 10)), row.type());
        }
        java.util.function.BiFunction<String, Map<String, String>, List<String>> search = (bearer, params) -> {
            var request = get("/api/exams/history").header("Authorization", "Bearer " + bearer);
            params.forEach(request::param);
            try {
                return JsonPath.read(http.perform(request).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.items[*].exam.id");
            } catch (Exception error) { throw new IllegalStateException(error); }
        };
        String id1 = rows.get(0).id(), id2 = rows.get(1).id(), id3 = rows.get(2).id(), id4 = rows.get(3).id();
        // The admin sees every organization; keyword matches name, patient ID or organization name.
        assertThat(search.apply(admin, Map.of("q", " 徐昌勇 "))).containsExactly(id1, id4);
        assertThat(search.apply(admin, Map.of("q", "p-00"))).containsExactly(id1, id4, id2);
        assertThat(search.apply(admin, Map.of("q", "heart_clinic"))).containsExactly(id4);
        // LIKE wildcards in the keyword are literal.
        assertThat(search.apply(admin, Map.of("q", "100%"))).containsExactly(id3);
        assertThat(search.apply(admin, Map.of("q", "_"))).containsExactly(id4, id3);
        assertThat(search.apply(admin, Map.of("q", "%"))).containsExactly(id3);
        assertThat(search.apply(admin, Map.of("orgId", OTHER_ORG_ID))).containsExactly(id4);
        assertThat(search.apply(admin, Map.of("type", "rest"))).containsExactly(id4, id2);
        assertThat(search.apply(admin, Map.of("type", "STRESS"))).containsExactly(id1, id3);
        // Dates are inclusive calendar days.
        assertThat(search.apply(admin, Map.of("from", "2026-12-01", "to", "2026-12-02"))).containsExactly(id4, id2);
        assertThat(search.apply(admin, Map.of("to", "2026-11-30"))).containsExactly(id3);
        assertThat(search.apply(admin, Map.of("q", "徐昌勇", "type", "STRESS", "from", "2026-12-03"))).containsExactly(id1);
        assertThat(search.apply(admin, Map.of("q", "", "orgId", " ", "type", ""))).containsExactly(id1, id4, id2, id3);
        http.perform(get("/api/exams/history").param("q", "徐昌勇").param("size", "1")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1));
        // A token user never reaches another owner's or organization's exams through search.
        assertThat(search.apply(token, Map.of("q", "徐昌勇"))).containsExactly(id1);
        assertThat(search.apply(token, Map.of("orgId", OTHER_ORG_ID))).isEmpty();
        assertThat(search.apply(token, Map.of("q", "heart"))).isEmpty();
        for (var invalid : List.of(Map.of("type", "both"), Map.of("from", "2026-12-03", "to", "2026-12-01"),
                Map.of("from", "not-a-date"), Map.of("q", "x".repeat(101)))) {
            var request = get("/api/exams/history").header("Authorization", "Bearer " + admin);
            invalid.forEach(request::param);
            http.perform(request).andExpect(status().isBadRequest());
        }
    }

    @Test void deliveryHistoryPagesAllNotificationsWithStableTiesAndAdminAuthorization() throws Exception {
        String admin = login();
        String apiToken = issue("tester");
        var queued = java.sql.Timestamp.from(Instant.parse("2026-11-01T10:00:00Z"));
        // Deliberately tie activity times across all statuses and both sides of the history union.
        for (int index = 0; index < 26; index++) {
            String examId = "delivery-exam-" + String.format("%02d", index);
            db.update("INSERT INTO exam(id,username,org_id,patient_name,type,created_at) VALUES (?,'tester',?,'Demo Patient','Rest',CURRENT_TIMESTAMP)",
                    examId, ORG_ID);
            if (index % 5 != 0) {
                String state = switch (index % 5) { case 1 -> "DELIVERED"; case 2 -> "RETRY"; default -> "SENDING"; };
                db.update("INSERT INTO exam_delivery(id,exam_id,queued_at,status,attempt_count,last_attempt_at) VALUES (?,?,?,?,1,?)",
                        "notification-" + String.format("%02d", index), examId, queued, state, queued);
            }
            if (index % 5 == 0 || index % 5 == 2 || index % 5 == 3) {
                db.update("INSERT INTO exam_queue(exam_id,type,entered_at) VALUES (?,'Rest',?)", examId, queued);
            }
        }
        // A new notification for a previously delivered exam must appear alongside its old history.
        db.update("INSERT INTO exam_queue(exam_id,type,entered_at) VALUES ('delivery-exam-01','Rest',?)",
                java.sql.Timestamp.from(queued.toInstant().plusSeconds(1)));
        List<String> notificationKeys = new ArrayList<>();
        List<String> statuses = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            String body = http.perform(get("/api/deliveries/history").param("page", String.valueOf(page)).param("size", "10")
                            .header("Authorization", "Bearer " + admin))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(27))
                    .andExpect(jsonPath("$.page").value(page)).andExpect(jsonPath("$.pageSize").value(10))
                    .andExpect(jsonPath("$.waiting").value(12)).andExpect(jsonPath("$.retrying").value(5))
                    .andExpect(jsonPath("$.items.length()").value(page == 2 ? 7 : 10))
                    .andReturn().getResponse().getContentAsString();
            List<Map<String, Object>> items = JsonPath.read(body, "$.items");
            for (var item : items) {
                @SuppressWarnings("unchecked") var state = (Map<String, Object>) item.get("delivery");
                notificationKeys.add(item.get("examId") + "/" + state.get("queuedAt"));
                statuses.add((String) state.get("status"));
            }
            String repeated = http.perform(get("/api/deliveries/history").param("page", String.valueOf(page)).param("size", "10")
                            .header("Authorization", "Bearer " + admin))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(JsonPath.<List<Object>>read(repeated, "$.items")).isEqualTo(items);
        }
        assertThat(notificationKeys).hasSize(27).doesNotHaveDuplicates();
        assertThat(statuses).containsOnly("WAITING", "SENDING", "RETRY", "DELIVERED", "WITHDRAWN");
        assertThat(statuses.stream().filter("WAITING"::equals).count()).isEqualTo(7);
        assertThat(statuses.stream().filter("WITHDRAWN"::equals).count()).isEqualTo(5);
        String first = http.perform(get("/api/deliveries/history").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(20))
                .andExpect(jsonPath("$.items[0].examId").value("delivery-exam-01"))
                .andExpect(jsonPath("$.items[0].delivery.status").value("WAITING"))
                .andReturn().getResponse().getContentAsString();
        String overview = http.perform(get("/api/deliveries").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<Object>>read(overview, "$.recent")).isEqualTo(JsonPath.read(first, "$.items"));
        for (String page : List.of("3", "2147483647")) {
            http.perform(get("/api/deliveries/history").param("page", page).header("Authorization", "Bearer " + admin))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        }
        http.perform(get("/api/deliveries/history").param("page", "-1").header("Authorization", "Bearer " + admin))
                .andExpect(status().isBadRequest());
        for (String size : List.of("0", "101")) {
            http.perform(get("/api/deliveries/history").param("size", size).header("Authorization", "Bearer " + admin))
                    .andExpect(status().isBadRequest());
        }
        http.perform(get("/api/deliveries/history").header("Authorization", "Bearer " + apiToken)).andExpect(status().isForbidden());
        http.perform(get("/api/deliveries/history")).andExpect(status().isUnauthorized());
    }

    @Test void adminExamOverviewIncludesDeliveredExamsFromAllUploadersWithoutPrivateFileAccess() throws Exception {
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Second Organization");
        String firstToken = issue("first-clinic");
        String secondToken = issue("second-clinic", OTHER_ORG_ID);
        String admin = login();
        List<String> examIds = new ArrayList<>();
        for (String token : List.of(firstToken, secondToken)) {
            String jobId = submitXml(token, recording(AnalysisType.STRESS), null);
            var job = jobs.claimNext().orElseThrow();
            worker.process(job);
            examIds.add(job.examId());
            String pdfId = submitPdf(token, RECORDING_PDF, null);
            delivery.deliverDue();
            http.perform(get("/api/jobs/" + jobId).header("Authorization", "Bearer " + admin))
                    .andExpect(status().isNotFound());
            http.perform(get("/api/jobs/" + jobId + "/input/download").header("Authorization", "Bearer " + admin))
                    .andExpect(status().isNotFound());
            String artifactId = jobs.artifacts(jobId).stream().filter(a -> a.kind().equals("OUTPUT")).findFirst().orElseThrow().id();
            http.perform(get("/api/jobs/" + jobId + "/outputs/" + artifactId + "/download")
                    .header("Authorization", "Bearer " + admin)).andExpect(status().isNotFound());
            http.perform(post("/api/jobs/" + jobId + "/retry").header("Authorization", "Bearer " + admin))
                    .andExpect(status().isNotFound());
            http.perform(get("/api/pdfs/" + pdfId + "/download").header("Authorization", "Bearer " + admin))
                    .andExpect(status().isNotFound());
            http.perform(get("/api/exams/history").header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                    .andExpect(jsonPath("$.items[0].exam.id").value(job.examId()))
                    .andExpect(jsonPath("$.items[0].recordings[0].job.id").value(jobId))
                    .andExpect(jsonPath("$.items[0].delivery.status").value("DELIVERED"));
        }
        String history = http.perform(get("/api/exams/history").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].recordings.length()").value(0))
                .andExpect(jsonPath("$.items[1].recordings.length()").value(0))
                .andExpect(jsonPath("$.items[0].delivery.status").value("DELIVERED"))
                .andExpect(jsonPath("$.items[1].delivery.status").value("DELIVERED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<String>>read(history, "$.items[*].exam.id"))
                .containsExactlyInAnyOrderElementsOf(examIds);
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        http.perform(get("/api/deliveries").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.recent.length()").value(2));
    }

    @Test void recentExamsListsIndividualRecordingsAndCompletionState() throws Exception {
        String token = issue("tester");
        String rest = submitXml(token, recording(AnalysisType.REST), null);
        String restExam = jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$[0].exam.completedAt").isEmpty());
        submitPdf(token, RECORDING_PDF, null);
        String stress = submitXml(token, recording(AnalysisType.STRESS), null, RECORDING_XML.replace("115403", "125403"));
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].recordings.length()").value(1))
                .andExpect(jsonPath("$[0].recordings[0].job.id").value(stress))
                .andExpect(jsonPath("$[1].exam.id").value(restExam))
                .andExpect(jsonPath("$[1].exam.completedAt").isNotEmpty())
                .andExpect(jsonPath("$[1].recordings[0].outputs.length()").value(4));
    }
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"STRESS", "REST"})
    void laterSameTypeRecordingPreservesEveryEarlierExamAndArtifact(AnalysisType type) throws Exception {
        String token = issue("tester");
        String early = submitXml(token, recording(type), null, "Exact Name-20261008-080000-46岁-女.xml");
        worker.process(jobs.claimNext().orElseThrow());
        var earlierArtifacts = jobs.artifacts(early);
        String late = submitXml(token, recording(type), null, "Exact Name-20261008-100000-46岁-女.xml");
        assertThat(jobs.artifacts(early)).containsExactlyElementsOf(earlierArtifacts);
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        for (var artifact : earlierArtifacts) assertThat(storage.files).containsKey(artifact.objectKey());
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(late, "tester", ORG_ID, false).orElseThrow().examId())
                .isNotEqualTo(jobs.find(early, "tester", ORG_ID, false).orElseThrow().examId());
        assertThat(storage.files).hasSize(earlierArtifacts.size() * 2);
    }
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"STRESS", "REST"})
    void olderRecordingUploadedLastIsStillAnalyzed(AnalysisType type) throws Exception {
        String token = issue("tester");
        String late = submitXml(token, recording(type), null, "Exact Name-20261008-100000-46岁-女.xml");
        String early = submitXml(token, recording(type), null, "Exact Name-20261008-080000-46岁-女.xml");
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("QUEUED");
        worker.process(jobs.claimNext().orElseThrow());
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(late, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.claimNext()).isEmpty();
    }
    @Test void uploadDuringNativeAnalysisDoesNotInterruptEarlierExam() throws Exception {
        String token = issue("tester");
        String early = submitXml(token, recording(AnalysisType.REST), null);
        var later = new ArrayList<String>();
        analyzer.delegate = (type, xml, directory) -> {
            later.add(submitXml(token, recording(type), null, RECORDING_XML.replace("115403", "125403")));
            return List.of(Files.writeString(xml.resolveSibling("result_bsp"), "result"),
                    Files.writeString(xml.resolveSibling("result.pdf"), "pdf"), Files.writeString(xml.resolveSibling("result.xlsx"), "excel"));
        };
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.artifacts(early)).hasSize(4);
        analyzer.delegate = null;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(later.getFirst(), "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
    }
    @Test void uploadDuringCosStorageDoesNotRemoveEarlierReports() throws Exception {
        String token = issue("tester");
        String early = submitXml(token, recording(AnalysisType.REST), null);
        var later = new ArrayList<String>();
        storage.afterUpload = key -> {
            storage.afterUpload = null;
            try { later.add(submitXml(token, recording(AnalysisType.REST), null, RECORDING_XML.replace("115403", "125403"))); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(later).hasSize(1);
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.artifacts(early)).hasSize(5);
        assertThat(storage.files).hasSize(6);
    }
    @Test void failedReplacementUploadLeavesRetainedRecordingAndArtifactsIntact() throws Exception {
        String token = issue("tester");
        String early = submitXml(token, "<r/>", null, "Exact Name-20261008-080000-46岁-女.xml");
        worker.process(jobs.claimNext().orElseThrow());
        var artifacts = jobs.artifacts(early);
        storage.invalidOutputUrlAfter = 0;
        assertThat(submitXmlStatus(token, "<r/>", null, null, "Exact Name-20261008-100000-46岁-女.xml"))
                .isEqualTo(500);
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.artifacts(early)).containsExactlyElementsOf(artifacts);
        assertThat(storage.files).hasSize(5);
        assertThat(jobs.pendingCleanup()).isEmpty();
    }
    @Test void partialOutputCleanupIsDurableWithoutDeletingAnyInput() throws Exception {
        String id = submitXml(issue("tester"), "<r/>", null);
        storage.failAfter = 2;
        storage.failDelete = true;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.pendingCleanup()).hasSize(2);
        assertThat(jobs.artifacts(id)).hasSize(1);
        storage.failDelete = false;
        cleanup.run();
        assertThat(jobs.pendingCleanup()).isEmpty();
        assertThat(storage.files).hasSize(1).containsKey(jobs.artifacts(id).getFirst().objectKey());
    }
    @Test void identicalXmlUploadsReuseQueuedJob() throws Exception {
        String token = issue("tester");
        String first = submitXml(token, "<r/>", null);
        String second = submitXml(token, "<r/>", null);
        assertThat(second).isEqualTo(first);
        assertThat(jobs.find(first, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("QUEUED");
        assertThat(jobs.artifacts(first)).hasSize(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_job", Integer.class)).isEqualTo(1);
        assertThat(storage.files).hasSize(1);
        assertThat(jobs.claimNext().orElseThrow().id()).isEqualTo(second);
    }
    @Test void identicalUploadsReuseRunningRetryingAndSuccessfulJob() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, recording(AnalysisType.REST), null);
        String examId = jobs.find(id, "tester", ORG_ID, false).orElseThrow().examId();
        submitPdf(token, RECORDING_PDF, null);
        var running = jobs.claimNext().orElseThrow();
        assertThat(submitXml(token, recording(AnalysisType.REST), null)).isEqualTo(id);
        assertThat(jobs.isRunning(id)).isTrue();
        assertThat(properties.workDirectory().resolve(id).resolve("upload.zip")).exists();
        analyzer.reportFailure = true;
        worker.process(running);
        var waiting = jobs.find(id, "tester", ORG_ID, false).orElseThrow();
        assertThat(submitXml(token, recording(AnalysisType.REST), null)).isEqualTo(id);
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow()).isEqualTo(waiting);
        analyzer.reportFailure = false;
        retryDue(id);
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(examId)).isEqualTo("Rest");
        var artifactIds = jobs.artifacts(id).stream().map(JobRepository.Artifact::id).toList();
        var cloudKeys = new java.util.HashSet<>(storage.files.keySet());
        db.update("DELETE FROM exam_queue WHERE exam_id = ?", examId);
        assertThat(submitXml(token, recording(AnalysisType.REST), null)).isEqualTo(id);
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.artifacts(id)).extracting(JobRepository.Artifact::id).containsExactlyElementsOf(artifactIds);
        assertThat(storage.files.keySet()).isEqualTo(cloudKeys);
        assertThat(queueType(examId)).isNull(); // Re-uploading a completed recording is not a new completion.
        assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_job", Integer.class)).isEqualTo(1);
    }
    @Test void changedXmlWithSameFilenameCreatesAnotherExamAndPreservesEarlierInput() throws Exception {
        String token = issue("tester");
        String first = submitXml(token, "<r><data>first</data></r>", null);
        String second = submitXml(token, "<r><data>corrected</data></r>", null);
        assertThat(second).isNotEqualTo(first);
        assertThat(jobs.find(first, "tester", ORG_ID, false).orElseThrow().examId())
                .isNotEqualTo(jobs.find(second, "tester", ORG_ID, false).orElseThrow().examId());
        assertThat(db.queryForList("SELECT status FROM analysis_job", String.class)).containsOnly("QUEUED");
        assertThat(jobs.artifacts(first)).hasSize(1);
        assertThat(storage.files).hasSize(2);
        assertThat(submitXmlStatus(token, "<r><data>third</data></r>", jobs.find(first, "tester", ORG_ID, false).orElseThrow().examId()))
                .isEqualTo(400);
    }
    @Test void duplicateRecordingNeverReturnsAnotherUploadersJob() throws Exception {
        String first = submitXml(issue("tester"), "<r/>", null);
        String second = submitXml(issue("other"), "<r/>", null);
        assertThat(second).isNotEqualTo(first);
        assertThat(jobs.find(second, "other", ORG_ID, false).orElseThrow().username()).isEqualTo("other");
        assertThat(jobs.find(first, "other", ORG_ID, false)).isEmpty();
    }
    @Test void duplicateUploadStillValidatesExplicitExamAndType() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, "<r/>", null);
        String other = submitXml(token, "<r/>", null, "Another Patient-20260930-115403-51岁-女.xml");
        String otherExam = jobs.find(other, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(submitXmlStatus(token, "<r/>", otherExam)).isEqualTo(400);
        assertThat(submitXmlStatus(token, "<r/>", java.util.UUID.randomUUID().toString())).isEqualTo(404);
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("QUEUED");
    }
    @Test void failedJobGetsExactlyThreeAutomaticRetriesThenCanBeRetriedManually() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, "<r/>", null);
        Instant created = jobs.find(id, "tester", ORG_ID, false).orElseThrow().createdAt();
        analyzer.fail = true;
        for (int attempt = 1; attempt <= JobRepository.MAX_ATTEMPTS; attempt++) {
            if (attempt > 1) retryDue(id);
            var running = jobs.claimNext().orElseThrow();
            assertThat(running.attemptCount()).isEqualTo(attempt);
            worker.process(running);
            var failed = jobs.find(id, "tester", ORG_ID, false).orElseThrow();
            assertThat(failed.createdAt()).isEqualTo(created);
            assertThat(failed.status()).isEqualTo(attempt < JobRepository.MAX_ATTEMPTS ? "RETRY" : "FAILED");
            assertThat(jobs.claimNext()).isEmpty(); // Automatic retries honor the delay.
            if (attempt < JobRepository.MAX_ATTEMPTS) {
                assertThat(failed.retryAt()).isAfter(Instant.now().plusSeconds(20));
                assertThat(failed.finishedAt()).isNull();
            } else {
                assertThat(failed.retryAt()).isNull();
                assertThat(failed.finishedAt()).isNotNull();
            }
            assertThat(properties.workDirectory().resolve(id).resolve("upload.zip")).exists();
            try (var logs = Files.list(properties.workDirectory().resolve(id).resolve("attempts"))) {
                assertThat(logs.filter(p -> p.getFileName().toString().startsWith("failure-")).count()).isEqualTo(attempt);
            }
        }
        assertThat(jobs.pending()).isZero();
        http.perform(post("/api/jobs/" + id + "/retry")).andExpect(status().isUnauthorized());
        http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + issue("other")))
                .andExpect(status().isNotFound());
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Organization");
        http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + issue("tester", OTHER_ORG_ID)))
                .andExpect(status().isNotFound());
        String body = http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted()).andExpect(header().string("Location", "/api/jobs/" + id))
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.read(body, "$.job.status").toString()).isEqualTo("QUEUED");
        var reset = jobs.find(id, "tester", ORG_ID, false).orElseThrow();
        assertThat(reset.attemptCount()).isZero();
        assertThat(reset.analysisDurationMs()).isNull();
        assertThat(reset.errorMessage()).isNull();
        var running = jobs.claimNext().orElseThrow();
        http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().attemptCount()).isEqualTo(1);
        analyzer.fail = false;
        worker.process(running);
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict());
    }
    @Test void duplicateUploadRestoresMissingArchiveAndRetriesFailedJobWithSameId() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, "<r/>", null);
        analyzer.fail = true;
        db.update("UPDATE analysis_job SET attempt_count = 3 WHERE id = ?", id);
        worker.process(jobs.claimNext().orElseThrow());
        Files.delete(properties.workDirectory().resolve(id).resolve("upload.zip"));
        http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(
                        "Saved ZIP is unavailable. Upload the original ZIP again to retry."));
        assertThat(submitXml(token, "<r/>", null)).isEqualTo(id);
        assertThat(properties.workDirectory().resolve(id).resolve("upload.zip")).exists();
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().attemptCount()).isZero();
        analyzer.fail = false;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_job", Integer.class)).isEqualTo(1);
    }
    @Test void restartPreservesAttemptBudgetAndLaterUploadDoesNotPreventManualRetry() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, "<r/>", null);
        db.update("UPDATE analysis_job SET attempt_count = 2 WHERE id = ?", id);
        jobs.claimNext().orElseThrow();
        jobs.interruptedJobs();
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().attemptCount()).isEqualTo(3);
        retryDue(id);
        jobs.claimNext().orElseThrow();
        jobs.interruptedJobs();
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("FAILED");
        submitXml(token, "<r/>", null, RECORDING_XML.replace("115403", "125403"));
        http.perform(post("/api/jobs/" + id + "/retry").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted());
    }
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"REST", "STRESS"})
    void reanalysisReusesExamAndAutomaticallyDeliversNewResults(AnalysisType type) throws Exception {
        String token = issue("tester");
        String id = submitXml(token, recording(type), null);
        submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        var originalJob = jobs.find(id, "tester", ORG_ID, false).orElseThrow();
        String exam = originalJob.examId();
        var inputs = jobs.artifacts(id).stream().filter(a -> a.kind().equals("INPUT")).toList();
        var oldOutputs = jobs.artifacts(id).stream().filter(a -> a.kind().equals("OUTPUT")).toList();
        assertThat(delivery.deliverDue()).isEqualTo(1);
        var previous = deliveryRow(exam);
        // A new notification must remain distinct even after a clock adjustment.
        db.update("UPDATE exam_delivery SET queued_at = ? WHERE exam_id = ?",
                java.sql.Timestamp.from(Instant.now().plusSeconds(60)), exam);
        String path = "/api/jobs/" + id + "/reanalyze";
        http.perform(post(path)).andExpect(status().isUnauthorized());
        http.perform(post(path).header("Authorization", "Bearer " + issue("other"))).andExpect(status().isNotFound());
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Clinic");
        http.perform(post(path).header("Authorization", "Bearer " + issue("tester", OTHER_ORG_ID)))
                .andExpect(status().isNotFound());
        http.perform(post(path).header("Authorization", "Bearer " + token)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.id").value(id)).andExpect(jsonPath("$.job.examId").value(exam))
                .andExpect(jsonPath("$.job.status").value("QUEUED")).andExpect(jsonPath("$.job.attemptCount").value(0))
                .andExpect(jsonPath("$.savedZipAvailable").value(true));
        http.perform(post(path).header("Authorization", "Bearer " + token)).andExpect(status().isAccepted());
        assertThat(db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", java.sql.Timestamp.class, exam)).isNull();
        assertThat(queueType(exam)).isNull();
        assertThat(delivery.deliverDue()).isZero();
        var running = jobs.claimNext().orElseThrow();
        http.perform(post(path).header("Authorization", "Bearer " + token)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.attemptCount").value(1));
        worker.process(running);
        var current = jobs.find(id, "tester", ORG_ID, false).orElseThrow();
        assertThat(current.status()).isEqualTo("SUCCEEDED");
        assertThat(current.createdAt()).isEqualTo(originalJob.createdAt());
        assertThat(jobs.artifacts(id).stream().filter(a -> a.kind().equals("INPUT"))).containsExactlyElementsOf(inputs);
        assertThat(jobs.artifacts(id).stream().filter(a -> a.kind().equals("OUTPUT")))
                .hasSize(oldOutputs.size()).noneMatch(oldOutputs::contains);
        for (var old : oldOutputs) assertThat(storage.files).doesNotContainKey(old.objectKey());
        assertThat(queueType(exam)).isEqualTo(type == AnalysisType.REST ? "Rest" : "Stress");
        assertThat(queueTime(exam)).isAfter((java.sql.Timestamp) deliveryRow(exam).get("queued_at"));
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(deliveryRow(exam).get("id")).isNotEqualTo(previous.get("id"));
        assertThat(receiver.requests).hasSize(2);
        var sent = JsonPath.<List<Map<String, Object>>>read(receiver.requests.getLast().body(), "$.artifacts");
        assertThat(sent).hasSize(inputs.size() + oldOutputs.size());
        assertThat(sent).extracting(a -> a.get("id")).containsAll(inputs.stream().map(JobRepository.Artifact::id).toList());
        assertThat(sent).extracting(a -> a.get("id")).doesNotContainAnyElementsOf(oldOutputs.stream().map(JobRepository.Artifact::id).toList());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_job", Integer.class)).isEqualTo(1);
        assertThat(delivery.deliverDue()).isZero();
    }

    @Test void reanalysisRestoresOnlyTheExactOriginalPackageWhenSavedZipIsMissing() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, recording(AnalysisType.REST), null);
        byte[] archive = Files.readAllBytes(properties.workDirectory().resolve(id).resolve("upload.zip"));
        worker.process(jobs.claimNext().orElseThrow());
        forgetSavedZip(id);
        String path = "/api/jobs/" + id + "/reanalyze";
        http.perform(get("/api/jobs/" + id).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.savedZipAvailable").value(false));
        String otherId = submitXml(token, "<different/>", null);
        byte[] different = Files.readAllBytes(properties.workDirectory().resolve(otherId).resolve("upload.zip"));
        http.perform(multipart(path).file(new MockMultipartFile("file", "wrong.zip", "application/zip", different))
                .header("Authorization", "Bearer " + token)).andExpect(status().isConflict());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(properties.workDirectory().resolve(id).resolve("upload.zip")).doesNotExist();
        http.perform(multipart(path).file(new MockMultipartFile("file", "original.zip", "application/zip", archive))
                .header("Authorization", "Bearer " + token)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.id").value(id)).andExpect(jsonPath("$.savedZipAvailable").value(true));
        assertThat(Files.readAllBytes(properties.workDirectory().resolve(id).resolve("upload.zip"))).isEqualTo(archive);
    }

    @Test void reanalysisRebuildsPackageFromStoredXmlWhenSavedZipIsMissing() throws Exception {
        String token = issue("tester");
        String exam = finishedExam(token);
        String id = db.queryForObject("SELECT id FROM analysis_job WHERE exam_id = ?", String.class, exam);
        Path saved = properties.workDirectory().resolve(id).resolve("upload.zip");
        forgetSavedZip(id);
        var oldOutputs = jobs.artifacts(id).stream().filter(a -> a.kind().equals("OUTPUT")).toList();
        http.perform(post("/api/jobs/" + id + "/reanalyze").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.job.status").value("QUEUED"))
                .andExpect(jsonPath("$.savedZipAvailable").value(true));
        try (var zip = new java.util.zip.ZipFile(saved.toFile(), StandardCharsets.UTF_8)) {
            assertThat(zip.stream().map(ZipEntry::getName).toList()).containsExactly(RECORDING_XML);
            assertThat(new String(zip.getInputStream(zip.getEntry(RECORDING_XML)).readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo(recording(AnalysisType.REST));
        }
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        var newOutputs = jobs.artifacts(id).stream().filter(a -> a.kind().equals("OUTPUT")).toList();
        assertThat(newOutputs).isNotEmpty().doesNotContainAnyElementsOf(oldOutputs);
        assertThat(queueType(exam)).isEqualTo("Rest");
    }

    @Test void reanalysisFromStoredXmlRejectsRecordingsWithExternalWaveforms() throws Exception {
        String token = issue("tester");
        byte[] original;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry(RECORDING_XML));
            archive.write("<r><external_reference>wave.ful</external_reference></r>".getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.putNextEntry(new ZipEntry("wave.ful"));
            archive.write("waveform".getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            original = bytes.toByteArray();
        }
        String result = http.perform(multipart("/api/jobs")
                .file(new MockMultipartFile("file", "original.zip", "application/zip", original))
                .header("Authorization", "Bearer " + token)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(result, "$.job.id");
        worker.process(jobs.claimNext().orElseThrow());
        forgetSavedZip(id);
        http.perform(post("/api/jobs/" + id + "/reanalyze").header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(
                        "This recording references waveform files that are not stored on the server, so it cannot be reanalyzed from its XML alone."));
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(properties.workDirectory().resolve(id).resolve("upload.zip")).doesNotExist();
    }

    @Test void failedReanalysisWithdrawsOldNotificationAndWaitsForSuccessfulResultsAndSourcePdf() throws Exception {
        String token = issue("tester");
        String exam = finishedExam(token);
        String id = db.queryForObject("SELECT id FROM analysis_job WHERE exam_id = ?", String.class, exam);
        var oldOutputs = jobs.artifacts(id).stream().filter(a -> a.kind().equals("OUTPUT")).toList();
        http.perform(post("/api/jobs/" + id + "/reanalyze").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted());
        assertThat(queueType(exam)).isNull();
        analyzer.fail = true;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(delivery.deliverDue()).isZero();
        assertThat(jobs.artifacts(id)).containsAll(oldOutputs);
        analyzer.fail = false;
        retryDue(id);
        // A pending replacement PDF must still prevent delivery after analysis succeeds.
        storage.failAfter = 0;
        submitPdfVersion(token, RECORDING_PDF, null, "replacement");
        storage.failAfter = Integer.MAX_VALUE;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(queueType(exam)).isNull();
        assertThat(delivery.deliverDue()).isZero();
        db.update("UPDATE uploaded_pdf SET retry_at = NULL WHERE exam_id = ?", exam);
        pdfs.processReady();
        assertThat(queueType(exam)).isEqualTo("Rest");
        assertThat(delivery.deliverDue()).isEqualTo(1);
    }

    @Test void cosOutageKeepsTheLocalZipUntilTheSweepArchivesIt() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, recording(AnalysisType.REST), null);
        byte[] original = Files.readAllBytes(properties.workDirectory().resolve(id).resolve("upload.zip"));
        storage.failPackages = true;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        // Never the only copy: the ZIP stays local while COS archiving fails.
        assertThat(jobs.packageKey(id)).isEmpty();
        assertThat(Files.readAllBytes(properties.workDirectory().resolve(id).resolve("upload.zip"))).isEqualTo(original);
        localCleanup.sweep();
        assertThat(properties.workDirectory().resolve(id).resolve("upload.zip")).exists();
        storage.failPackages = false;
        localCleanup.sweep();
        assertThat(storage.packages.get(jobs.packageKey(id).orElseThrow())).isEqualTo(original);
        assertThat(properties.workDirectory().resolve(id)).doesNotExist();
        http.perform(get("/api/jobs/" + id).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.savedZipAvailable").value(true));
    }

    @Test void sweepArchivesOldZipsAndRemovesOnlyFinishedOrStaleFolders() throws Exception {
        String token = issue("tester");
        // A recording finished before ZIP archiving existed: local ZIP, no COS copy.
        String legacy = submitXml(token, recording(AnalysisType.REST), null);
        byte[] legacyZip = Files.readAllBytes(properties.workDirectory().resolve(legacy).resolve("upload.zip"));
        worker.process(jobs.claimNext().orElseThrow());
        forgetSavedZip(legacy);
        Files.createDirectories(properties.workDirectory().resolve(legacy));
        Files.write(properties.workDirectory().resolve(legacy).resolve("upload.zip"), legacyZip);
        // Failed recordings: one recent, one past the 30-day retention.
        analyzer.fail = true;
        String recentFailure = submitXml(token, "<recent-failure/>", null);
        String oldFailure = submitXml(token, "<old-failure/>", null);
        db.update("UPDATE analysis_job SET status = 'FAILED', finished_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(java.time.Duration.ofDays(1))), recentFailure);
        db.update("UPDATE analysis_job SET status = 'FAILED', finished_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(java.time.Duration.ofDays(31))), oldFailure);
        byte[] oldFailureZip = Files.readAllBytes(properties.workDirectory().resolve(oldFailure).resolve("upload.zip"));
        analyzer.fail = false;
        String queued = submitXml(token, "<queued/>", null);
        // Leftovers of interrupted requests, plus folders the sweep must never touch.
        Path staleOrphan = Files.createDirectories(properties.workDirectory().resolve(java.util.UUID.randomUUID().toString()));
        Path freshOrphan = Files.createDirectories(properties.workDirectory().resolve(java.util.UUID.randomUUID().toString()));
        Path staleReanalysis = Files.createDirectories(properties.workDirectory().resolve("reanalysis-stale"));
        Path pendingPdfs = Files.createDirectories(properties.workDirectory().resolve("pending-pdfs"));
        age(staleOrphan, java.time.Duration.ofDays(2));
        age(staleReanalysis, java.time.Duration.ofDays(2));

        localCleanup.sweep();

        assertThat(storage.packages.get(jobs.packageKey(legacy).orElseThrow())).isEqualTo(legacyZip);
        assertThat(properties.workDirectory().resolve(legacy)).doesNotExist();
        assertThat(properties.workDirectory().resolve(recentFailure).resolve("upload.zip")).exists();
        assertThat(jobs.packageKey(recentFailure)).isEmpty();
        assertThat(storage.packages.get(jobs.packageKey(oldFailure).orElseThrow())).isEqualTo(oldFailureZip);
        assertThat(properties.workDirectory().resolve(oldFailure)).doesNotExist();
        assertThat(properties.workDirectory().resolve(queued).resolve("upload.zip")).exists();
        assertThat(staleOrphan).doesNotExist();
        assertThat(staleReanalysis).doesNotExist();
        assertThat(freshOrphan).exists();
        assertThat(pendingPdfs).exists();
        Files.delete(freshOrphan);

        // Retry of the cleaned-up failure downloads its archived ZIP.
        http.perform(post("/api/jobs/" + oldFailure + "/retry").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted());
        db.update("UPDATE analysis_job SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(java.time.Duration.ofDays(400))), oldFailure);
        var claimed = jobs.claimNext().orElseThrow();
        assertThat(claimed.id()).isEqualTo(oldFailure);
        worker.process(claimed);
        assertThat(jobs.find(oldFailure, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(properties.workDirectory().resolve(oldFailure)).doesNotExist();
    }

    @Test void reanalysisRetainsAndReusesExternalWaveforms() throws Exception {
        String token = issue("tester");
        byte[] original;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry("nested/" + RECORDING_XML));
            archive.write("<r><external_reference>wave.ful</external_reference></r>".getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.putNextEntry(new ZipEntry("nested/wave.ful"));
            archive.write("original waveform".getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            original = bytes.toByteArray();
        }
        String result = http.perform(multipart("/api/jobs")
                .file(new MockMultipartFile("file", "original.zip", "application/zip", original))
                .header("Authorization", "Bearer " + token)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(result, "$.job.id");
        worker.process(jobs.claimNext().orElseThrow());
        // The original ZIP, waveform included, is archived in COS and the local folder is gone.
        assertThat(properties.workDirectory().resolve(id)).doesNotExist();
        assertThat(storage.packages.get(jobs.packageKey(id).orElseThrow())).isEqualTo(original);
        http.perform(post("/api/jobs/" + id + "/reanalyze").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted());
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(properties.workDirectory().resolve(id)).doesNotExist();
        assertThat(storage.packages.get(jobs.packageKey(id).orElseThrow())).isEqualTo(original);
    }

    @Test void earlierDeliveryAcknowledgementCannotConsumeReanalysisNotification() throws Exception {
        String token = issue("tester");
        String exam = finishedExam(token);
        String id = db.queryForObject("SELECT id FROM analysis_job WHERE exam_id = ?", String.class, exam);
        var earlier = deliveries.claim(exam, Instant.now()).orElseThrow();
        http.perform(post("/api/jobs/" + id + "/reanalyze").header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted());
        worker.process(jobs.claimNext().orElseThrow());
        var notification = queueTime(exam);
        assertThat(notification.toInstant()).isAfter(earlier.queuedAt());
        deliveries.delivered(earlier.deliveryId(), 200, Instant.now());
        assertThat(queueTime(exam)).isEqualTo(notification);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(deliveryRow(exam).get("id")).isNotEqualTo(earlier.deliveryId());
        assertThat(queueType(exam)).isNull();
    }

    private void retryDue(String id) {
        db.update("UPDATE analysis_job SET retry_at = ? WHERE id = ?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), id);
    }
    // A source-PDF store holds the exam lock and then needs the job row for its foreign-key checks. Job updates
    // used to lock the job row before the exam, so the two deadlocked on MySQL.
    @Test void jobUpdatesLockTheExamBeforeTheJobRow() throws Exception {
        String token = issue("tester");
        String id = submit(token, AnalysisType.REST, "AUTO");
        var running = jobs.claimNext().orElseThrow();
        var updater = Executors.newSingleThreadExecutor();
        try {
            var failing = new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                db.queryForObject("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, running.examId());
                var update = updater.submit(() -> jobs.fail(id, "Analyzer stopped."));
                try { Thread.sleep(300); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                db.queryForObject("SELECT id FROM analysis_job WHERE id = ? FOR UPDATE", String.class, id);
                assertThat(update).isNotDone();
                return update;
            });
            failing.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            updater.shutdownNow();
        }
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
    }
    @Test void failedLaterAnalysisLeavesEarlierExamSuccessful() throws Exception {
        String token = issue("tester");
        String early = submitXml(token, "<r/>", null);
        worker.process(jobs.claimNext().orElseThrow());
        var artifacts = jobs.artifacts(early);
        String late = submitXml(token, "<r/>", null, RECORDING_XML.replace("115403", "125403"));
        analyzer.fail = true;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(early, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.find(late, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(jobs.artifacts(early)).containsExactlyElementsOf(artifacts);
    }
    @Test void matchingDemographicsNeverConsolidateExistingExams() throws Exception {
        String token = issue("tester");
        var ids = new ArrayList<String>();
        for (String time : List.of("080000", "090000", "100000")) {
            ids.add(submitXml(token, "<r/>", null, "Exact Name-20261008-" + time + "-46岁-女.xml"));
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isEqualTo(3);
        assertThat(db.queryForList("SELECT exam_id FROM analysis_job", String.class)).doesNotHaveDuplicates();
        assertThat(storage.files).hasSize(3);
    }
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void legacyTypeDetectionDoesNotReplaceAnotherExam(boolean legacyIsEarlier) throws Exception {
        String token = issue("tester");
        String legacy = submitXml(token, "<r/>", null, "Exact Name-20261008-" + (legacyIsEarlier ? "080000" : "100000") + "-46岁-女.xml");
        db.update("UPDATE analysis_job SET analysis_type = NULL WHERE id = ?", legacy);
        submitXml(token, "<r/>", null, "Exact Name-20261008-" + (legacyIsEarlier ? "100000" : "080000") + "-46岁-女.xml");
        worker.process(jobs.claimNext().orElseThrow());
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(db.queryForList("SELECT status FROM analysis_job", String.class)).containsOnly("SUCCEEDED");
        assertThat(storage.files).hasSize(10);
    }
    @Test void rejectsAnotherPatientsRecordingAndAnotherUsersExam() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, "<r><PATDATA><ID>P-123</ID></PATDATA></r>", null);
        String examId = jobs.find(id, "tester", ORG_ID, false).orElseThrow().examId();
        http.perform(get("/api/exams")).andExpect(status().isUnauthorized());
        String other = issue("other");
        http.perform(get("/api/exams").header("Authorization", "Bearer " + other))
                .andExpect(jsonPath("$.length()").value(0));
        assertThat(submitXmlStatus(other, "<r/>", examId)).isEqualTo(404);
        assertThat(submitXmlStatus(token, "<r><PATDATA><ID>P-999</ID></PATDATA></r>", examId,
                null, "Other Patient-20260930-115403-51岁-女.xml"))
                .isEqualTo(400);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_job WHERE exam_id = ?", Integer.class, examId))
                .isEqualTo(1);
    }
    @Test void tokenCannotAccessAnotherOrganizationWithSameUsername() throws Exception {
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Other Organization");
        String first = issue("tester");
        String second = issue("tester", OTHER_ORG_ID);
        String firstJob = submitXml(first, "<r/>", null);
        String firstExam = jobs.find(firstJob, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        String outputId = jobs.artifacts(firstJob).stream().filter(a -> a.kind().equals("OUTPUT"))
                .findFirst().orElseThrow().id();
        String inputId = jobs.artifacts(firstJob).stream().filter(a -> a.kind().equals("INPUT"))
                .findFirst().orElseThrow().id();
        String secondJob = submitXml(second, "<r/>", null);
        assertThat(db.queryForObject("SELECT org_id FROM exam WHERE id = "
                + "(SELECT exam_id FROM analysis_job WHERE id = ?)", String.class, secondJob))
                .isEqualTo(OTHER_ORG_ID);
        http.perform(get("/api/exams").header("Authorization", "Bearer " + second))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].orgId").value(OTHER_ORG_ID));
        http.perform(get("/api/jobs").header("Authorization", "Bearer " + second))
                .andExpect(jsonPath("$.length()").value(1));
        http.perform(get("/api/jobs/" + firstJob).header("Authorization", "Bearer " + second))
                .andExpect(status().isNotFound());
        http.perform(get("/api/jobs/" + firstJob + "/outputs/" + outputId + "/download")
                .header("Authorization", "Bearer " + second)).andExpect(status().isNotFound());
        http.perform(get("/api/jobs/" + firstJob + "/inputs/" + inputId + "/download")
                .header("Authorization", "Bearer " + second)).andExpect(status().isNotFound());
        assertThat(submitXmlStatus(second, "<r/>", firstExam)).isEqualTo(404);
        assertThat(submitXmlStatus(second, "<r/>", null, ORG_ID)).isEqualTo(403);
    }
    @Test void adminMustChooseOrganizationWhenCreatingExam() throws Exception {
        String admin = login();
        assertThat(submitXmlStatus(admin, "<r/>", null)).isEqualTo(400);
        assertThat(storage.files).isEmpty();
        assertThat(submitXmlStatus(admin, "<r/>", null, ORG_ID)).isEqualTo(202);
        assertThat(db.queryForObject("SELECT org_id FROM exam WHERE username = 'tester'", String.class))
                .isEqualTo(ORG_ID);
    }
    @Test void rejectsMalformedXmlBeforeCreatingAnExam() throws Exception {
        String token = issue("tester");
        assertThat(submitXmlStatus(token, "<r/>", null, null, "recording.xml")).isEqualTo(400);
        assertThat(submitXmlStatus(token, "<!DOCTYPE r [<!ENTITY x SYSTEM 'file:///private'>]><r>&x;</r>", ""))
                .isEqualTo(400);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM analysis_job", Integer.class)).isZero();
    }
    @Test void jobAndDownloadsAreRestrictedToOwner() throws Exception {
        String token = issue("tester");
        String id = submit(token, AnalysisType.REST, "AUTO");
        worker.process(jobs.claimNext().orElseThrow());
        String other = issue("other");
        http.perform(get("/api/jobs/" + id).header("Authorization", "Bearer " + other)).andExpect(status().isNotFound());
        http.perform(get("/api/jobs/" + id + "/outputs/" + jobs.artifacts(id).stream()
                        .filter(a -> a.kind().equals("OUTPUT")).findFirst().orElseThrow().id() + "/download")
                .header("Authorization", "Bearer " + other)).andExpect(status().isNotFound());
        http.perform(get("/api/jobs/" + id + "/inputs/" + jobs.artifacts(id).stream()
                        .filter(a -> a.kind().equals("INPUT")).findFirst().orElseThrow().id() + "/download")
                .header("Authorization", "Bearer " + other)).andExpect(status().isNotFound());
        http.perform(get("/api/jobs").header("Authorization", "Bearer " + other)).andExpect(jsonPath("$.length()").value(0));
    }
    @Test void rejectsTypeMismatchBeforeInvokingAnalyzer() throws Exception {
        String token = issue("tester");
        byte[] zip;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry(RECORDING_XML));
            archive.write(recording(AnalysisType.STRESS).getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            zip = bytes.toByteArray();
        }
        http.perform(multipart("/api/jobs").file(new MockMultipartFile("file", "recording.zip", "application/zip", zip))
                .param("type", "REST").header("Authorization", "Bearer " + token)).andExpect(status().isBadRequest());
        assertThat(analyzer.type).isNull();
        assertThat(storage.files).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isZero();
        assertThat(jobs.claimNext()).isEmpty();
    }
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void rollsBackCloudUploadsWhenAnyGeneratedFileUploadFails(int failAfter) throws Exception {
        storage.failAfter = failAfter;
        String id = submit(issue("tester"), AnalysisType.REST, "AUTO");
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().analysisDurationMs()).isNotNull();
        assertThat(jobs.artifacts(id)).extracting(JobRepository.Artifact::kind).containsExactly("INPUT");
        assertThat(storage.files).hasSize(1);
    }
    @Test void rollsBackArtifactRowsAndCloudFilesWhenPersistenceFails() throws Exception {
        // Let the first output row insert, then fail the second row's URL constraint.
        storage.invalidOutputUrlAfter = 2;
        String id = submit(issue("tester"), AnalysisType.REST, "AUTO");
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(jobs.artifacts(id)).extracting(JobRepository.Artifact::kind).containsExactly("INPUT");
        assertThat(storage.files).hasSize(1);
    }
    @Test void reportFailureDoesNotUploadOrPersistPartialOutputs() throws Exception {
        analyzer.reportFailure = true;
        String id = submit(issue("tester"), AnalysisType.REST, "AUTO");
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().errorMessage()).contains("Report generation failed");
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().analysisDurationMs()).isNotNull().isNotNegative();
        assertThat(jobs.artifacts(id)).extracting(JobRepository.Artifact::kind).containsExactly("INPUT");
        assertThat(storage.files).hasSize(1);
        assertThat(Path.of("target/test-jobs", id)).exists();
    }
    @Test void emptyReportStopsBeforeAnyOutputUploads() throws Exception {
        analyzer.emptyReport = true;
        String id = submit(issue("tester"), AnalysisType.REST, "AUTO");
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().errorMessage()).contains("empty output");
        assertThat(jobs.artifacts(id)).extracting(JobRepository.Artifact::kind).containsExactly("INPUT");
        assertThat(storage.files).hasSize(1);
    }
    @EnabledOnOs(OS.WINDOWS)
    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"STRESS", "REST"})
    void nativeBspAndReportPipelineUploadsAllFilesAndRecordsLocations(AnalysisType type) throws Exception {
        Path bin = Files.createDirectories(temp.resolve("native bundle"));
        Path executable = Files.writeString(bin.resolve("analyzer.exe"), "fixture");
        Path reportExecutable = Files.writeString(bin.resolve(type == AnalysisType.STRESS ? "HyperQReportCli.exe" : "HyperQReportRestCli.exe"), "fixture");
        AppProperties nativeConfig = new AppProperties(properties.bootstrap(), properties.tokenLifetime(), properties.workDirectory(),
                properties.processTimeout(), properties.maxExpandedBytes(), properties.maxZipEntries(), properties.maxPendingJobs(),
                false, executable, executable, properties.cos(), properties.delivery());
        List<String> stages = new ArrayList<>();
        var elapsedNanos = new java.util.concurrent.atomic.AtomicLong();
        analyzer.delegate = new NativeAnalyzer(nativeConfig, new ProcessRunner() {
            @Override public int run(List<String> command, Path working, Map<String, String> environment, Path log, java.time.Duration timeout) throws IOException {
                assertThat(storage.files).hasSize(1);
                assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_artifact WHERE kind = 'OUTPUT'", Integer.class)).isZero();
                String stem = RECORDING_XML.substring(0, RECORDING_XML.length() - 4);
                if (command.getFirst().equals(executable.toString())) {
                    stages.add("analysis");
                    elapsedNanos.addAndGet(2_000_000_000L);
                    Path input = Path.of(command.getLast()).getParent();
                    Files.writeString(input.resolve(stem + "_bsp"), "<result/>");
                    if (type == AnalysisType.REST) Files.writeString(input.resolve(stem + "_vis.xml"), "<visualization/>");
                } else {
                    stages.add("report");
                    elapsedNanos.addAndGet(3_000_000_000L);
                    assertThat(command.getFirst()).isEqualTo(reportExecutable.toString());
                    assertThat(Path.of(command.getLast())).exists().hasContent("<result/>");
                    String reportStem = stem + (type == AnalysisType.STRESS ? "-S" : "-R");
                    Files.writeString(working.resolve(reportStem + ".pdf"), "%PDF-1.7");
                    Files.writeString(working.resolve(reportStem + ".xlsx"), "workbook");
                }
                return 0;
            }
        });
        String token = issue("tester");
        String id = submit(token, type, "AUTO");
        elapsedNanos.addAndGet(11_000_000_000L); // Simulated queue wait is outside the measurement.
        storage.afterUpload = key -> elapsedNanos.addAndGet(7_000_000_000L);
        var timedWorker = new JobWorker(jobs, properties, new ZipExtractor(properties), new RecordingInspector(),
                analyzer, storage, cleanup, packages, localCleanup, elapsedNanos::get);
        timedWorker.process(jobs.claimNext().orElseThrow());
        assertThat(stages).containsExactly("analysis", "report");
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().analysisDurationMs()).isEqualTo(5_000L);
        http.perform(get("/api/jobs/" + id).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.job.analysisDurationMs").value(5_000));
        assertOutputArtifacts(id, type);
        // The ZIP is archived in COS and the whole local job folder is removed.
        assertThat(storage.packages).containsKey(jobs.packageKey(id).orElseThrow());
        assertThat(Path.of("target/test-jobs", id)).doesNotExist();
    }

    private void assertOutputArtifacts(String id, AnalysisType type) {
        String stem = RECORDING_XML.substring(0, RECORDING_XML.length() - 4);
        String reportStem = stem + (type == AnalysisType.STRESS ? "-S" : "-R");
        List<String> expected = new ArrayList<>(List.of(stem + "_bsp", reportStem + ".pdf", reportStem + ".xlsx"));
        if (type == AnalysisType.REST) expected.add(stem + "_vis.xml");
        var artifacts = jobs.artifacts(id).stream().filter(a -> a.kind().equals("OUTPUT")).toList();
        assertThat(artifacts).extracting(JobRepository.Artifact::fileName).containsExactlyInAnyOrderElementsOf(expected);
        String examId = jobs.find(id, "tester", ORG_ID, false).orElseThrow().examId();
        for (var artifact : artifacts) {
            assertThat(artifact.examId()).isEqualTo(examId);
            assertThat(artifact.objectKey()).startsWith("tests/" + ORG_ID + "/" + stem + "/" + id + "/");
            assertThat(storage.files).containsKey(artifact.objectKey());
            assertThat(artifact.objectUrl()).isEqualTo("https://test.cos.example/" + artifact.objectKey()).doesNotContain("signature=");
            assertThat(artifact.sizeBytes()).isEqualTo(storage.files.get(artifact.objectKey()).length);
        }
    }
    @Test void recordsAnalyzerFailureAndRecoversInterruptedJobs() throws Exception {
        analyzer.fail = true;
        String id = submit(issue("tester"), AnalysisType.REST, "AUTO");
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().errorMessage()).contains("license");
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().analysisDurationMs()).isNotNull().isNotNegative();
        String queued = submitXml(issue("tester"), recording(AnalysisType.REST), null, RECORDING_XML.replace("115403", "125403"));
        jobs.claimNext().orElseThrow();
        jobs.interruptedJobs();
        assertThat(jobs.find(queued, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(storage.files).hasSize(2);
        assertThat(jobs.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
    }
    private static String recording(AnalysisType type) {
        return type == AnalysisType.STRESS ? "<r><rectype>EXERCISE_ECG</rectype></r>"
                : "<r><effectiveTime><exerciseTime value=\"0 0\"/></effectiveTime></r>";
    }

    @Test void pdfFirstWaitsLocallyAndXmlLaterAttachesItToSameExam() throws Exception {
        String token = issue("tester");
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        var pdf = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow();
        assertThat(pdf.status()).isEqualTo("WAITING_XML");
        assertThat(pdf.analysisType()).isNull();
        assertThat(pdfPath(pdfId, RECORDING_PDF)).exists();
        assertThat(storage.files).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_artifact", Integer.class)).isZero();
        assertThat(jobs.exams("tester", ORG_ID, false).getFirst().type()).isNull();
        http.perform(get("/api/pdfs/" + pdfId + "/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict());

        String jobId = submitXml(token, recording(AnalysisType.STRESS), pdf.examId());
        pdf = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow();
        assertThat(pdf.status()).isEqualTo("STORED");
        assertThat(pdf.analysisType()).isEqualTo("STRESS");
        assertThat(pdf.jobId()).isEqualTo(jobId);
        assertThat(pdf.examId()).isEqualTo(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId());
        assertThat(jobs.exams("tester", ORG_ID, false)).hasSize(1);
        assertThat(pdfPath(pdfId, RECORDING_PDF)).doesNotExist();
        var artifact = jobs.artifacts(jobId).stream().filter(a -> a.id().equals(pdfId)).findFirst().orElseThrow();
        assertThat(artifact.kind()).isEqualTo("INPUT");
        assertThat(artifact.fileName()).isEqualTo(RECORDING_PDF);
        assertThat(artifact.objectKey()).startsWith("tests/" + ORG_ID + "/" + RECORDING_XML.substring(0, RECORDING_XML.length() - 4) + "/");
        assertThat(storage.files).containsKey(artifact.objectKey());
        http.perform(get("/api/pdfs/" + pdfId + "/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.url").value("https://test.cos.example/" + artifact.objectKey() + "?signature=test"));
    }

    @Test void xmlFirstStoresUppercasePdfAndKeepsGeneratedReportSeparate() throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null, RECORDING_XML.toUpperCase(java.util.Locale.ROOT));
        String pdfId = submitPdf(token, RECORDING_PDF.replace(".pdf", ".PDF"), null);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().analysisType()).isEqualTo("REST");
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.artifacts(jobId).stream().filter(a -> a.fileName().toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")))
                .extracting(JobRepository.Artifact::kind).containsExactlyInAnyOrder("INPUT", "OUTPUT");
        var xml = jobs.artifacts(jobId).stream().filter(a -> a.kind().equals("INPUT") && a.fileName().endsWith(".XML")).findFirst().orElseThrow();
        http.perform(get("/api/jobs/" + jobId + "/input/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.url").value("https://test.cos.example/" + xml.objectKey() + "?signature=test"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void genderBeforeAgePairsPdfAndXmlInEitherUploadOrder(boolean pdfFirst) throws Exception {
        String token = issue("tester");
        String stem = "冠脉狭窄合缺血案例一-20211103-155311-男-48岁";
        String pdfId = pdfFirst ? submitPdf(token, stem + ".PDF", null) : null;
        String examId = pdfFirst ? pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().examId() : null;
        String jobId = submitXml(token, recording(AnalysisType.REST), examId, stem + ".XML");
        examId = jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId();
        if (!pdfFirst) pdfId = submitPdf(token, stem + ".PDF", examId);
        var pdf = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow();
        assertThat(pdf.status()).isEqualTo("STORED");
        assertThat(pdf.jobId()).isEqualTo(jobId);
        assertThat(pdf.examId()).isEqualTo(examId);
        assertThat(jobs.exams("tester", ORG_ID, false)).hasSize(1);
        assertThat(jobs.exams("tester", ORG_ID, false).getFirst().recordingStem()).isEqualTo(stem);
        assertThat(submitXml(token, recording(AnalysisType.REST), null, stem + ".XML")).isEqualTo(jobId);
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(queueType(examId)).isEqualTo("Rest");
        assertThat(jobs.artifacts(jobId).stream().filter(a -> a.kind().equals("INPUT")))
                .extracting(JobRepository.Artifact::fileName).containsExactlyInAnyOrder(stem + ".XML", stem + ".PDF");
        assertThat(jobs.artifacts(jobId)).allSatisfy(artifact ->
                assertThat(artifact.objectKey()).startsWith("tests/" + ORG_ID + "/" + stem + "/"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void differentFieldOrdersRequireTheirOwnExactStemPdf(boolean newOrderPdfFirst) throws Exception {
        String token = issue("tester");
        String oldStem = "冠脉狭窄合缺血案例一-20211103-155311-48岁-男";
        String newStem = "冠脉狭窄合缺血案例一-20211103-155311-男-48岁";
        String pdfStem = newOrderPdfFirst ? newStem : oldStem;
        String xmlStem = newOrderPdfFirst ? oldStem : newStem;
        String pdfId = submitPdf(token, pdfStem + ".pdf", null);
        String pdfExam = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(submitXmlStatus(token, recording(AnalysisType.REST), pdfExam, null, xmlStem + ".xml")).isEqualTo(400);
        String first = submitXml(token, recording(AnalysisType.REST), null, xmlStem + ".xml");
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("WAITING_XML");
        String second = submitXml(token, recording(AnalysisType.REST), null, pdfStem + ".xml");
        assertThat(second).isNotEqualTo(first);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().jobId()).isEqualTo(second);
        assertThat(jobs.find(first, "tester", ORG_ID, false).orElseThrow().examId()).isNotEqualTo(pdfExam);
        assertThat(jobs.exams("tester", ORG_ID, false)).hasSize(2);
    }

    @Test void pdfNeedsExactStemAndOtherTimesHaveSeparateExams() throws Exception {
        String token = issue("tester");
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        String restId = submitXml(token, recording(AnalysisType.REST), null, RECORDING_XML.replace("115403", "114227"));
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("WAITING_XML");
        String stressId = submitXml(token, recording(AnalysisType.STRESS), null);
        var pdf = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow();
        assertThat(pdf.jobId()).isEqualTo(stressId).isNotEqualTo(restId);
        assertThat(jobs.exams("tester", ORG_ID, false)).hasSize(2);
        assertThat(jobs.find(restId, "tester", ORG_ID, false).orElseThrow().examId()).isNotEqualTo(pdf.examId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"郭四娇-20260930-115403-51岁-女.xml", "郭四姣-20261001-115403-51岁-女.xml",
            "郭四姣-20260930-115403-52岁-女.xml", "郭四姣-20260930-115403-51岁-男.xml"})
    void differentDemographicsDoNotAttachPdf(String xmlName) throws Exception {
        String token = issue("tester");
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        submitXml(token, recording(AnalysisType.REST), null, xmlName);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("WAITING_XML");
        assertThat(jobs.exams("tester", ORG_ID, false)).hasSize(2);
        String examId = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(submitXmlStatus(token, recording(AnalysisType.REST), examId, null, xmlName)).isEqualTo(400);
    }

    @Test void pdfGroupingCrossesUsersButDownloadsAndVisibilityStayWithUploaderAndOrganization() throws Exception {
        String pdfToken = issue("pdf-user");
        String xmlToken = issue("xml-user");
        String pdfId = submitPdf(pdfToken, RECORDING_PDF, null);
        String jobId = submitXml(xmlToken, recording(AnalysisType.STRESS), null);
        assertThat(jobs.exams("pdf-user", ORG_ID, false)).hasSize(1);
        http.perform(get("/api/pdfs/" + pdfId + "/download").header("Authorization", "Bearer " + pdfToken)).andExpect(status().isOk());
        http.perform(get("/api/pdfs/" + pdfId).header("Authorization", "Bearer " + xmlToken)).andExpect(status().isNotFound());
        http.perform(get("/api/pdfs").header("Authorization", "Bearer " + xmlToken)).andExpect(jsonPath("$.length()").value(0));
        http.perform(get("/api/jobs/" + jobId).header("Authorization", "Bearer " + xmlToken)).andExpect(jsonPath("$.inputs.length()").value(1));
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + xmlToken))
                .andExpect(jsonPath("$[0].recordings[0].inputs.length()").value(1));
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + pdfToken))
                .andExpect(jsonPath("$[0].recordings.length()").value(0));
        http.perform(get("/api/jobs/" + jobId + "/inputs/" + pdfId + "/download").header("Authorization", "Bearer " + xmlToken))
                .andExpect(status().isNotFound());
        http.perform(get("/api/jobs/" + jobId).header("Authorization", "Bearer " + pdfToken)).andExpect(status().isNotFound());
        db.update("INSERT INTO organization(id,name) VALUES (?,?)", OTHER_ORG_ID, "Second Organization");
        String otherOrg = issue("pdf-user", OTHER_ORG_ID);
        http.perform(get("/api/pdfs/" + pdfId + "/download").header("Authorization", "Bearer " + otherOrg)).andExpect(status().isNotFound());
        http.perform(get("/api/pdfs").header("Authorization", "Bearer " + otherOrg)).andExpect(jsonPath("$.length()").value(0));
        String otherPdf = submitPdf(otherOrg, RECORDING_PDF, null);
        assertThat(pdfRepository.find(otherPdf, "pdf-user", OTHER_ORG_ID, false).orElseThrow().status()).isEqualTo("WAITING_XML");
        http.perform(multipart("/api/pdfs").file(pdfFile(RECORDING_PDF)).param("orgId", OTHER_ORG_ID)
                .header("Authorization", "Bearer " + pdfToken)).andExpect(status().isForbidden());
    }

    @Test void rejectsInvalidPdfUploadsAndUnauthorizedRequests() throws Exception {
        http.perform(multipart("/api/pdfs").file(pdfFile(RECORDING_PDF))).andExpect(status().isUnauthorized());
        String token = issue("tester");
        for (var file : List.of(pdfFile("recording.pdf"), pdfFile("invalid:name.pdf"), pdfFile(RECORDING_XML),
                new MockMultipartFile("file", RECORDING_PDF, "application/pdf", new byte[0]),
                new MockMultipartFile("file", RECORDING_PDF, "application/pdf", "not a PDF".getBytes(StandardCharsets.UTF_8)))) {
            http.perform(multipart("/api/pdfs").file(file).header("Authorization", "Bearer " + token)).andExpect(status().isBadRequest());
        }
        var huge = new MockMultipartFile("file", RECORDING_PDF, "application/pdf", new byte[]{1}) {
            @Override public long getSize() { return 201L * 1024 * 1024; }
        };
        http.perform(multipart("/api/pdfs").file(huge).header("Authorization", "Bearer " + token)).andExpect(status().isContentTooLarge());
        http.perform(multipart("/api/pdfs").file(pdfFile(RECORDING_PDF)).header("Authorization", "Bearer " + login()))
                .andExpect(status().isBadRequest());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM uploaded_pdf", Integer.class)).isZero();
        assertThat(storage.files).isEmpty();
    }

    @Test void pdfIsPreservedWhenAnalysisOrReportsFail() throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        analyzer.reportFailure = true;
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(jobs.artifacts(jobId)).extracting(JobRepository.Artifact::kind).containsExactly("INPUT", "INPUT");
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(storage.files).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pdfStorageOrDatabaseFailureKeepsLocalFileForAutomaticRetry(boolean databaseFailure) throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        if (databaseFailure) storage.invalidOutputUrlAfter = 1;
        else storage.failAfter = 1;
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(pdfPath(pdfId, RECORDING_PDF)).exists();
        assertThat(jobs.artifacts(jobId)).hasSize(1);
        assertThat(storage.files).hasSize(1);
        storage.failAfter = Integer.MAX_VALUE;
        storage.invalidOutputUrlAfter = Integer.MAX_VALUE;
        db.update("UPDATE uploaded_pdf SET retry_at = NULL WHERE id = ?", pdfId);
        pdfs.processReady();
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(pdfPath(pdfId, RECORDING_PDF)).doesNotExist();
        assertThat(jobs.artifacts(jobId)).hasSize(2);
        assertThat(storage.files).hasSize(2);
    }

    @Test void pdfStorageRecoversFromRestartAndRemovesInterruptedCosObject() throws Exception {
        String token = issue("tester");
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        // Simulate a restart after XML registration and COS upload, before artifact persistence.
        storage.failAfter = 1;
        submitXml(token, recording(AnalysisType.STRESS), null);
        storage.failAfter = Integer.MAX_VALUE;
        var plan = pdfRepository.claim(pdfId).orElseThrow();
        storage.upload(plan.key(), pdfPath(pdfId, RECORDING_PDF));
        var restarted = new PdfService(pdfRepository, jobs, properties, storage, new ExamMetadataParser(),
                new ExamUploadAccess(jobs), cleanup);
        restarted.processReady();
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(storage.files).hasSize(2).doesNotContainKey(plan.key());
        assertThat(pdfPath(pdfId, RECORDING_PDF)).doesNotExist();
    }

    @Test void laterXmlNeverRemovesAnEarlierSourcePdf() throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        var artifacts = jobs.artifacts(jobId);
        String later = submitXml(token, recording(AnalysisType.REST), null, RECORDING_XML.replace("115403", "125403"));
        assertThat(jobs.artifacts(jobId)).containsExactlyElementsOf(artifacts);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(jobs.artifacts(later)).hasSize(1);
        assertThat(storage.files).hasSize(3);
    }

    @Test void distinctXmlWithSameStemGetsItsOwnPdfAndExplicitSelectionCanTargetEarlierExam() throws Exception {
        String token = issue("tester");
        String earlier = submit(token, AnalysisType.REST, "AUTO");
        String earlierExam = jobs.find(earlier, "tester", ORG_ID, false).orElseThrow().examId();
        String earlierPdf = submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        String latest = submitXml(token, recording(AnalysisType.REST).replace("</r>", "<changed/></r>"), null);
        String latestExam = jobs.find(latest, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(latestExam).isNotEqualTo(earlierExam);
        assertThat(queueType(latestExam)).isNull();
        String latestPdf = submitPdf(token, RECORDING_PDF, null);
        assertThat(pdfRepository.find(latestPdf, "tester", ORG_ID, false).orElseThrow().examId()).isEqualTo(latestExam);
        assertThat(pdfRepository.find(earlierPdf, "tester", ORG_ID, false).orElseThrow().jobId()).isEqualTo(earlier);
        String explicit = submitPdf(token, RECORDING_PDF, earlierExam);
        assertThat(pdfRepository.find(explicit, "tester", ORG_ID, false).orElseThrow().jobId()).isEqualTo(earlier);
        assertThat(queueType(latestExam)).isEqualTo("Rest");
        assertThat(queueType(earlierExam)).isEqualTo("Rest");
    }

    @Test void anotherSourcePdfRemovesIncompleteNotificationUntilStorageCompletes() throws Exception {
        String token = issue("tester");
        String job = submit(token, AnalysisType.REST, "AUTO");
        String exam = jobs.find(job, "tester", ORG_ID, false).orElseThrow().examId();
        submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(exam)).isEqualTo("Rest");
        storage.failAfter = storage.files.size();
        String pending = submitPdfVersion(token, RECORDING_PDF, null, "updated source PDF");
        assertThat(queueType(exam)).isNull();
        assertThat(jobs.findExam(exam, "tester", ORG_ID, false).orElseThrow().completedAt()).isNull();
        storage.failAfter = Integer.MAX_VALUE;
        db.update("UPDATE uploaded_pdf SET retry_at = NULL WHERE id = ?", pending);
        pdfs.processReady();
        assertThat(queueType(exam)).isEqualTo("Rest");
        assertThat(jobs.findExam(exam, "tester", ORG_ID, false).orElseThrow().completedAt()).isNotNull();
    }

    @Test void historicalDiscardedExamsDoNotAppearAsWaitingForXml() throws Exception {
        String token = issue("tester");
        String job = submit(token, AnalysisType.REST, "AUTO");
        db.update("UPDATE analysis_job SET status = 'DISCARDED' WHERE id = ?", job);
        http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.length()").value(0));
        http.perform(get("/api/exams").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.length()").value(0));
        http.perform(get("/api/jobs/" + job).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.job.status").value("DISCARDED"));
    }

    @Test void identicalXmlUploadKeepsStoredPdfAndItsExistingJob() throws Exception {
        String token = issue("tester");
        String oldId = submitXml(token, recording(AnalysisType.STRESS), null);
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        String replacement = submitXml(token, recording(AnalysisType.STRESS), null);
        assertThat(replacement).isEqualTo(oldId);
        assertThat(jobs.artifacts(oldId)).hasSize(2);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().jobId()).isEqualTo(replacement);
        assertThat(jobs.artifacts(replacement)).extracting(JobRepository.Artifact::id).contains(pdfId);
        assertThat(storage.files).hasSize(2);
    }

    @Test void identicalPdfReusesItsRecordWithoutUploadingOrRequeueing() throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.STRESS), null);
        worker.process(jobs.claimNext().orElseThrow());
        String oldPdf = submitPdf(token, RECORDING_PDF, null);
        String exam = jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId();
        var entered = db.queryForObject("SELECT entered_at FROM exam_queue WHERE exam_id = ?", java.sql.Timestamp.class, exam);
        String newPdf = submitPdf(token, RECORDING_PDF, null);
        assertThat(newPdf).isEqualTo(oldPdf);
        assertThat(pdfRepository.find(oldPdf, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(jobs.artifacts(jobId)).extracting(JobRepository.Artifact::id).contains(oldPdf, newPdf);
        assertThat(storage.files).hasSize(5);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM uploaded_pdf", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM uploaded_pdf_version", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT entered_at FROM exam_queue WHERE exam_id = ?", java.sql.Timestamp.class, exam)).isEqualTo(entered);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(submitPdf(token, RECORDING_PDF, null)).isEqualTo(oldPdf);
        assertThat(queueType(exam)).isNull();
    }

    @Test void changedPdfReplacesCurrentArtifactAndKeepsPrivateVersionHistory() throws Exception {
        String token = issue("tester");
        String job = submitXml(token, recording(AnalysisType.STRESS), null);
        worker.process(jobs.claimNext().orElseThrow());
        String id = submitPdf(token, RECORDING_PDF, null);
        String oldKey = jobs.artifacts(job).stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow().objectKey();
        assertThat(submitPdfVersion(token, RECORDING_PDF.replace(".pdf", ".PDF"), null, "new PDF bytes")).isEqualTo(id);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM uploaded_pdf", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM uploaded_pdf_version", Integer.class)).isEqualTo(1);
        assertThat(jobs.artifacts(job).stream().filter(a -> a.id().equals(id))).hasSize(1)
                .allMatch(a -> !a.objectKey().equals(oldKey));
        assertThat(storage.files).containsKey(oldKey).hasSize(6);
        http.perform(get("/api/pdfs/" + id + "/versions").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].current").value(true)).andExpect(jsonPath("$[1].current").value(false));
        http.perform(get("/api/pdfs/" + id + "/versions/" + id + "/download").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.url").value("https://test.cos.example/" + oldKey + "?signature=test"));
        String other = issue("other-uploader");
        http.perform(get("/api/pdfs/" + id + "/versions").header("Authorization", "Bearer " + other)).andExpect(status().isNotFound());
        http.perform(get("/api/pdfs/" + id + "/versions/" + id + "/download").header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(JsonPath.<List<String>>read(receiver.requests.getFirst().body(), "$.artifacts[?(@.role == 'SOURCE_PDF')].objectKey"))
                .hasSize(1).doesNotContain(oldKey);
    }

    @Test void replacementBeforeXmlRetainsAndStoresBothVersionsButPublishesOnlyCurrent() throws Exception {
        String token = issue("tester");
        String id = submitPdf(token, RECORDING_PDF, null);
        assertThat(submitPdfVersion(token, RECORDING_PDF, null, "newer before XML")).isEqualTo(id);
        String job = submitXml(token, recording(AnalysisType.REST), null);
        assertThat(pdfRepository.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(pdfRepository.versions(id)).hasSize(2).allMatch(v -> v.status().equals("STORED"));
        assertThat(jobs.artifacts(job).stream().filter(a -> a.fileName().endsWith(".pdf"))).hasSize(1);
        assertThat(storage.files).hasSize(3);
        assertThat(pdfPath(id, RECORDING_PDF)).doesNotExist();
    }

    @Test void pdfReplacementDuringUploadCannotPublishOrDeleteNewerVersion() throws Exception {
        String token = issue("tester");
        String job = submitXml(token, recording(AnalysisType.STRESS), null);
        storage.afterUpload = key -> {
            if (!key.contains("/source-pdfs/")) return;
            storage.afterUpload = null;
            try { submitPdfVersion(token, RECORDING_PDF, null, "replacement during upload"); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        String id = submitPdf(token, RECORDING_PDF, null);
        var pending = pdfRepository.find(id, "tester", ORG_ID, false).orElseThrow();
        assertThat(pending.status()).isEqualTo("WAITING_XML");
        assertThat(pdfPath(pending.stagingId(), RECORDING_PDF)).exists();
        assertThat(jobs.artifacts(job)).hasSize(1);
        pdfs.processReady();
        assertThat(pdfRepository.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(pdfRepository.versions(id)).hasSize(2).allMatch(v -> v.status().equals("STORED"));
        assertThat(jobs.artifacts(job)).hasSize(2);
        assertThat(storage.files).hasSize(3);
    }

    @Test void historicalPendingPdfRetriesWithoutBlockingCompletionAndRecoversInterruptedUpload() throws Exception {
        String token = issue("tester");
        String id = submitPdf(token, RECORDING_PDF, null);
        submitPdfVersion(token, RECORDING_PDF, null, "newer version");
        // XML and the current PDF store successfully; only the historical version fails.
        storage.failAfter = 2;
        String job = submitXml(token, recording(AnalysisType.STRESS), null);
        assertThat(pdfRepository.find(id, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(pdfRepository.versions(id)).anyMatch(v -> !v.current() && v.status().equals("RETRY"));
        storage.failAfter = Integer.MAX_VALUE;
        worker.process(jobs.claimNext().orElseThrow());
        String exam = jobs.find(job, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(queueType(exam)).isEqualTo("Stress");
        var entered = queueTime(exam);
        // Simulate interruption after the history object upload, before its database commit.
        db.update("UPDATE uploaded_pdf_version SET retry_at = NULL WHERE version_id = ?", id);
        var plan = pdfRepository.claimVersion(id).orElseThrow();
        storage.upload(plan.key(), pdfPath(id, RECORDING_PDF));
        var restarted = new PdfService(pdfRepository, jobs, properties, storage, new ExamMetadataParser(),
                new ExamUploadAccess(jobs), cleanup);
        restarted.processReady();
        assertThat(pdfRepository.versions(id)).hasSize(2).allMatch(v -> v.status().equals("STORED"));
        assertThat(storage.files).doesNotContainKey(plan.key()).hasSize(6);
        assertThat(jobs.artifacts(job)).hasSize(5);
        assertThat(queueTime(exam)).isEqualTo(entered);
        assertThat(pdfPath(id, RECORDING_PDF)).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void xmlArrivalDuringPdfStoragePreservesOriginalPdfLink(boolean sameStem) throws Exception {
        String token = issue("tester");
        String first = submitXml(token, recording(AnalysisType.REST), null);
        storage.afterUpload = key -> {
            if (!key.contains("/source-pdfs/")) return;
            storage.afterUpload = null;
            try { submitXml(token, recording(AnalysisType.STRESS), null, sameStem ? RECORDING_XML : RECORDING_XML.replace("115403", "125403")); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        var pdf = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow();
        assertThat(pdf.status()).isEqualTo("STORED");
        assertThat(pdf.jobId()).isEqualTo(first);
        assertThat(storage.files).hasSize(3);
    }

    @ParameterizedTest
    @EnumSource(value = AnalysisType.class, names = {"REST", "STRESS"})
    void finishedRecordingWaitsForOriginalPdfBeforeEnteringQueue(AnalysisType type) throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(type), null);
        String examId = jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(queueType(examId)).isNull();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.artifacts(jobId)).anyMatch(a -> a.kind().equals("OUTPUT") && a.fileName().endsWith(".pdf"));
        assertThat(queueType(examId)).isNull();
        submitPdf(token, RECORDING_PDF, null);
        assertThat(queueType(examId)).isEqualTo(type == AnalysisType.REST ? "Rest" : "Stress");
        assertThat(queueTime(examId).toInstant()).isBetween(Instant.now().minusSeconds(30), Instant.now().plusMillis(1));
    }

    @Test void pdfFirstQueuesOnlyAfterEveryGeneratedArtifactIsCommitted() throws Exception {
        String token = issue("tester");
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        String examId = pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(queueType(examId)).isNull();
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(queueType(examId)).isNull();
        storage.afterUpload = key -> {
            assertThat(queueType(examId)).isNull();
            assertThat(jobs.artifacts(jobId)).allMatch(a -> a.kind().equals("INPUT"));
        };
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(examId)).isEqualTo("Rest");
        assertThat(jobs.artifacts(jobId)).hasSize(6);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void laterStressQueuesSeparatelyAndDoesNotChangeEarlierRestNotification(boolean consumed) throws Exception {
        String token = issue("tester");
        String rest = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        String restExam = jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId();
        var firstTime = queueTime(restExam);
        if (consumed) db.update("DELETE FROM exam_queue WHERE exam_id = ?", restExam);
        String name = RECORDING_XML.replace("115403", "114227");
        String stress = submitXml(token, recording(AnalysisType.STRESS), null, name);
        String stressExam = jobs.find(stress, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(stressExam)).isNull();
        submitPdf(token, name.replace(".xml", ".pdf"), null);
        assertThat(queueType(stressExam)).isEqualTo("Stress");
        assertThat(queueType(restExam)).isEqualTo(consumed ? null : "Rest");
        if (!consumed) assertThat(queueTime(restExam)).isEqualTo(firstTime);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_queue", Integer.class)).isEqualTo(consumed ? 1 : 2);
    }

    @Test void stressAndRestEachWaitForTheirOwnArtifacts() throws Exception {
        String token = issue("tester");
        String stress = submitXml(token, recording(AnalysisType.STRESS), null);
        submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        String stressExam = jobs.find(stress, "tester", ORG_ID, false).orElseThrow().examId();
        String name = RECORDING_XML.replace("115403", "114227");
        String rest = submitXml(token, recording(AnalysisType.REST), null, name);
        submitPdf(token, name.replace(".xml", ".pdf"), null);
        String restExam = jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(queueType(stressExam)).isEqualTo("Stress");
        assertThat(queueType(restExam)).isNull();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(restExam)).isEqualTo("Rest");
        assertThat(queueType(stressExam)).isEqualTo("Stress");
    }

    @Test void completedExamQueuesWhileAnotherRecordingIsStillQueued() throws Exception {
        String token = issue("tester");
        String rest = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        String name = RECORDING_XML.replace("115403", "114227");
        String stress = submitXml(token, recording(AnalysisType.STRESS), null, name);
        submitPdf(token, name.replace(".xml", ".pdf"), null);
        String restExam = jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId();
        String stressExam = jobs.find(stress, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(restExam)).isEqualTo("Rest");
        assertThat(queueType(stressExam)).isNull();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(stressExam)).isEqualTo("Stress");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sourcePdfRetryBlocksQueueUntilCosAndArtifactPersistenceSucceed(boolean databaseFailure) throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        worker.process(jobs.claimNext().orElseThrow());
        String examId = jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId();
        if (databaseFailure) storage.invalidOutputUrlAfter = storage.files.size();
        else storage.failAfter = storage.files.size();
        String pdfId = submitPdf(token, RECORDING_PDF, null);
        assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(queueType(examId)).isNull();
        storage.invalidOutputUrlAfter = Integer.MAX_VALUE;
        storage.failAfter = Integer.MAX_VALUE;
        db.update("UPDATE uploaded_pdf SET retry_at = NULL WHERE id = ?", pdfId);
        pdfs.processReady();
        assertThat(queueType(examId)).isEqualTo("Rest");
    }

    @ParameterizedTest
    @ValueSource(strings = {"analysis", "reports", "empty", "cos", "database"})
    void failedGenerationOrStorageDoesNotQueueExam(String failure) throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        switch (failure) {
            case "analysis" -> analyzer.fail = true;
            case "reports" -> analyzer.reportFailure = true;
            case "empty" -> analyzer.emptyReport = true;
            case "cos" -> storage.failAfter = 2;
            case "database" -> storage.invalidOutputUrlAfter = 2;
            default -> throw new IllegalArgumentException(failure);
        }
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_queue", Integer.class)).isZero();
        assertThat(jobs.artifacts(jobId)).extracting(JobRepository.Artifact::kind).containsOnly("INPUT");
        assertThat(storage.files).hasSize(2); // Original XML and source PDF survive every kind of failure.
        analyzer.fail = false;
        analyzer.reportFailure = false;
        analyzer.emptyReport = false;
        storage.failAfter = Integer.MAX_VALUE;
        storage.invalidOutputUrlAfter = Integer.MAX_VALUE;
        retryDue(jobId);
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().attemptCount()).isEqualTo(2);
        assertThat(queueType(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId())).isEqualTo("Rest");
        assertThat(storage.files).hasSize(6);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM artifact_cleanup", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"_bsp", ".pdf", ".xlsx"})
    void incompleteGeneratedArtifactSetCannotQueueExam(String missingSuffix) throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        analyzer.delegate = (type, xml, directory) -> {
            var outputs = new ArrayList<Path>();
            for (String suffix : List.of("_bsp", ".pdf", ".xlsx")) {
                if (!suffix.equals(missingSuffix)) outputs.add(Files.writeString(xml.resolveSibling("result" + suffix), "result"));
            }
            return outputs;
        };
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId())).isNull();
    }

    @Test void unrelatedPendingPdfCannotBlockAnotherExam() throws Exception {
        String token = issue("tester");
        String rest = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        String name = RECORDING_XML.replace("115403", "114227");
        String pending = submitPdf(token, name.replace(".xml", ".pdf"), null);
        String restExam = jobs.find(rest, "tester", ORG_ID, false).orElseThrow().examId();
        String pendingExam = pdfRepository.find(pending, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(restExam)).isEqualTo("Rest");
        assertThat(queueType(pendingExam)).isNull();
        submitXml(token, recording(AnalysisType.STRESS), null, name);
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(pendingExam)).isEqualTo("Stress");
    }

    @Test void consumedQueueIsNotRepopulatedByPollingOrAnotherXml() throws Exception {
        String token = issue("tester");
        String id = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        String examId = jobs.find(id, "tester", ORG_ID, false).orElseThrow().examId();
        db.update("DELETE FROM exam_queue WHERE exam_id = ?", examId);
        pdfs.processReady(); worker.tick();
        String old = submitXml(token, recording(AnalysisType.REST), null, RECORDING_XML.replace("115403", "114227"));
        assertThat(jobs.find(old, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("QUEUED");
        assertThat(queueType(examId)).isNull();
        assertThat(jobs.exams("tester", ORG_ID, false).stream().filter(e -> e.id().equals(examId)).findFirst().orElseThrow().completedAt()).isNotNull();
    }

    @Test void laterSameTypeExamQueuesOnlyAfterItsOwnSourcePdf() throws Exception {
        String token = issue("tester");
        String old = submitXml(token, recording(AnalysisType.REST), null);
        String oldPdf = submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        String oldExam = jobs.find(old, "tester", ORG_ID, false).orElseThrow().examId();
        db.update("DELETE FROM exam_queue WHERE exam_id = ?", oldExam);
        String name = RECORDING_XML.replace("115403", "125403");
        String later = submitXml(token, recording(AnalysisType.REST), null, name);
        String laterExam = jobs.find(later, "tester", ORG_ID, false).orElseThrow().examId();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(pdfRepository.find(oldPdf, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("STORED");
        assertThat(queueType(laterExam)).isNull();
        submitPdf(token, name.replace(".xml", ".pdf"), null);
        assertThat(queueType(laterExam)).isEqualTo("Rest");
        assertThat(queueType(oldExam)).isNull();
    }

    @Test void queueInsertFailureRollsBackGeneratedArtifactsAndJobSuccess() throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        db.execute("ALTER TABLE exam_queue ADD CONSTRAINT test_queue_failure CHECK (type = 'Stress')");
        try {
            worker.process(jobs.claimNext().orElseThrow());
            assertThat(jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
            assertThat(jobs.artifacts(jobId)).hasSize(2).allMatch(a -> a.kind().equals("INPUT"));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_queue", Integer.class)).isZero();
            assertThat(storage.files).hasSize(2);
        } finally {
            db.execute("ALTER TABLE exam_queue DROP CONSTRAINT test_queue_failure");
        }
    }

    @Test void queueInsertFailureRollsBackSourcePdfAndRetriesWithoutLosingFile() throws Exception {
        String token = issue("tester");
        String jobId = submitXml(token, recording(AnalysisType.REST), null);
        worker.process(jobs.claimNext().orElseThrow());
        String examId = jobs.find(jobId, "tester", ORG_ID, false).orElseThrow().examId();
        db.execute("ALTER TABLE exam_queue ADD CONSTRAINT test_queue_failure CHECK (type = 'Stress')");
        String pdfId;
        try {
            pdfId = submitPdf(token, RECORDING_PDF, null);
            assertThat(pdfRepository.find(pdfId, "tester", ORG_ID, false).orElseThrow().status()).isEqualTo("RETRY");
            assertThat(jobs.artifacts(jobId)).hasSize(5);
            assertThat(pdfPath(pdfId, RECORDING_PDF)).exists();
            assertThat(queueType(examId)).isNull();
        } finally {
            db.execute("ALTER TABLE exam_queue DROP CONSTRAINT test_queue_failure");
        }
        db.update("UPDATE uploaded_pdf SET retry_at = NULL WHERE id = ?", pdfId);
        pdfs.processReady();
        assertThat(queueType(examId)).isEqualTo("Rest");
    }

    @Test void redeliveryPersistsRequestAndDeliversAgainWithIndependentHistory() throws Exception {
        String token = issue("tester");
        String admin = login();
        String exam = finishedExam(token);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        var original = deliveryRow(exam);
        String path = "/api/deliveries/" + original.get("id") + "/redeliver";
        http.perform(post(path)).andExpect(status().isUnauthorized());
        http.perform(post(path).header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        String request = http.perform(post(path).header("Authorization", "Bearer " + admin))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.examId").value(exam))
                .andExpect(jsonPath("$.previousDeliveryId").value(original.get("id")))
                .andExpect(jsonPath("$.requestedBy").value("tester"))
                .andReturn().getResponse().getContentAsString();
        String requestId = JsonPath.read(request, "$.id");
        var saved = db.queryForMap("SELECT * FROM exam_redelivery_request WHERE id = ?", requestId);
        assertThat(saved.get("requested_by")).isEqualTo("tester");
        assertThat(saved.get("queued_at")).isEqualTo(db.queryForObject(
                "SELECT entered_at FROM exam_queue WHERE exam_id = ?", java.sql.Timestamp.class, exam));
        assertThat(deliveryRow(exam)).isEqualTo(original);
        assertThat(receiver.requests).hasSize(1); // The HTTP action only queues; the worker sends later.
        http.perform(get("/api/deliveries/history").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.waiting").value(1))
                .andExpect(jsonPath("$.items[1].delivery.status").value("DELIVERED"))
                .andExpect(jsonPath("$.items[1].canRedeliver").value(false))
                .andExpect(jsonPath("$.items[1].redeliveryRequestedAt").isNotEmpty());
        http.perform(post(path).header("Authorization", "Bearer " + admin))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(requestId));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_redelivery_request", Integer.class)).isEqualTo(1);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(queueType(exam)).isNull();
        var next = deliveryRow(exam);
        assertThat(next.get("id")).isNotEqualTo(original.get("id"));
        assertThat(next.get("attempt_count")).isEqualTo(1);
        assertThat(receiver.requests).hasSize(2);
        assertThat(JsonPath.<String>read(receiver.requests.get(1).body(), "$.deliveryId")).isEqualTo(next.get("id"));
        // A replay after completion cannot trigger a third send; use the newly delivered row for that.
        http.perform(post(path).header("Authorization", "Bearer " + admin))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(requestId));
        assertThat(delivery.deliverDue()).isZero();
        http.perform(post("/api/deliveries/" + next.get("id") + "/redeliver").header("Authorization", "Bearer " + admin))
                .andExpect(status().isAccepted());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_redelivery_request", Integer.class)).isEqualTo(2);
    }

    @Test void concurrentRedeliveryRequestsReuseOnePersistedNotification() throws Exception {
        String token = issue("tester");
        String admin = login();
        String exam = finishedExam(token);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        String path = "/api/deliveries/" + deliveryRow(exam).get("id") + "/redeliver";
        // Exercise distinct notification timestamps even when the prior one is ahead of the clock.
        db.update("UPDATE exam_delivery SET queued_at = ? WHERE exam_id = ?",
                java.sql.Timestamp.from(Instant.now().plusSeconds(60)), exam);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 4; i++) requests.add(executor.submit(() -> {
                start.await();
                return http.perform(post(path).header("Authorization", "Bearer " + admin))
                        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
            }));
            start.countDown();
            var ids = new java.util.HashSet<String>();
            for (var request : requests) ids.add(JsonPath.read(request.get(10, java.util.concurrent.TimeUnit.SECONDS), "$.id"));
            assertThat(ids).hasSize(1);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_redelivery_request", Integer.class)).isEqualTo(1);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(receiver.requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "xml", "bsp", "pdf", "xlsx", "pending"})
    void redeliveryRejectsIncompleteCurrentFiles(String missing) throws Exception {
        String token = issue("tester");
        String admin = login();
        String exam = finishedExam(token);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        String path = "/api/deliveries/" + deliveryRow(exam).get("id") + "/redeliver";
        if (missing.equals("pending")) {
            storage.failAfter = storage.files.size();
            submitPdfVersion(token, RECORDING_PDF, null, "replacement awaiting storage");
        } else {
            String kind = missing.equals("source") || missing.equals("xml") ? "INPUT" : "OUTPUT";
            String suffix = missing.equals("source") ? "%.pdf" : missing.equals("bsp") ? "%_bsp" : "%." + missing;
            db.update("DELETE FROM exam_artifact WHERE exam_id = ? AND kind = ? AND LOWER(file_name) LIKE ?", exam, kind, suffix);
        }
        http.perform(post(path).header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(
                        "This exam is not ready for delivery. All analysis outputs and its source PDF must be stored."));
        assertThat(queueType(exam)).isNull();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_redelivery_request", Integer.class)).isZero();
        assertThat(delivery.deliverDue()).isZero();
    }

    @Test void redeliveryRejectsUnknownUnsentAndAlreadyQueuedExams() throws Exception {
        String token = issue("tester");
        String admin = login();
        http.perform(post("/api/deliveries/missing/redeliver").header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());
        String exam = finishedExam(token);
        receiver.reply = request -> new Reply(500, "");
        assertThat(delivery.deliverDue()).isZero();
        String path = "/api/deliveries/" + deliveryRow(exam).get("id") + "/redeliver";
        http.perform(post(path).header("Authorization", "Bearer " + admin)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Only delivered exams can be redelivered."));
        receiver.reply = Reply::ok;
        deliveryDue(exam);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        submitPdfVersion(token, RECORDING_PDF, null, "changed source PDF");
        http.perform(post(path).header("Authorization", "Bearer " + admin)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("This exam already has a delivery queued or in progress."));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_redelivery_request", Integer.class)).isZero();
    }

    @Test void redeliveryRollsBackQueueWhenAuditInsertFails() throws Exception {
        String token = issue("tester");
        String admin = login();
        String exam = finishedExam(token);
        assertThat(delivery.deliverDue()).isEqualTo(1);
        db.execute("ALTER TABLE exam_redelivery_request ADD CONSTRAINT test_redelivery_failure CHECK (requested_by <> 'tester')");
        try {
            http.perform(post("/api/deliveries/" + deliveryRow(exam).get("id") + "/redeliver")
                    .header("Authorization", "Bearer " + admin)).andExpect(status().is5xxServerError());
            assertThat(queueType(exam)).isNull();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_redelivery_request", Integer.class)).isZero();
        } finally {
            db.execute("ALTER TABLE exam_redelivery_request DROP CONSTRAINT test_redelivery_failure");
        }
    }

    @Test void deliversFinishedExamWithAllItsDataAndConsumesItsQueueEntry() throws Exception {
        String token = issue("tester");
        String job = submitXml(token, recording(AnalysisType.REST), null);
        String pdf = submitPdf(token, RECORDING_PDF, null);
        String exam = jobs.find(job, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(delivery.deliverDue()).isZero();
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(queueType(exam)).isEqualTo("Rest");

        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(queueType(exam)).isNull();
        assertThat(receiver.requests).hasSize(1);
        var sent = receiver.requests.getFirst();
        assertThat(sent.path()).isEqualTo("/exams");
        assertThat(sent.query()).isEqualTo("key=query-secret");
        assertThat(sent.authorization()).isEqualTo("Bearer delivery-secret");
        assertThat(sent.contentType()).startsWith("application/json");
        var row = deliveryRow(exam);
        assertThat(row.get("status")).isEqualTo("DELIVERED");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat(row.get("http_status")).isEqualTo(200);
        assertThat(row.get("delivered_at")).isNotNull();
        assertThat(row.get("error_message")).isNull();

        String body = sent.body();
        assertThat((Integer) JsonPath.read(body, "$.schemaVersion")).isEqualTo(1);
        assertThat((String) JsonPath.read(body, "$.deliveryId")).isEqualTo(row.get("id"));
        assertThat((Integer) JsonPath.read(body, "$.attempt")).isEqualTo(1);
        assertThat((String) JsonPath.read(body, "$.queuedAt")).isNotBlank();
        assertThat((String) JsonPath.read(body, "$.exam.id")).isEqualTo(exam);
        assertThat((String) JsonPath.read(body, "$.exam.type")).isEqualTo("Rest");
        assertThat((String) JsonPath.read(body, "$.exam.recordingStem")).isEqualTo(RECORDING_XML.replace(".xml", ""));
        assertThat((String) JsonPath.read(body, "$.exam.patientName")).isEqualTo("郭四姣");
        assertThat((Integer) JsonPath.read(body, "$.exam.ageYears")).isEqualTo(51);
        assertThat((String) JsonPath.read(body, "$.exam.sex")).isEqualTo("F");
        assertThat((String) JsonPath.read(body, "$.exam.examTime")).isEqualTo("2026-09-30T11:54:03");
        assertThat(body).contains("\"patientId\":null", "\"birthDate\":null");
        assertThat((String) JsonPath.read(body, "$.exam.completedAt")).isNotBlank();
        assertThat((String) JsonPath.read(body, "$.exam.organization.id")).isEqualTo(ORG_ID);
        assertThat((String) JsonPath.read(body, "$.exam.organization.name")).isEqualTo("Test Organization");
        assertThat((String) JsonPath.read(body, "$.recording.id")).isEqualTo(job);
        assertThat((String) JsonPath.read(body, "$.recording.analysisType")).isEqualTo("REST");
        assertThat((String) JsonPath.read(body, "$.recording.status")).isEqualTo("SUCCEEDED");
        assertThat((String) JsonPath.read(body, "$.recording.uploadedBy")).isEqualTo("tester");
        assertThat(JsonPath.<List<String>>read(body, "$.artifacts[*].role")).containsExactlyInAnyOrder(
                "RECORDING_XML", "SOURCE_PDF", "ANALYSIS_RESULT", "REPORT_PDF", "REPORT_EXCEL", "REST_VISUALIZATION");
        assertThat(JsonPath.<List<String>>read(body, "$.artifacts[*].objectKey"))
                .containsExactlyInAnyOrderElementsOf(jobs.artifacts(job).stream().map(JobRepository.Artifact::objectKey).toList());
        assertThat(JsonPath.<List<String>>read(body, "$.artifacts[*].downloadUrl"))
                .allMatch(url -> url.startsWith("https://test.cos.example/") && url.endsWith("&lifetime=86400"));
        assertThat(JsonPath.<List<String>>read(body, "$.artifacts[*].downloadUrlExpiresAt")).allMatch(time -> !time.isBlank());
        assertThat(JsonPath.<List<String>>read(body, "$.artifacts[?(@.role == 'SOURCE_PDF')].id")).containsExactly(pdf);
        assertThat(JsonPath.<List<String>>read(body, "$.artifacts[?(@.role == 'SOURCE_PDF')].uploadedBy")).containsExactly("tester");

        assertThat(delivery.deliverDue()).isZero();
        assertThat(receiver.requests).hasSize(1);
        String recent = http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat((String) JsonPath.read(recent, "$[0].delivery.status")).isEqualTo("DELIVERED");
        assertThat((Integer) JsonPath.read(recent, "$[0].delivery.attemptCount")).isEqualTo(1);
        String overview = http.perform(get("/api/deliveries").header("Authorization", "Bearer " + login()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat((Boolean) JsonPath.read(overview, "$.enabled")).isTrue();
        assertThat((String) JsonPath.read(overview, "$.endpoint")).isEqualTo(receiver.url() + "/exams");
        assertThat((Integer) JsonPath.read(overview, "$.waiting")).isZero();
        assertThat((Integer) JsonPath.read(overview, "$.retrying")).isZero();
        assertThat((String) JsonPath.read(overview, "$.recent[0].examId")).isEqualTo(exam);
        assertThat((String) JsonPath.read(overview, "$.recent[0].patientName")).isEqualTo("郭四姣");
        assertThat((String) JsonPath.read(overview, "$.recent[0].delivery.status")).isEqualTo("DELIVERED");
        http.perform(get("/api/deliveries").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        http.perform(get("/api/deliveries")).andExpect(status().isUnauthorized());
    }

    @Test void unacknowledgedDeliveriesStayQueuedAndRetryWithBackoffUnderOneDeliveryId() throws Exception {
        String token = issue("tester");
        String exam = finishedExam(token);
        String overview = http.perform(get("/api/deliveries").header("Authorization", "Bearer " + login()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat((Integer) JsonPath.read(overview, "$.waiting")).isEqualTo(1);
        assertThat((String) JsonPath.read(overview, "$.recent[0].delivery.status")).isEqualTo("WAITING");

        receiver.reply = request -> new Reply(503, Reply.ok(request).body());
        Instant before = Instant.now();
        assertThat(delivery.deliverDue()).isZero();
        assertFailedDelivery(exam, 1, 503, "The delivery endpoint replied with an error status.");
        assertThat(((java.sql.Timestamp) deliveryRow(exam).get("next_attempt_at")).toInstant())
                .isBetween(before.plusSeconds(30).minusMillis(1), Instant.now().plusSeconds(30).plusMillis(1));
        assertThat(delivery.deliverDue()).isZero();
        assertThat(receiver.requests).hasSize(1);
        String recent = http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat((String) JsonPath.read(recent, "$[0].delivery.status")).isEqualTo("RETRY");
        assertThat((Integer) JsonPath.read(recent, "$[0].delivery.httpStatus")).isEqualTo(503);
        overview = http.perform(get("/api/deliveries").header("Authorization", "Bearer " + login()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat((Integer) JsonPath.read(overview, "$.waiting")).isZero();
        assertThat((Integer) JsonPath.read(overview, "$.retrying")).isEqualTo(1);

        record Case(Function<Received, Reply> reply, String message) { }
        var cases = List.of(
                new Case(request -> new Reply(200, "{\"status\":\"ERROR\",\"message\":\"Unknown patient\"}"),
                        "The delivery endpoint rejected the exam: Unknown patient"),
                new Case(request -> new Reply(200, "{\"status\":\"OK\",\"examId\":\"another-exam\"}"),
                        "The delivery endpoint acknowledged a different exam."),
                new Case(request -> new Reply(200, "OK"), "The delivery endpoint reply is not a JSON object."),
                new Case(request -> new Reply(200, "{\"status\":\"ok\",\"examId\":\"" + request.examId() + "\"}"),
                        "The delivery endpoint did not reply with status OK."),
                new Case(request -> {
                    try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return Reply.ok(request);
                }, "The delivery endpoint did not reply in time."));
        for (int i = 0; i < cases.size(); i++) {
            deliveryDue(exam);
            receiver.reply = cases.get(i).reply();
            before = Instant.now();
            assertThat(delivery.deliverDue()).isZero();
            assertFailedDelivery(exam, i + 2, i < 4 ? 200 : null, cases.get(i).message());
            if (i == 0) assertThat(((java.sql.Timestamp) deliveryRow(exam).get("next_attempt_at")).toInstant())
                    .isBetween(before.plusSeconds(60).minusMillis(1), Instant.now().plusSeconds(60).plusMillis(1));
        }

        deliveryDue(exam);
        receiver.reply = Reply::ok;
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(queueType(exam)).isNull();
        var row = deliveryRow(exam);
        assertThat(row.get("status")).isEqualTo("DELIVERED");
        assertThat(row.get("attempt_count")).isEqualTo(7);
        assertThat(receiver.requests).hasSize(7);
        assertThat(receiver.requests).extracting(request -> (String) JsonPath.read(request.body(), "$.deliveryId"))
                .containsOnly((String) row.get("id"));
        assertThat(receiver.requests).extracting(request -> (Integer) JsonPath.read(request.body(), "$.attempt"))
                .containsExactly(1, 2, 3, 4, 5, 6, 7);
    }

    @Test void notificationRequeuedWhileSendingStaysQueuedForItsOwnDelivery() throws Exception {
        String token = issue("tester");
        String exam = finishedExam(token);
        // Another source PDF finishes storage while the endpoint is still handling the first delivery.
        receiver.reply = request -> {
            try { submitPdfVersion(token, RECORDING_PDF, null, "updated during delivery"); }
            catch (Exception e) { throw new IllegalStateException(e); }
            return Reply.ok(request);
        };
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(queueType(exam)).isEqualTo("Rest");
        receiver.reply = Reply::ok;
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(queueType(exam)).isNull();
        assertThat(db.queryForList("SELECT status FROM exam_delivery WHERE exam_id = ?", String.class, exam))
                .containsExactly("DELIVERED", "DELIVERED");
        assertThat(receiver.requests).hasSize(2);
        var deliveryIds = receiver.requests.stream().map(request -> (String) JsonPath.read(request.body(), "$.deliveryId")).toList();
        assertThat(deliveryIds.get(0)).isNotEqualTo(deliveryIds.get(1));
        assertThat(JsonPath.<List<String>>read(receiver.requests.get(1).body(), "$.artifacts[?(@.role == 'SOURCE_PDF')].id")).hasSize(1);
        assertThat(JsonPath.<List<String>>read(receiver.requests.get(0).body(), "$.artifacts[?(@.role == 'SOURCE_PDF')].id")).hasSize(1);
    }

    @Test void notificationWithdrawnBeforeDeliveryIsNotSentUntilTheExamFinishesAgain() throws Exception {
        String token = issue("tester");
        String exam = finishedExam(token);
        receiver.reply = request -> new Reply(500, "");
        assertThat(delivery.deliverDue()).isZero();
        storage.failAfter = storage.files.size();
        String pending = submitPdfVersion(token, RECORDING_PDF, null, "updated before delivery");
        assertThat(queueType(exam)).isNull();
        assertThat(recentDeliveryStatus(token)).isEqualTo("WITHDRAWN");
        deliveryDue(exam);
        receiver.reply = Reply::ok;
        assertThat(delivery.deliverDue()).isZero();
        assertThat(receiver.requests).hasSize(1);

        storage.failAfter = Integer.MAX_VALUE;
        db.update("UPDATE uploaded_pdf SET retry_at = NULL WHERE id = ?", pending);
        pdfs.processReady();
        assertThat(queueType(exam)).isEqualTo("Rest");
        assertThat(recentDeliveryStatus(token)).isEqualTo("WAITING");
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(recentDeliveryStatus(token)).isEqualTo("DELIVERED");
        assertThat(db.queryForList("SELECT status FROM exam_delivery WHERE exam_id = ? ORDER BY queued_at", String.class, exam))
                .containsExactly("RETRY", "DELIVERED");
    }

    @Test void databaseFailureForOneExamDoesNotBlockLaterDeliveries() throws Exception {
        String token = issue("tester");
        String first = finishedExam(token);
        String name = RECORDING_XML.replace("115403", "114227");
        String job = submitXml(token, recording(AnalysisType.REST), null, name);
        submitPdf(token, name.replace(".xml", ".pdf"), null);
        worker.process(jobs.claimNext().orElseThrow());
        String second = jobs.find(job, "tester", ORG_ID, false).orElseThrow().examId();
        db.execute("ALTER TABLE exam_delivery ADD CONSTRAINT test_delivery_failure CHECK (exam_id <> '" + first + "')");
        try {
            assertThat(delivery.deliverDue()).isEqualTo(1);
            assertThat(queueType(first)).isEqualTo("Rest");
            assertThat(queueType(second)).isNull();
        } finally {
            db.execute("ALTER TABLE exam_delivery DROP CONSTRAINT test_delivery_failure");
        }
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(queueType(first)).isNull();
        assertThat(receiver.requests).extracting(Received::examId).containsExactly(second, first);
    }

    private String finishedExam(String token) throws Exception {
        String job = submitXml(token, recording(AnalysisType.REST), null);
        submitPdf(token, RECORDING_PDF, null);
        worker.process(jobs.claimNext().orElseThrow());
        String exam = jobs.find(job, "tester", ORG_ID, false).orElseThrow().examId();
        assertThat(queueType(exam)).isEqualTo("Rest");
        return exam;
    }

    private Map<String, Object> deliveryRow(String examId) {
        return db.queryForList("SELECT * FROM exam_delivery WHERE exam_id = ? ORDER BY queued_at DESC", examId).getFirst();
    }

    private void deliveryDue(String examId) {
        db.update("UPDATE exam_delivery SET next_attempt_at = ? WHERE exam_id = ? AND status = 'RETRY'",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)), examId);
    }

    private void assertFailedDelivery(String examId, int attempts, Integer httpStatus, String message) {
        var row = deliveryRow(examId);
        assertThat(row.get("status")).isEqualTo("RETRY");
        assertThat(row.get("attempt_count")).isEqualTo(attempts);
        assertThat(row.get("http_status")).isEqualTo(httpStatus);
        assertThat(row.get("error_message")).isEqualTo(message);
        assertThat(row.get("delivered_at")).isNull();
        assertThat(queueType(examId)).isEqualTo("Rest");
    }

    private String recentDeliveryStatus(String token) throws Exception {
        String recent = http.perform(get("/api/exams/recent").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(recent, "$[0].delivery.status");
    }

    /** Simulates a recording from before ZIP archiving whose local ZIP is gone too. */
    private void forgetSavedZip(String id) throws IOException {
        jobs.packageKey(id).ifPresent(storage.packages::remove);
        db.update("UPDATE analysis_job SET package_object_key = NULL WHERE id = ?", id);
        com.cib.hyperqcloud.jobs.JobService.deleteDirectory(properties.workDirectory().resolve(id));
    }

    private static void age(Path path, java.time.Duration age) throws IOException {
        Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.from(Instant.now().minus(age)));
    }

    private String queueType(String examId) {
        return db.queryForList("SELECT type FROM exam_queue WHERE exam_id = ?", String.class, examId)
                .stream().findFirst().orElse(null);
    }

    private java.sql.Timestamp queueTime(String examId) {
        return db.queryForObject("SELECT entered_at FROM exam_queue WHERE exam_id = ?", java.sql.Timestamp.class, examId);
    }

    private MockMultipartFile pdfFile(String name) {
        return new MockMultipartFile("file", name, "application/pdf", "%PDF-1.7\nsource PDF\n%%EOF".getBytes(StandardCharsets.US_ASCII));
    }

    private String submitPdf(String token, String name, String examId) throws Exception {
        var request = multipart("/api/pdfs").file(pdfFile(name)).header("Authorization", "Bearer " + token);
        if (examId != null) request.param("examId", examId);
        String body = http.perform(request).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private String submitPdfVersion(String token, String name, String examId, String content) throws Exception {
        var file = new MockMultipartFile("file", name, "application/pdf",
                ("%PDF-1.7\n" + content + "\n%%EOF").getBytes(StandardCharsets.UTF_8));
        var request = multipart("/api/pdfs").file(file).header("Authorization", "Bearer " + token);
        if (examId != null) request.param("examId", examId);
        return JsonPath.read(http.perform(request).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    private Path pdfPath(String id, String name) { return properties.workDirectory().resolve("pending-pdfs").resolve(id).resolve(name); }
    private String submit(String token, AnalysisType type, String requested) throws Exception {
        byte[] zip;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry(RECORDING_XML));
            String xml = type == AnalysisType.STRESS ? "<r><rectype>EXERCISE_ECG</rectype></r>" : "<r><effectiveTime><exerciseTime value=\"0 0\"/></effectiveTime></r>";
            archive.write(xml.getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            zip = bytes.toByteArray();
        }
        String body = http.perform(multipart("/api/jobs").file(new MockMultipartFile("file", "recording.zip", "application/zip", zip))
                .param("type", requested).header("Authorization", "Bearer " + token))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.job.id");
    }
    private String submitXml(String token, String xml, String examId) throws Exception {
        return submitXml(token, xml, examId, RECORDING_XML);
    }

    @Test void cctUploadStoresInCosCreatesExamAndDeliversWithoutEcgAnalysis() throws Exception {
        String apiToken = issue("cct-uploader", ORG_ID);
        String adminToken = login();
        byte[] xlsBytes = new byte[] {
                (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1,
                0x00, 0x01, 0x02, 0x03
        };
        String fileName = "杨柳芳-20261208-110105-33岁-女-CCT.xls";

        String response = http.perform(multipart("/api/cct")
                        .file(new MockMultipartFile("file", fileName, "application/vnd.ms-excel", xlsBytes))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.analysisType").value("CCT"))
                .andExpect(jsonPath("$.job.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.inputs[0].fileName").value(fileName))
                .andReturn().getResponse().getContentAsString();
        String jobId = JsonPath.read(response, "$.job.id");
        String examId = JsonPath.read(response, "$.job.examId");
        String artifactId = JsonPath.read(response, "$.inputs[0].id");

        assertThat(queueType(examId)).isEqualTo("CCT");
        assertThat(storage.files).hasSize(1);
        assertThat(jobs.claimNext()).isEmpty(); // Never claimed by ECG analyzer worker.

        // Duplicate upload by same user/org reuses the existing exam and COS object.
        http.perform(multipart("/api/cct")
                        .file(new MockMultipartFile("file", fileName, "application/vnd.ms-excel", xlsBytes))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.id").value(jobId))
                .andExpect(jsonPath("$.job.examId").value(examId));
        assertThat(storage.files).hasSize(1);

        // CCT exam appears in history filtered by CCT and its .xls artifact is downloadable.
        http.perform(get("/api/exams/history").param("type", "CCT").header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].exam.id").value(examId))
                .andExpect(jsonPath("$.items[0].exam.type").value("CCT"))
                .andExpect(jsonPath("$.items[0].exam.patientName").value("杨柳芳"));
        http.perform(get("/api/jobs/{id}/inputs/{artifactId}/download", jobId, artifactId)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").isNotEmpty());

        // Reanalysis is refused for CCT exams.
        http.perform(post("/api/jobs/{id}/reanalyze", jobId).header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isConflict());

        // Delivery worker posts the CCT exam payload to the configured receiver endpoint.
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(receiver.requests).hasSize(1);
        String deliveredBody = receiver.requests.getFirst().body();
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.id")).isEqualTo(examId);
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.type")).isEqualTo("CCT");
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.patientName")).isEqualTo("杨柳芳");
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.sex")).isEqualTo("F");
        assertThat((Integer) JsonPath.read(deliveredBody, "$.exam.ageYears")).isEqualTo(33);
        assertThat((String) JsonPath.read(deliveredBody, "$.recording.analysisType")).isEqualTo("CCT");
        assertThat((String) JsonPath.read(deliveredBody, "$.artifacts[0].role")).isEqualTo("CCT_EXCEL");
        assertThat((String) JsonPath.read(deliveredBody, "$.artifacts[0].fileName")).isEqualTo(fileName);
        assertThat((String) JsonPath.read(deliveredBody, "$.artifacts[0].downloadUrl")).startsWith("https://test.cos.example/");
        assertThat(queueType(examId)).isNull();

        // Admin redelivery works for delivered CCT exams too.
        String deliveryId = db.queryForObject("SELECT id FROM exam_delivery WHERE exam_id = ?", String.class, examId);
        http.perform(post("/api/deliveries/{id}/redeliver", deliveryId).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isAccepted());
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(receiver.requests).hasSize(2);
    }

    @Test void cctUploadRejectsInvalidFilesAndUnauthorizedOrganizations() throws Exception {
        String apiToken = issue("cct-uploader", ORG_ID);
        byte[] validHeader = new byte[] {
                (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
        };

        http.perform(multipart("/api/cct")
                        .file(new MockMultipartFile("file", "杨柳芳-20261208-110105-33岁-女-CCT.xls", "application/vnd.ms-excel", "not-xls".getBytes(StandardCharsets.UTF_8)))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isBadRequest());

        http.perform(multipart("/api/cct")
                        .file(new MockMultipartFile("file", "1.xls", "application/vnd.ms-excel", validHeader))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isBadRequest());

        http.perform(multipart("/api/cct")
                        .file(new MockMultipartFile("file", "杨柳芳-20261208-110105-33岁-女-CCT.xls", "application/vnd.ms-excel", validHeader))
                        .param("orgId", OTHER_ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isForbidden());
    }

    @Test void szyUploadStoresInCosCreatesExamAndDeliversWithoutEcgAnalysis() throws Exception {
        String apiToken = issue("szy-uploader", ORG_ID);
        String adminToken = login();
        byte[] pdfBytes = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        String fileName = "唐务秀-20261207-202112-70岁-女-SZY.pdf";

        String response = http.perform(multipart("/api/szy")
                        .file(new MockMultipartFile("file", fileName, "application/pdf", pdfBytes))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.analysisType").value("SZY"))
                .andExpect(jsonPath("$.job.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.inputs[0].fileName").value(fileName))
                .andReturn().getResponse().getContentAsString();
        String jobId = JsonPath.read(response, "$.job.id");
        String examId = JsonPath.read(response, "$.job.examId");
        String artifactId = JsonPath.read(response, "$.inputs[0].id");

        assertThat(queueType(examId)).isEqualTo("SZY");
        assertThat(storage.files).hasSize(1);
        assertThat(jobs.claimNext()).isEmpty(); // Never claimed by ECG analyzer worker.

        // Duplicate upload by same user/org reuses the existing exam and COS object.
        http.perform(multipart("/api/szy")
                        .file(new MockMultipartFile("file", fileName, "application/pdf", pdfBytes))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job.id").value(jobId))
                .andExpect(jsonPath("$.job.examId").value(examId));
        assertThat(storage.files).hasSize(1);

        // SZY exam appears in history filtered by SZY and its .pdf artifact is downloadable.
        http.perform(get("/api/exams/history").param("type", "SZY").header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].exam.id").value(examId))
                .andExpect(jsonPath("$.items[0].exam.type").value("SZY"))
                .andExpect(jsonPath("$.items[0].exam.patientName").value("唐务秀"))
                .andExpect(jsonPath("$.items[0].recordings[0].inputs[0].fileName").value(fileName));
        http.perform(get("/api/jobs/{id}/inputs/{artifactId}/download", jobId, artifactId)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").isNotEmpty());

        // Reanalysis is refused for SZY exams.
        http.perform(post("/api/jobs/{id}/reanalyze", jobId).header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isConflict());

        // Delivery worker posts the SZY exam payload to the configured receiver endpoint.
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(receiver.requests).hasSize(1);
        String deliveredBody = receiver.requests.getFirst().body();
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.id")).isEqualTo(examId);
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.type")).isEqualTo("SZY");
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.patientName")).isEqualTo("唐务秀");
        assertThat((String) JsonPath.read(deliveredBody, "$.exam.sex")).isEqualTo("F");
        assertThat((Integer) JsonPath.read(deliveredBody, "$.exam.ageYears")).isEqualTo(70);
        assertThat((String) JsonPath.read(deliveredBody, "$.recording.analysisType")).isEqualTo("SZY");
        assertThat((String) JsonPath.read(deliveredBody, "$.artifacts[0].role")).isEqualTo("SZY_PDF");
        assertThat((String) JsonPath.read(deliveredBody, "$.artifacts[0].fileName")).isEqualTo(fileName);
        assertThat((String) JsonPath.read(deliveredBody, "$.artifacts[0].downloadUrl")).startsWith("https://test.cos.example/");
        assertThat(queueType(examId)).isNull();

        // Admin redelivery works for delivered SZY exams too.
        String deliveryId = db.queryForObject("SELECT id FROM exam_delivery WHERE exam_id = ?", String.class, examId);
        http.perform(post("/api/deliveries/{id}/redeliver", deliveryId).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isAccepted());
        assertThat(delivery.deliverDue()).isEqualTo(1);
        assertThat(receiver.requests).hasSize(2);
    }

    @Test void szyUploadRejectsInvalidFilesAndUnauthorizedOrganizations() throws Exception {
        String apiToken = issue("szy-uploader", ORG_ID);
        byte[] validPdf = "%PDF-1.4\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);

        http.perform(multipart("/api/szy")
                        .file(new MockMultipartFile("file", "唐务秀-20261207-202112-70岁-女-SZY.pdf", "application/pdf", "not-pdf".getBytes(StandardCharsets.UTF_8)))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isBadRequest());

        http.perform(multipart("/api/szy")
                        .file(new MockMultipartFile("file", "2.pdf", "application/pdf", validPdf))
                        .param("orgId", ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isBadRequest());

        http.perform(multipart("/api/szy")
                        .file(new MockMultipartFile("file", "唐务秀-20261207-202112-70岁-女-SZY.pdf", "application/pdf", validPdf))
                        .param("orgId", OTHER_ORG_ID)
                        .header("Authorization", "Bearer " + apiToken))
                .andExpect(status().isForbidden());
    }
    private String submitXml(String token, String xml, String examId, String xmlName) throws Exception {
        byte[] zip;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry(xmlName));
            archive.write(xml.getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            zip = bytes.toByteArray();
        }
        var request = multipart("/api/jobs").file(new MockMultipartFile("file", "recording.zip", "application/zip", zip))
                .header("Authorization", "Bearer " + token);
        if (examId != null) request.param("examId", examId);
        String body = http.perform(request).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.job.id");
    }
    private int submitXmlStatus(String token, String xml, String examId) throws Exception {
        return submitXmlStatus(token, xml, examId, null, RECORDING_XML);
    }
    private int submitXmlStatus(String token, String xml, String examId, String orgId) throws Exception {
        return submitXmlStatus(token, xml, examId, orgId, RECORDING_XML);
    }
    private int submitXmlStatus(String token, String xml, String examId, String orgId, String xmlName) throws Exception {
        byte[] zip;
        try (var bytes = new ByteArrayOutputStream(); var archive = new ZipOutputStream(bytes)) {
            archive.putNextEntry(new ZipEntry(xmlName));
            archive.write(xml.getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.finish();
            zip = bytes.toByteArray();
        }
        var request = multipart("/api/jobs")
                .file(new MockMultipartFile("file", "recording.zip", "application/zip", zip))
                .header("Authorization", "Bearer " + token);
        if (examId != null) request.param("examId", examId);
        if (orgId != null) request.param("orgId", orgId);
        return http.perform(request)
                .andReturn().getResponse().getStatus();
    }
    record Received(String path, String query, String authorization, String contentType, String body) {
        String examId() { return JsonPath.read(body, "$.exam.id"); }
    }
    record Reply(int status, String body) {
        static Reply ok(Received request) {
            return new Reply(200, "{\"status\":\"OK\",\"examId\":\"" + request.examId() + "\"}");
        }
    }
    // A real HTTP endpoint on loopback, so tests cover serialization, headers, timeouts, and reply parsing.
    static class Receiver {
        final List<Received> requests = new CopyOnWriteArrayList<>();
        volatile Function<Received, Reply> reply = Reply::ok;
        private HttpServer server;

        static Receiver start() {
            var receiver = new Receiver();
            try { receiver.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            receiver.server.createContext("/", exchange -> {
                try (exchange) {
                    var request = new Received(exchange.getRequestURI().getPath(), exchange.getRequestURI().getQuery(),
                            exchange.getRequestHeaders().getFirst("Authorization"),
                            exchange.getRequestHeaders().getFirst("Content-Type"),
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    receiver.requests.add(request);
                    Reply reply = receiver.reply.apply(request);
                    byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
                    if (body.length > 0) exchange.getResponseBody().write(body);
                } catch (IOException ignored) {
                    // The client gave up first, as in the timeout test.
                }
            });
            receiver.server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task, "test-delivery-endpoint");
                thread.setDaemon(true);
                return thread;
            }));
            receiver.server.start();
            return receiver;
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    }
    @TestConfiguration
    static class Fakes {
        @Bean TestStorage storage() { return new TestStorage(); }
        @Bean TestAnalyzer analyzer() { return new TestAnalyzer(); }
    }
    static class TestAnalyzer implements Analyzer {
        AnalysisType type;
        boolean fail;
        boolean reportFailure;
        boolean emptyReport;
        Analyzer delegate;
        public List<Path> analyze(AnalysisType type, Path xml, Path directory) throws Exception {
            this.type = type;
            if (fail) throw new AnalyzerException("The analyzer license is unavailable.");
            if (delegate != null) return delegate.analyze(type, xml, directory);
            String stem = xml.getFileName().toString().replaceFirst("(?i)\\.xml$", "");
            Path bsp = xml.resolveSibling(stem + "_bsp");
            Files.writeString(bsp, "<result/>");
            if (reportFailure) throw new AnalyzerException("Report generation failed.");
            String reportStem = stem + (type == AnalysisType.STRESS ? "-S" : "-R");
            Path pdf = xml.resolveSibling(reportStem + ".pdf");
            Path excel = xml.resolveSibling(reportStem + ".xlsx");
            Files.writeString(pdf, "%PDF-1.7");
            Files.writeString(excel, emptyReport ? "" : "workbook");
            List<Path> outputs = new ArrayList<>(List.of(bsp, pdf, excel));
            if (type == AnalysisType.REST) {
                Path vis = xml.resolveSibling(stem + "_vis.xml");
                Files.writeString(vis, "<visualization/>");
                outputs.add(vis);
            }
            return outputs;
        }
    }
    static class TestStorage implements ObjectStore {
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        // Archived upload ZIPs (JobPackages), kept apart so tests can count exam artifacts in files.
        final Map<String, byte[]> packages = new ConcurrentHashMap<>();
        boolean failPackages;
        int failAfter = Integer.MAX_VALUE;
        int invalidOutputUrlAfter = Integer.MAX_VALUE;
        boolean failDelete;
        java.util.function.Consumer<String> afterUpload;
        public String upload(String key, Path file) {
            if (files.size() >= failAfter) throw new IllegalStateException("Simulated COS outage");
            if (key.endsWith("/upload.zip")) {
                if (failPackages) throw new IllegalStateException("Simulated COS outage for ZIP archiving");
                try { packages.put(key, Files.readAllBytes(file)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
                return "https://test.cos.example/" + key;
            }
            try { files.put(key, Files.readAllBytes(file)); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            if (afterUpload != null) afterUpload.accept(key);
            if (files.size() > invalidOutputUrlAfter) return "https://test.cos.example/" + "x".repeat(2050);
            return "https://test.cos.example/" + key;
        }
        public URI downloadUrl(String key) { return URI.create("https://test.cos.example/" + key + "?signature=test"); }
        public URI downloadUrl(String key, java.time.Duration lifetime) {
            return URI.create("https://test.cos.example/" + key + "?signature=test&lifetime=" + lifetime.toSeconds());
        }
        public void download(String key, Path target) {
            byte[] bytes = files.containsKey(key) ? files.get(key) : packages.get(key);
            if (bytes == null) throw new IllegalStateException("Missing test object " + key);
            try { Files.write(target, bytes); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
        public void delete(String key) {
            if (failDelete) throw new IllegalStateException("Simulated COS deletion outage");
            files.remove(key);
            packages.remove(key);
        }
    }
}
