package com.cib.hyperqcloud.jobs;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ExamQueueRepository {
    private final JdbcTemplate db;

    public ExamQueueRepository(JdbcTemplate db) { this.db = db; }

    // Called on artifact completion or an explicit administrator redelivery request, in the caller's transaction.
    // Periodic scanning would put already-consumed exams back into the queue without a new upload.
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean enqueueIfReady(String examId) {
        // Historical migrations also call this before the delivery tables exist.
        return enqueueIfReady(examId, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean enqueueForDeliveryIfReady(String examId) {
        return enqueueIfReady(examId, true);
    }

    private boolean enqueueIfReady(String examId, boolean ensureNewNotification) {
        String type = db.queryForObject("SELECT type FROM exam WHERE id = ? FOR UPDATE", String.class, examId);
        boolean ready;
        if ("CCT".equals(type)) {
            ready = db.queryForObject("""
                    SELECT COUNT(*) FROM exam e WHERE e.id = ?
                      AND (SELECT COUNT(*) FROM analysis_job j WHERE j.exam_id = e.id) = 1
                      AND EXISTS (
                          SELECT 1 FROM analysis_job j
                          JOIN exam_artifact a ON a.job_id = j.id AND a.exam_id = e.id
                          WHERE j.exam_id = e.id AND j.status = 'SUCCEEDED' AND j.analysis_type = 'CCT'
                            AND a.kind = 'INPUT' AND LOWER(a.file_name) LIKE '%.xls' AND a.size_bytes > 0
                      )
                    """, Integer.class, examId) == 1;
        } else if ("SZY".equals(type)) {
            ready = db.queryForObject("""
                    SELECT COUNT(*) FROM exam e WHERE e.id = ?
                      AND (SELECT COUNT(*) FROM analysis_job j WHERE j.exam_id = e.id) = 1
                      AND EXISTS (
                          SELECT 1 FROM analysis_job j
                          JOIN exam_artifact a ON a.job_id = j.id AND a.exam_id = e.id
                          WHERE j.exam_id = e.id AND j.status = 'SUCCEEDED' AND j.analysis_type = 'SZY'
                            AND a.kind = 'INPUT' AND LOWER(a.file_name) LIKE '%.pdf' AND a.size_bytes > 0
                      )
                    """, Integer.class, examId) == 1;
        } else if ("Rest".equals(type) || "Stress".equals(type)) {
            ready = db.queryForObject("""
                    SELECT COUNT(*) FROM exam e WHERE e.id = ?
                      AND (SELECT COUNT(*) FROM analysis_job j WHERE j.exam_id = e.id) = 1
                      AND NOT EXISTS (
                          SELECT 1 FROM analysis_job j WHERE j.exam_id = e.id
                            AND (j.status <> 'SUCCEEDED' OR j.analysis_type IS NULL OR j.analysis_type NOT IN ('REST', 'STRESS')
                              OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
                                  AND a.kind = 'INPUT' AND LOWER(a.file_name) LIKE '%.xml' AND a.size_bytes > 0)
                              OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
                                  AND a.kind = 'OUTPUT' AND RIGHT(LOWER(a.file_name), 4) = '_bsp' AND a.size_bytes > 0)
                              OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
                                  AND a.kind = 'OUTPUT' AND LOWER(a.file_name) LIKE '%.pdf' AND a.size_bytes > 0)
                              OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
                                  AND a.kind = 'OUTPUT' AND LOWER(a.file_name) LIKE '%.xlsx' AND a.size_bytes > 0)
                              OR NOT EXISTS (SELECT 1 FROM uploaded_pdf p JOIN exam_artifact a ON a.id = p.id
                                  WHERE p.job_id = j.id AND p.exam_id = e.id AND p.status = 'STORED'
                                    AND p.analysis_type = j.analysis_type AND p.recording_time = j.recording_time
                                    AND a.job_id = j.id AND a.exam_id = e.id AND a.kind = 'INPUT'
                                    AND LOWER(a.file_name) LIKE '%.pdf' AND a.size_bytes > 0))
                      )
                      AND NOT EXISTS (SELECT 1 FROM uploaded_pdf p WHERE p.exam_id = e.id
                          AND p.status NOT IN ('STORED', 'DISCARDED'))
                    """, Integer.class, examId) == 1;
        } else {
            return false;
        }
        if (!ready) return false;
        db.update("UPDATE exam SET completed_at = COALESCE(completed_at, ?) WHERE id = ?", Timestamp.from(Instant.now()), examId);
        // Every writer of this exam's queue row holds the exam lock taken above, so no locking read is needed.
        // A locking read of a missing row takes a gap lock, and two exams queued at once then deadlock on their
        // inserts. An UPDATE that finds no row (for example after an external delete) falls through to INSERT.
        boolean present = db.queryForObject("SELECT COUNT(*) FROM exam_queue WHERE exam_id = ?", Integer.class, examId) > 0
                && db.update("UPDATE exam_queue SET type = ? WHERE exam_id = ?", type, examId) == 1;
        if (!present) {
            Instant enteredAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Timestamp latest = !ensureNewNotification ? null : db.queryForObject("SELECT MAX(queued_at) FROM ("
                            + "SELECT queued_at FROM exam_delivery WHERE exam_id = ? UNION ALL "
                            + "SELECT queued_at FROM exam_redelivery_request WHERE exam_id = ?) notifications",
                    Timestamp.class, examId, examId);
            if (latest != null && !enteredAt.isAfter(latest.toInstant())) {
                enteredAt = latest.toInstant().plus(1, ChronoUnit.MICROS);
            }
            db.update("INSERT INTO exam_queue(exam_id,type,entered_at) VALUES (?,?,?)",
                    examId, type, Timestamp.from(enteredAt));
        }
        return true;
    }
}
