package com.cib.hyperqcloud.delivery;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.jobs.ExamQueueRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExamRedeliveryService {
    private final JdbcTemplate db;
    private final ExamQueueRepository queue;

    public ExamRedeliveryService(JdbcTemplate db, ExamQueueRepository queue) {
        this.db = db;
        this.queue = queue;
    }

    // MySQL's default repeatable-read snapshot could predate the exam lock while another request commits.
    // Read committed ensures the readiness check and duplicate lookup see that completed transaction.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Request request(String deliveryId, String username) {
        var exams = db.queryForList("SELECT exam_id FROM exam_delivery WHERE id = ?", String.class, deliveryId);
        if (exams.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Delivery not found.");
        String examId = exams.getFirst();
        // Same lock order as artifact publication and the delivery worker; concurrent clicks serialize here.
        if (db.queryForList("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, examId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Delivery not found.");
        }
        var existing = find(deliveryId);
        if (existing != null) return existing;
        String status = db.queryForObject("SELECT status FROM exam_delivery WHERE id = ?", String.class, deliveryId);
        if (!"DELIVERED".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "Only delivered exams can be redelivered.");
        }
        if (!db.queryForList("SELECT exam_id FROM exam_queue WHERE exam_id = ? FOR UPDATE", String.class, examId).isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "This exam already has a delivery queued or in progress.");
        }
        if (!queue.enqueueIfReady(examId)) {
            throw new ApiException(HttpStatus.CONFLICT, "This exam is not ready for delivery. All analysis outputs and its source PDF must be stored.");
        }
        // Use a distinct key even if the clock moves backwards or an earlier request was withdrawn before sending.
        Instant queuedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Timestamp latest = db.queryForObject("SELECT MAX(queued_at) FROM ("
                        + "SELECT queued_at FROM exam_delivery WHERE exam_id = ? UNION ALL "
                        + "SELECT queued_at FROM exam_redelivery_request WHERE exam_id = ?) notifications",
                Timestamp.class, examId, examId);
        if (latest != null && !queuedAt.isAfter(latest.toInstant())) {
            queuedAt = latest.toInstant().plus(1, ChronoUnit.MICROS);
        }
        db.update("UPDATE exam_queue SET entered_at = ? WHERE exam_id = ?", Timestamp.from(queuedAt), examId);
        // Copy the queue timestamp in SQL, preserving the notification key across time zones.
        db.update("INSERT INTO exam_redelivery_request(id,previous_delivery_id,exam_id,queued_at,requested_at,requested_by) "
                        + "SELECT ?, ?, exam_id, entered_at, ?, ? FROM exam_queue WHERE exam_id = ?",
                UUID.randomUUID().toString(), deliveryId, Timestamp.from(Instant.now()), username, examId);
        return find(deliveryId);
    }

    private Request find(String deliveryId) {
        return db.query("SELECT * FROM exam_redelivery_request WHERE previous_delivery_id = ?",
                (rs, row) -> new Request(rs.getString("id"), rs.getString("previous_delivery_id"), rs.getString("exam_id"),
                        rs.getTimestamp("queued_at").toInstant(), rs.getTimestamp("requested_at").toInstant(),
                        rs.getString("requested_by")), deliveryId).stream().findFirst().orElse(null);
    }

    public record Request(String id, String previousDeliveryId, String examId, Instant queuedAt,
                          Instant requestedAt, String requestedBy) { }
}
