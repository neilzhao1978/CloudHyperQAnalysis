package com.cib.workflow.jobs;

import com.cib.workflow.jobs.ExamMetadataParser.ExamMetadata;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PdfRepository {
    private static final String SELECT = "SELECT p.*, e.org_id FROM uploaded_pdf p JOIN exam e ON e.id = p.exam_id ";
    private static final String SCOPE = "p.username = ? AND (? OR e.org_id = ? OR (? IS NULL AND e.org_id IS NULL))";
    private final JdbcTemplate db;
    private final JobRepository jobs;
    private final ExamQueueRepository queue;

    public PdfRepository(JdbcTemplate db, JobRepository jobs, ExamQueueRepository queue) {
        this.db = db; this.jobs = jobs; this.queue = queue;
    }

    @Transactional
    public void insert(String id, String username, String fileName, long size, String examId, String orgId,
                       boolean admin, ExamMetadata metadata) {
        String matchedExam = jobs.matchExam(username, examId, orgId, admin, metadata);
        db.update("UPDATE exam SET completed_at = NULL WHERE id = ?", matchedExam);
        db.update("DELETE FROM exam_queue WHERE exam_id = ?", matchedExam);
        db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?)", id, username, matchedExam, fileName,
                Timestamp.valueOf(metadata.examTime()), size, "WAITING_XML", Timestamp.from(Instant.now()));
    }

    public List<PdfUpload> list(String username, String orgId, boolean admin) {
        return db.query(SELECT + "WHERE " + SCOPE + " ORDER BY p.created_at DESC LIMIT 100",
                this::map, username, admin, orgId, orgId);
    }

    public Optional<PdfUpload> find(String id, String username, String orgId, boolean admin) {
        return db.query(SELECT + "WHERE p.id = ? AND " + SCOPE, this::map, id, username, admin, orgId, orgId)
                .stream().findFirst();
    }

    public Set<String> accessibleIds(List<String> ids, String username, String orgId, boolean admin) {
        if (ids.isEmpty()) return Set.of();
        var parameters = new ArrayList<Object>(List.of(username, admin));
        parameters.add(orgId);
        parameters.add(orgId);
        parameters.addAll(ids);
        return Set.copyOf(db.queryForList("SELECT p.id FROM uploaded_pdf p JOIN exam e ON e.id = p.exam_id WHERE "
                + SCOPE + " AND p.id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")",
                String.class, parameters.toArray()));
    }

    public List<String> readyIds() {
        // Waiting PDFs without an XML cannot fill the batch and starve PDFs that can be stored.
        return db.queryForList("SELECT p.id FROM uploaded_pdf p WHERE p.status IN ('WAITING_XML','RETRY') "
                + "AND (p.retry_at IS NULL OR p.retry_at <= ?) AND EXISTS (SELECT 1 FROM analysis_job j "
                + "WHERE j.exam_id = p.exam_id AND j.recording_time = p.recording_time AND j.analysis_type IS NOT NULL) "
                + "ORDER BY p.created_at LIMIT 100", String.class, Timestamp.from(Instant.now()));
    }

    @Transactional
    public Optional<UploadPlan> claim(String id) {
        PdfUpload pdf = lock(id);
        if (!List.of("WAITING_XML", "RETRY").contains(pdf.status())) return Optional.empty();
        String stem = pdf.fileName().substring(0, pdf.fileName().length() - 4);
        var matches = db.query("SELECT j.id, j.analysis_type, j.status, a.file_name, a.object_key FROM analysis_job j "
                        + "LEFT JOIN exam_artifact a ON a.job_id = j.id AND a.kind = 'INPUT' "
                        + "WHERE j.exam_id = ? AND j.recording_time = ? AND j.analysis_type IS NOT NULL "
                        + "ORDER BY j.created_at DESC, j.id DESC", (rs, n) -> new XmlMatch(rs.getString("id"),
                        rs.getString("analysis_type"), rs.getString("status"), rs.getString("file_name"),
                        rs.getString("object_key")), pdf.examId(), Timestamp.valueOf(pdf.recordingTime()));
        // Compare the complete stem exactly; the extension alone is case-insensitive.
        var xml = matches.stream().filter(m -> !m.status().equals("DISCARDED") && m.fileName() != null
                && m.fileName().toLowerCase(java.util.Locale.ROOT).endsWith(".xml")
                && m.fileName().substring(0, m.fileName().length() - 4).equals(stem)).findFirst();
        if (xml.isEmpty()) return Optional.empty();
        XmlMatch match = xml.get();
        String key = match.objectKey().substring(0, match.objectKey().lastIndexOf('/'))
                + "/source-pdfs/" + pdf.id() + "/" + UUID.randomUUID() + ".pdf";
        db.update("UPDATE uploaded_pdf SET status = 'UPLOADING', job_id = ?, analysis_type = ?, attempt_key = ?, "
                        + "error_message = NULL, retry_at = NULL WHERE id = ?", match.id(), match.type(), key, id);
        return Optional.of(new UploadPlan(pdf, match.id(), key));
    }

    @Transactional
    public boolean complete(UploadPlan plan, String url) {
        PdfUpload pdf = lock(plan.pdf().id());
        if (!"UPLOADING".equals(pdf.status()) || !plan.key().equals(pdf.attemptKey())
                || !plan.jobId().equals(pdf.jobId())) {
            jobs.queueCleanup(List.of(plan.key()));
            return false;
        }
        db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                        + "VALUES (?,?,?,?,?,?,?,?)", pdf.id(), plan.jobId(), pdf.examId(), "INPUT", pdf.fileName(),
                plan.key(), url, pdf.sizeBytes());
        db.update("UPDATE uploaded_pdf SET status = 'STORED', attempt_key = NULL, error_message = NULL WHERE id = ?", pdf.id());
        queue.enqueueIfReady(pdf.examId());
        return true;
    }

    @Transactional
    public void failed(UploadPlan plan) {
        PdfUpload pdf = lock(plan.pdf().id());
        jobs.queueCleanup(List.of(plan.key()));
        if ("UPLOADING".equals(pdf.status()) && plan.key().equals(pdf.attemptKey())) {
            db.update("UPDATE uploaded_pdf SET status = 'RETRY', attempt_key = NULL, retry_at = ?, error_message = ? WHERE id = ?",
                    Timestamp.from(Instant.now().plusSeconds(30)), "PDF storage failed. The local file is saved and will retry automatically.", pdf.id());
        }
    }

    @Transactional
    public void recoverInterrupted() {
        for (var interrupted : db.query(SELECT + "WHERE p.status = 'UPLOADING'", this::map)) {
            var pdf = lock(interrupted.id());
            if (!pdf.status().equals("UPLOADING")) continue;
            if (pdf.attemptKey() != null) jobs.queueCleanup(List.of(pdf.attemptKey()));
            db.update("UPDATE uploaded_pdf SET status = 'RETRY', attempt_key = NULL, retry_at = NULL, error_message = ? WHERE id = ?",
                    "PDF storage was interrupted and will retry automatically.", pdf.id());
        }
    }

    public List<PdfUpload> localCleanup() {
        return db.query(SELECT + "WHERE p.status IN ('STORED','DISCARDED') AND p.local_deleted = FALSE LIMIT 100", this::map);
    }

    public void locallyDeleted(String id) { db.update("UPDATE uploaded_pdf SET local_deleted = TRUE WHERE id = ?", id); }

    private PdfUpload lock(String id) {
        db.queryForObject("SELECT e.id FROM exam e JOIN uploaded_pdf p ON p.exam_id = e.id WHERE p.id = ? FOR UPDATE", String.class, id);
        return db.query(SELECT + "WHERE p.id = ?", this::map, id).getFirst();
    }

    private PdfUpload map(ResultSet rs, int row) throws SQLException {
        return new PdfUpload(rs.getString("id"), rs.getString("username"), rs.getString("exam_id"), rs.getString("org_id"),
                rs.getString("file_name"), rs.getTimestamp("recording_time").toLocalDateTime(), rs.getLong("size_bytes"),
                rs.getString("status"), rs.getString("job_id"), rs.getString("analysis_type"),
                rs.getTimestamp("created_at").toInstant(), rs.getString("error_message"), rs.getString("attempt_key"));
    }

    public record PdfUpload(String id, String username, String examId, String orgId, String fileName,
                            LocalDateTime recordingTime, long sizeBytes, String status, String jobId,
                            String analysisType, Instant createdAt, String errorMessage,
                            @com.fasterxml.jackson.annotation.JsonIgnore String attemptKey) { }
    public record UploadPlan(PdfUpload pdf, String jobId, String key) { }
    private record XmlMatch(String id, String type, String status, String fileName, String objectKey) { }
}
