package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.jobs.ExamMetadataParser.ExamMetadata;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class PdfRepository {
    private static final String SELECT = "SELECT p.*, e.org_id FROM uploaded_pdf p JOIN exam e ON e.id = p.exam_id ";
    private static final String HISTORY = "SELECT p.id, p.username, p.exam_id, e.org_id, p.recording_time, "
            + "v.file_name,v.size_bytes,v.status,v.job_id,v.analysis_type,v.created_at,v.error_message,v.attempt_key, "
            + "v.version_id AS staging_id,v.content_sha256 FROM uploaded_pdf_version v "
            + "JOIN uploaded_pdf p ON p.id = v.pdf_id JOIN exam e ON e.id = p.exam_id ";
    private static final String SCOPE = "p.username = ? AND (? OR e.org_id = ? OR (? IS NULL AND e.org_id IS NULL))";
    private final JdbcTemplate db;
    private final JobRepository jobs;
    private final ExamQueueRepository queue;
    private final TransactionTemplate transaction;

    public PdfRepository(JdbcTemplate db, JobRepository jobs, ExamQueueRepository queue,
                         PlatformTransactionManager transactions) {
        this.db = db; this.jobs = jobs; this.queue = queue; this.transaction = new TransactionTemplate(transactions);
    }

    @Transactional
    public Submission insert(String id, String username, String fileName, long size, String hash, String examId, String orgId,
                       boolean admin, ExamMetadata metadata) {
        String matchedExam = jobs.matchExam(username, examId, orgId, admin, metadata);
        db.queryForObject("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, matchedExam);
        String stem = fileName.substring(0, fileName.length() - 4);
        String stemHash;
        try {
            stemHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stem.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        var existing = db.query(SELECT + "WHERE p.exam_id = ? AND p.username = ? AND p.stem_sha256 = ?",
                this::map, matchedExam, username, stemHash).stream().findFirst();
        if (existing.isPresent() && hash.equals(existing.get().contentSha256())) {
            return new Submission(existing.get().id(), true);
        }
        db.update("UPDATE exam SET completed_at = NULL WHERE id = ?", matchedExam);
        db.update("DELETE FROM exam_queue WHERE exam_id = ?", matchedExam);
        if (existing.isPresent()) {
            var old = existing.get();
            db.update("""
                    INSERT INTO uploaded_pdf_version(version_id,pdf_id,file_name,size_bytes,content_sha256,status,
                        job_id,analysis_type,created_at,archived_at,error_message,attempt_key,retry_at,local_deleted,object_key,object_url)
                    SELECT COALESCE(p.staging_id,p.id),p.id,p.file_name,p.size_bytes,p.content_sha256,p.status,p.job_id,
                        p.analysis_type,p.created_at,?,p.error_message,p.attempt_key,p.retry_at,p.local_deleted,a.object_key,a.object_url
                    FROM uploaded_pdf p LEFT JOIN exam_artifact a ON a.id = p.id WHERE p.id = ?
                    """, Timestamp.from(Instant.now()), old.id());
            db.update("DELETE FROM exam_artifact WHERE id = ?", old.id());
            db.update("UPDATE uploaded_pdf SET file_name = ?,size_bytes = ?,content_sha256 = ?,staging_id = ?, "
                            + "status = 'WAITING_XML',job_id = NULL,analysis_type = NULL,created_at = ?, "
                            + "error_message = NULL,attempt_key = NULL,retry_at = NULL,local_deleted = FALSE WHERE id = ?",
                    fileName, size, hash, id, Timestamp.from(Instant.now()), old.id());
            return new Submission(old.id(), false);
        }
        db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,created_at,content_sha256,staging_id,stem_sha256) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?)", id, username, matchedExam, fileName,
                Timestamp.valueOf(metadata.examTime()), size, "WAITING_XML", Timestamp.from(Instant.now()), hash, id, stemHash);
        return new Submission(id, false);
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

    public List<String> readyVersionIds() {
        return db.queryForList("SELECT v.version_id FROM uploaded_pdf_version v JOIN uploaded_pdf p ON p.id = v.pdf_id "
                + "WHERE v.status IN ('WAITING_XML','RETRY') AND (v.retry_at IS NULL OR v.retry_at <= ?) "
                + "AND EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = p.exam_id "
                + "AND j.recording_time = p.recording_time AND j.analysis_type IS NOT NULL) "
                + "ORDER BY v.created_at LIMIT 100", String.class, Timestamp.from(Instant.now()));
    }

    public Optional<UploadPlan> claim(String id) {
        String examId = db.queryForObject("SELECT exam_id FROM uploaded_pdf WHERE id = ?", String.class, id);
        return withExamLocked(examId, () -> claim(load(id), false));
    }

    public Optional<UploadPlan> claimVersion(String versionId) {
        String examId = db.queryForObject("SELECT p.exam_id FROM uploaded_pdf_version v JOIN uploaded_pdf p ON p.id = v.pdf_id "
                + "WHERE v.version_id = ?", String.class, versionId);
        return withExamLocked(examId, () -> claim(version(versionId), true));
    }

    private Optional<UploadPlan> claim(PdfUpload pdf, boolean history) {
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
        db.update("UPDATE " + (history ? "uploaded_pdf_version" : "uploaded_pdf")
                        + " SET status = 'UPLOADING', job_id = ?, analysis_type = ?, attempt_key = ?, "
                        + "error_message = NULL, retry_at = NULL WHERE " + (history ? "version_id" : "id") + " = ?",
                match.id(), match.type(), key, history ? pdf.stagingId() : pdf.id());
        return Optional.of(new UploadPlan(pdf, match.id(), key));
    }

    public boolean complete(UploadPlan plan, String url) {
        return withExamLocked(plan.pdf().examId(), () -> {
            PdfUpload pdf = load(plan.pdf().id());
            if (!pdf.stagingId().equals(plan.pdf().stagingId())) {
                var version = version(plan.pdf().stagingId());
                if (!matchesPlan(version, plan)) { jobs.queueCleanup(List.of(plan.key())); return false; }
                db.update("UPDATE uploaded_pdf_version SET status = 'STORED',attempt_key = NULL,error_message = NULL, "
                                + "object_key = ?,object_url = ? WHERE version_id = ?", plan.key(), url, version.stagingId());
                return true;
            }
            if (!matchesPlan(pdf, plan)) {
                jobs.queueCleanup(List.of(plan.key()));
                return false;
            }
            db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                            + "VALUES (?,?,?,?,?,?,?,?)", pdf.id(), plan.jobId(), pdf.examId(), "INPUT", pdf.fileName(),
                    plan.key(), url, pdf.sizeBytes());
            db.update("UPDATE uploaded_pdf SET status = 'STORED', attempt_key = NULL, error_message = NULL WHERE id = ?", pdf.id());
            queue.enqueueForDeliveryIfReady(pdf.examId());
            return true;
        });
    }

    public void failed(UploadPlan plan) {
        withExamLocked(plan.pdf().examId(), () -> {
            PdfUpload pdf = load(plan.pdf().id());
            jobs.queueCleanup(List.of(plan.key()));
            if (!pdf.stagingId().equals(plan.pdf().stagingId())) {
                var version = version(plan.pdf().stagingId());
                if (matchesPlan(version, plan)) {
                    db.update("UPDATE uploaded_pdf_version SET status = 'RETRY',attempt_key = NULL,retry_at = ?,error_message = ? "
                                    + "WHERE version_id = ?", Timestamp.from(Instant.now().plusSeconds(30)),
                            "PDF storage failed. The local file is saved and will retry automatically.", version.stagingId());
                }
                return null;
            }
            if ("UPLOADING".equals(pdf.status()) && plan.key().equals(pdf.attemptKey())) {
                db.update("UPDATE uploaded_pdf SET status = 'RETRY', attempt_key = NULL, retry_at = ?, error_message = ? WHERE id = ?",
                        Timestamp.from(Instant.now().plusSeconds(30)), "PDF storage failed. The local file is saved and will retry automatically.", pdf.id());
            }
            return null;
        });
    }

    @Transactional
    public void recoverInterrupted() {
        for (var interrupted : db.query(SELECT + "WHERE p.status = 'UPLOADING'", this::map)) {
            lockExam(interrupted.examId());
            var pdf = load(interrupted.id());
            if (!pdf.status().equals("UPLOADING")) continue;
            if (pdf.attemptKey() != null) jobs.queueCleanup(List.of(pdf.attemptKey()));
            db.update("UPDATE uploaded_pdf SET status = 'RETRY', attempt_key = NULL, retry_at = NULL, error_message = ? WHERE id = ?",
                    "PDF storage was interrupted and will retry automatically.", pdf.id());
        }
        for (var interrupted : db.query(HISTORY + "WHERE v.status = 'UPLOADING'", this::map)) {
            lockExam(interrupted.examId());
            var version = version(interrupted.stagingId());
            if (!version.status().equals("UPLOADING")) continue;
            if (version.attemptKey() != null) jobs.queueCleanup(List.of(version.attemptKey()));
            db.update("UPDATE uploaded_pdf_version SET status = 'RETRY',attempt_key = NULL,retry_at = NULL,error_message = ? "
                    + "WHERE version_id = ?", "PDF storage was interrupted and will retry automatically.", version.stagingId());
        }
    }

    public List<PdfUpload> localCleanup() {
        var files = new ArrayList<>(db.query(SELECT + "WHERE p.status IN ('STORED','DISCARDED') AND p.local_deleted = FALSE LIMIT 100", this::map));
        files.addAll(db.query(HISTORY + "WHERE v.status IN ('STORED','DISCARDED') AND v.local_deleted = FALSE LIMIT 100", this::map));
        return files;
    }

    public void locallyDeleted(String id, String stagingId) {
        db.update("UPDATE uploaded_pdf SET local_deleted = TRUE WHERE id = ? AND COALESCE(staging_id,id) = ?", id, stagingId);
        db.update("UPDATE uploaded_pdf_version SET local_deleted = TRUE WHERE pdf_id = ? AND version_id = ?", id, stagingId);
    }

    public List<PdfVersion> versions(String id) {
        var versions = new ArrayList<>(db.query("SELECT COALESCE(staging_id,id) AS version_id,file_name,size_bytes,status,created_at "
                + "FROM uploaded_pdf WHERE id = ?", (rs, n) -> version(rs, true), id));
        versions.addAll(db.query("SELECT version_id,file_name,size_bytes,status,created_at FROM uploaded_pdf_version WHERE pdf_id = ?",
                (rs, n) -> version(rs, false), id));
        versions.sort(Comparator.comparing(PdfVersion::receivedAt).reversed().thenComparing(PdfVersion::id));
        return versions;
    }

    public Optional<String> versionObjectKey(String id, String versionId) {
        return db.queryForList("SELECT object_key FROM uploaded_pdf_version WHERE pdf_id = ? AND version_id = ? "
                + "AND status = 'STORED' AND object_key IS NOT NULL", String.class, id, versionId).stream().findFirst();
    }

    private PdfVersion version(ResultSet rs, boolean current) throws SQLException {
        return new PdfVersion(rs.getString("version_id"),rs.getString("file_name"),rs.getLong("size_bytes"),
                rs.getString("status"),rs.getTimestamp("created_at").toInstant(),current);
    }

    private boolean matchesPlan(PdfUpload pdf, UploadPlan plan) {
        return "UPLOADING".equals(pdf.status()) && plan.key().equals(pdf.attemptKey()) && plan.jobId().equals(pdf.jobId());
    }

    private PdfUpload version(String versionId) {
        return db.query(HISTORY + "WHERE v.version_id = ?", this::map, versionId).getFirst();
    }

    private PdfUpload load(String id) {
        return db.query(SELECT + "WHERE p.id = ?", this::map, id).getFirst();
    }

    // Lock order matches JobRepository: the exam, then its PDF and job rows.
    private void lockExam(String examId) {
        db.queryForObject("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, examId);
    }

    /**
     * Runs work in a transaction whose first statement takes the exam lock, so its snapshot
     * includes everything committed before the lock was granted. A PDF's exam_id never changes,
     * so callers read it before the transaction starts.
     */
    private <T> T withExamLocked(String examId, java.util.function.Supplier<T> work) {
        return transaction.execute(status -> {
            lockExam(examId);
            return work.get();
        });
    }

    private PdfUpload map(ResultSet rs, int row) throws SQLException {
        return new PdfUpload(rs.getString("id"), rs.getString("username"), rs.getString("exam_id"), rs.getString("org_id"),
                rs.getString("file_name"), rs.getTimestamp("recording_time").toLocalDateTime(), rs.getLong("size_bytes"),
                rs.getString("status"), rs.getString("job_id"), rs.getString("analysis_type"),
                rs.getTimestamp("created_at").toInstant(), rs.getString("error_message"), rs.getString("attempt_key"),
                rs.getString("staging_id") == null ? rs.getString("id") : rs.getString("staging_id"), rs.getString("content_sha256"));
    }

    public record PdfUpload(String id, String username, String examId, String orgId, String fileName,
                            LocalDateTime recordingTime, long sizeBytes, String status, String jobId,
                            String analysisType, Instant createdAt, String errorMessage,
                            @com.fasterxml.jackson.annotation.JsonIgnore String attemptKey,
                            @com.fasterxml.jackson.annotation.JsonIgnore String stagingId,
                            @com.fasterxml.jackson.annotation.JsonIgnore String contentSha256) { }
    public record Submission(String id, boolean reused) { }
    public record PdfVersion(String id, String fileName, long sizeBytes, String status, Instant receivedAt, boolean current) { }
    public record UploadPlan(PdfUpload pdf, String jobId, String key) { }
    private record XmlMatch(String id, String type, String status, String fileName, String objectKey) { }
}
