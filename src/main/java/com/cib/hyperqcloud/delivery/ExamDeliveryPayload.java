package com.cib.hyperqcloud.delivery;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

// JSON body POSTed to the delivery endpoint. Receivers must reply {"status":"OK","examId":"<exam.id>"}.
public record ExamDeliveryPayload(int schemaVersion, String deliveryId, int attempt, Instant queuedAt, Instant sentAt,
                                  Exam exam, Recording recording, List<Artifact> artifacts) {
    public static final int SCHEMA_VERSION = 1;

    public record Exam(String id, String type, String recordingStem, String patientName, String patientId,
                       String sex, Integer ageYears, LocalDate birthDate, LocalDateTime examTime, LocalDate examDate,
                       Instant completedAt, String createdBy, Organization organization) { }

    public record Organization(String id, String name) { }

    public record Recording(String id, String uploadedBy, String originalName, String requestedType,
                            String analysisType, String status, LocalDateTime recordingTime, Instant uploadedAt,
                            Instant finishedAt, Long analysisDurationMs, int attemptCount) { }

    public record Artifact(String id, String kind, String role, String fileName, long sizeBytes, String objectKey,
                           String objectUrl, String uploadedBy, URI downloadUrl, Instant downloadUrlExpiresAt) { }

    static String role(String kind, String fileName) {
        String name = fileName.toLowerCase(Locale.ROOT);
        if (kind.equals("INPUT")) {
            return name.endsWith(".xml") ? "RECORDING_XML" : name.endsWith(".pdf") ? "SOURCE_PDF" : "OTHER";
        }
        if (name.endsWith("_bsp")) return "ANALYSIS_RESULT";
        if (name.endsWith("_vis.xml")) return "REST_VISUALIZATION";
        if (name.endsWith(".pdf")) return "REPORT_PDF";
        if (name.endsWith(".xlsx")) return "REPORT_EXCEL";
        return "OTHER";
    }
}
