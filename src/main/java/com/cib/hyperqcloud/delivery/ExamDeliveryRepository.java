package com.cib.hyperqcloud.delivery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ExamDeliveryRepository {
    // Joins each queue entry to the delivery row for that exact notification, if one exists.
    private static final String CURRENT = "FROM exam_queue q LEFT JOIN exam_delivery d "
            + "ON d.exam_id = q.exam_id AND d.queued_at = q.entered_at ";
    // One row per attempted notification or queued notification awaiting its first attempt.
    private static final String HISTORY = "SELECT d.id AS delivery_id, d.exam_id, d.queued_at, "
            + "COALESCE(d.last_attempt_at, d.queued_at) AS activity_at, d.id AS sort_id, 1 AS attempted "
            + "FROM exam_delivery d UNION ALL "
            + "SELECT NULL AS delivery_id, q.exam_id, q.entered_at AS queued_at, q.entered_at AS activity_at, "
            + "q.exam_id AS sort_id, 0 AS attempted FROM exam_queue q WHERE NOT EXISTS "
            + "(SELECT 1 FROM exam_delivery d WHERE d.exam_id = q.exam_id AND d.queued_at = q.entered_at)";
    private final JdbcTemplate db;

    public ExamDeliveryRepository(JdbcTemplate db) { this.db = db; }

    // A SENDING row belongs to an attempt interrupted by a restart; it is resent with the same delivery ID.
    public List<String> dueExamIds(Instant now, int limit) {
        return db.queryForList("SELECT q.exam_id " + CURRENT
                + "WHERE d.id IS NULL OR d.status = 'SENDING' OR (d.status = 'RETRY' AND d.next_attempt_at <= ?) "
                + "ORDER BY q.entered_at, q.exam_id LIMIT ?", String.class, ts(now), limit);
    }

    @Transactional
    public Optional<Claim> claim(String examId, Instant now) {
        // Lock the exam before its queue row, matching enqueueIfReady and PDF matching.
        if (db.queryForList("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, examId).isEmpty()) {
            return Optional.empty();
        }
        var queued = db.queryForList("SELECT entered_at FROM exam_queue WHERE exam_id = ? FOR UPDATE", Timestamp.class, examId);
        if (queued.isEmpty()) return Optional.empty();
        var current = db.query("SELECT d.* " + CURRENT + "WHERE q.exam_id = ? AND d.id IS NOT NULL",
                this::mapDelivery, examId).stream().findFirst();
        String id;
        int attempt;
        if (current.isEmpty()) {
            id = UUID.randomUUID().toString();
            // Copy entered_at in SQL so the notification key never round-trips through a Java time zone.
            db.update("INSERT INTO exam_delivery(id,exam_id,queued_at,status,attempt_count) "
                    + "SELECT ?, exam_id, entered_at, 'SENDING', 0 FROM exam_queue WHERE exam_id = ?", id, examId);
            attempt = 1;
        } else {
            var delivery = current.get();
            if (delivery.status().equals("DELIVERED")) return Optional.empty();
            if (delivery.status().equals("RETRY") && delivery.nextAttemptAt() != null
                    && delivery.nextAttemptAt().isAfter(now)) return Optional.empty();
            db.update("UPDATE exam_delivery SET status = 'SENDING' WHERE id = ?", delivery.id());
            id = delivery.id();
            attempt = delivery.attemptCount() + 1;
        }
        // Read under the exam lock so artifacts and source PDFs match the queued notification.
        var exam = db.queryForObject("SELECT e.*, o.name AS organization_name FROM exam e "
                + "LEFT JOIN organization o ON o.id = e.org_id WHERE e.id = ?", this::mapExam, examId);
        var recording = db.query("SELECT * FROM analysis_job WHERE exam_id = ? ORDER BY created_at, id",
                this::mapRecording, examId).stream().findFirst().orElse(null);
        var artifacts = db.query("SELECT a.*, COALESCE(p.username, j.username) AS uploaded_by FROM exam_artifact a "
                + "JOIN analysis_job j ON j.id = a.job_id LEFT JOIN uploaded_pdf p ON p.id = a.id "
                + "WHERE a.exam_id = ? ORDER BY a.kind, a.file_name, a.id", this::mapArtifact, examId);
        return Optional.of(new Claim(id, examId, attempt, queued.getFirst().toInstant(), exam, recording, artifacts));
    }

    @Transactional
    public void delivered(String deliveryId, int httpStatus, Instant now) {
        String examId = lockExam(deliveryId);
        db.update("UPDATE exam_delivery SET status = 'DELIVERED', attempt_count = attempt_count + 1, last_attempt_at = ?, "
                + "delivered_at = ?, next_attempt_at = NULL, http_status = ?, error_message = NULL "
                + "WHERE id = ? AND status = 'SENDING'", ts(now), ts(now), httpStatus, deliveryId);
        // Only the delivered notification is consumed; a newer one (after another source PDF) stays queued.
        db.update("DELETE FROM exam_queue WHERE exam_id = ? "
                + "AND entered_at = (SELECT queued_at FROM exam_delivery WHERE id = ?)", examId, deliveryId);
    }

    @Transactional
    public void failed(String deliveryId, Integer httpStatus, String message, Instant now, Instant nextAttempt) {
        lockExam(deliveryId);
        db.update("UPDATE exam_delivery SET status = 'RETRY', attempt_count = attempt_count + 1, last_attempt_at = ?, "
                        + "next_attempt_at = ?, http_status = ?, error_message = ? WHERE id = ? AND status = 'SENDING'",
                ts(now), ts(nextAttempt), httpStatus, message.substring(0, Math.min(message.length(), 1000)), deliveryId);
    }

    private String lockExam(String deliveryId) {
        String examId = db.queryForObject("SELECT exam_id FROM exam_delivery WHERE id = ?", String.class, deliveryId);
        db.queryForObject("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, examId);
        return examId;
    }

    // Current delivery state per exam: its queued notification first, otherwise its latest delivery row.
    public Map<String, DeliveryState> states(List<String> examIds) {
        if (examIds.isEmpty()) return Map.of();
        String in = String.join(",", Collections.nCopies(examIds.size(), "?"));
        var states = new HashMap<String, DeliveryState>();
        db.query("SELECT q.exam_id AS queue_exam_id, q.entered_at, d.* " + CURRENT + "WHERE q.exam_id IN (" + in + ")",
                (ResultSet rs) -> {
                    states.put(rs.getString("queue_exam_id"), rs.getString("id") == null
                            ? waiting(rs.getTimestamp("entered_at").toInstant()) : state(mapDelivery(rs, 0), true));
                }, examIds.toArray());
        db.query("SELECT d.* FROM exam_delivery d WHERE d.exam_id IN (" + in + ") ORDER BY d.queued_at DESC, d.id DESC",
                (ResultSet rs) -> {
                    var delivery = mapDelivery(rs, 0);
                    states.putIfAbsent(delivery.examId(), state(delivery, false));
                }, examIds.toArray());
        return states;
    }

    public long countWaiting() {
        return db.queryForObject("SELECT COUNT(*) " + CURRENT + "WHERE d.id IS NULL OR d.status = 'SENDING'", Long.class);
    }

    public long countRetrying() {
        return db.queryForObject("SELECT COUNT(*) " + CURRENT + "WHERE d.status = 'RETRY'", Long.class);
    }

    // Latest delivery activity, including queued notifications that have not been attempted yet.
    public List<DeliveryRecord> recent(int limit) {
        return page(0, limit);
    }

    public List<DeliveryRecord> page(int page, int size) {
        return db.query("SELECT d.*, n.exam_id AS notification_exam_id, n.queued_at AS notification_queued_at, "
                        + "e.patient_name, e.recording_stem, e.type, e.org_id, r.requested_at AS redelivery_requested_at, "
                        + "CASE WHEN d.status = 'DELIVERED' AND r.id IS NULL AND NOT EXISTS "
                        + "(SELECT 1 FROM exam_queue active WHERE active.exam_id = n.exam_id) THEN 1 ELSE 0 END AS can_redeliver, "
                        + "CASE WHEN q.exam_id IS NULL THEN 0 ELSE 1 END AS queued FROM (" + HISTORY + ") n "
                        + "JOIN exam e ON e.id = n.exam_id LEFT JOIN exam_delivery d ON d.id = n.delivery_id "
                        + "LEFT JOIN exam_redelivery_request r ON r.previous_delivery_id = d.id "
                        + "LEFT JOIN exam_queue q ON q.exam_id = n.exam_id AND q.entered_at = n.queued_at "
                        + "ORDER BY n.activity_at DESC, n.sort_id DESC, n.attempted DESC LIMIT ? OFFSET ?",
                (rs, row) -> new DeliveryRecord(rs.getString("notification_exam_id"), rs.getString("patient_name"),
                        rs.getString("recording_stem"), rs.getString("type"), rs.getString("org_id"),
                        rs.getString("id") == null ? waiting(rs.getTimestamp("notification_queued_at").toInstant())
                                : state(mapDelivery(rs, row), rs.getInt("queued") == 1),
                        instant(rs, "redelivery_requested_at"), rs.getInt("can_redeliver") == 1), size, (long) page * size);
    }

    public long countHistory() {
        return db.queryForObject("SELECT COUNT(*) FROM (" + HISTORY + ") notifications", Long.class);
    }

    private static DeliveryState waiting(Instant queuedAt) {
        return new DeliveryState(null, "WAITING", queuedAt, 0, null, null, null, null, null);
    }

    // A notification removed from the queue before it was delivered (for example by another source PDF) is withdrawn.
    private static DeliveryState state(Delivery delivery, boolean queued) {
        String status = delivery.status().equals("DELIVERED") || queued ? delivery.status() : "WITHDRAWN";
        return new DeliveryState(delivery.id(), status, delivery.queuedAt(), delivery.attemptCount(),
                delivery.lastAttemptAt(), delivery.nextAttemptAt(), delivery.deliveredAt(), delivery.httpStatus(),
                delivery.errorMessage());
    }

    private Delivery mapDelivery(ResultSet rs, int row) throws SQLException {
        return new Delivery(rs.getString("id"), rs.getString("exam_id"), instant(rs, "queued_at"), rs.getString("status"),
                rs.getInt("attempt_count"), instant(rs, "last_attempt_at"), instant(rs, "next_attempt_at"),
                instant(rs, "delivered_at"), rs.getObject("http_status", Integer.class), rs.getString("error_message"));
    }

    private ExamDeliveryPayload.Exam mapExam(ResultSet rs, int row) throws SQLException {
        var birthDate = rs.getDate("birth_date");
        var examTime = rs.getTimestamp("exam_time");
        var examDate = rs.getDate("exam_date");
        String orgId = rs.getString("org_id");
        return new ExamDeliveryPayload.Exam(rs.getString("id"), rs.getString("type"), rs.getString("recording_stem"),
                rs.getString("patient_name"), rs.getString("patient_id"), rs.getString("sex"),
                rs.getObject("age_years", Integer.class), birthDate == null ? null : birthDate.toLocalDate(),
                examTime == null ? null : examTime.toLocalDateTime(), examDate == null ? null : examDate.toLocalDate(),
                instant(rs, "completed_at"), rs.getString("username"),
                orgId == null ? null : new ExamDeliveryPayload.Organization(orgId, rs.getString("organization_name")));
    }

    private ExamDeliveryPayload.Recording mapRecording(ResultSet rs, int row) throws SQLException {
        var recordingTime = rs.getTimestamp("recording_time");
        return new ExamDeliveryPayload.Recording(rs.getString("id"), rs.getString("username"), rs.getString("original_name"),
                rs.getString("requested_type"), rs.getString("analysis_type"), rs.getString("status"),
                recordingTime == null ? null : recordingTime.toLocalDateTime(), instant(rs, "created_at"),
                instant(rs, "finished_at"), rs.getObject("analysis_duration_ms", Long.class), rs.getInt("attempt_count"));
    }

    private StoredArtifact mapArtifact(ResultSet rs, int row) throws SQLException {
        return new StoredArtifact(rs.getString("id"), rs.getString("kind"), rs.getString("file_name"),
                rs.getLong("size_bytes"), rs.getString("object_key"), rs.getString("object_url"), rs.getString("uploaded_by"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp ts(Instant value) { return value == null ? null : Timestamp.from(value); }

    public record Claim(String deliveryId, String examId, int attempt, Instant queuedAt, ExamDeliveryPayload.Exam exam,
                        ExamDeliveryPayload.Recording recording, List<StoredArtifact> artifacts) { }
    public record StoredArtifact(String id, String kind, String fileName, long sizeBytes, String objectKey,
                                 String objectUrl, String uploadedBy) { }
    private record Delivery(String id, String examId, Instant queuedAt, String status, int attemptCount,
                            Instant lastAttemptAt, Instant nextAttemptAt, Instant deliveredAt, Integer httpStatus,
                            String errorMessage) { }
    // status: WAITING (queued, not attempted), SENDING, RETRY, DELIVERED, or WITHDRAWN.
    public record DeliveryState(String deliveryId, String status, Instant queuedAt, int attemptCount,
                                Instant lastAttemptAt, Instant nextAttemptAt, Instant deliveredAt, Integer httpStatus,
                                String errorMessage) { }
    public record DeliveryRecord(String examId, String patientName, String recordingStem, String type, String orgId,
                                 DeliveryState delivery, Instant redeliveryRequestedAt, boolean canRedeliver) { }
}
