package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.jobs.ExamMetadataParser.ExamMetadata;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class JobRepository {
    public static final int MAX_ATTEMPTS = 4; // Initial attempt plus three automatic retries.
    public static final int EXAM_PAGE_SIZE = 20;
    private static final String ORG_SCOPE = "(? OR e.org_id = ? OR (? IS NULL AND e.org_id IS NULL))";
    private static final String EXAM_OWNER = "(e.username = ? OR EXISTS "
            + "(SELECT 1 FROM analysis_job owned WHERE owned.exam_id = e.id AND owned.username = ?) OR EXISTS "
            + "(SELECT 1 FROM uploaded_pdf owned WHERE owned.exam_id = e.id AND owned.username = ?))";
    private static final String CURRENT_EXAM = "NOT EXISTS (SELECT 1 FROM analysis_job j "
            + "WHERE j.exam_id = e.id AND j.status = 'DISCARDED')";
    private final JdbcTemplate db;
    private final ExamQueueRepository queue;
    private final TransactionTemplate transaction;
    public JobRepository(JdbcTemplate db, ExamQueueRepository queue, PlatformTransactionManager transactions) {
        this.db = db; this.queue = queue; this.transaction = new TransactionTemplate(transactions);
    }

    @Transactional
    public String insert(String id, String username, String originalName, AnalysisType type, AnalysisType detected,
                         String requestedExamId, String orgId, boolean admin, ExamMetadata metadata,
                         StoredArtifact inputArtifact, String fingerprint) {
        String examId = matchExam(username, requestedExamId, orgId, admin, metadata, false);
        db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at,exam_id,recording_time,input_fingerprint) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?)", id, username, originalName, type.name(), detected.name(), "QUEUED",
                Timestamp.from(Instant.now()), examId, sqlTime(metadata.examTime()), fingerprint);
        db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                        + "VALUES (?,?,?,?,?,?,?,?)", UUID.randomUUID().toString(), id, examId, "INPUT",
                inputArtifact.fileName(), inputArtifact.objectKey(), inputArtifact.objectUrl(), inputArtifact.sizeBytes());
        refreshExamType(examId);
        return examId;
    }

    @Transactional
    public String insertCct(String id, String username, String originalName, String orgId, ExamMetadata metadata,
                            StoredArtifact inputArtifact, String fingerprint) {
        return insertDirectExam(id, username, originalName, orgId, AnalysisType.CCT, "CCT", metadata, inputArtifact, fingerprint);
    }

    @Transactional
    public String insertSzy(String id, String username, String originalName, String orgId, ExamMetadata metadata,
                            StoredArtifact inputArtifact, String fingerprint) {
        return insertDirectExam(id, username, originalName, orgId, AnalysisType.SZY, "SZY", metadata, inputArtifact, fingerprint);
    }

    private String insertDirectExam(String id, String username, String originalName, String orgId,
                                    AnalysisType analysisType, String examType, ExamMetadata metadata,
                                    StoredArtifact inputArtifact, String fingerprint) {
        if (orgId == null || orgId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Select an organization for the exam.");
        }
        if (db.queryForList("SELECT id FROM organization WHERE id = ? FOR UPDATE", String.class, orgId).isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Select a valid organization.");
        }
        Timestamp now = Timestamp.from(Instant.now());
        String examId = UUID.randomUUID().toString();
        db.update("INSERT INTO exam(id,username,org_id,patient_id,patient_name,birth_date,sex,exam_time,age_years,created_at,exam_date,type,recording_stem,completed_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", examId, username, orgId, metadata.patientId(), metadata.patientName(),
                sqlDate(metadata.birthDate()), metadata.sex(), sqlTime(metadata.examTime()), metadata.ageYears(),
                now, sqlDate(metadata.examTime().toLocalDate()), examType, metadata.recordingStem(), now);
        db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at,finished_at,exam_id,recording_time,input_fingerprint) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?)", id, username, originalName, analysisType.name(), analysisType.name(),
                "SUCCEEDED", now, now, examId, sqlTime(metadata.examTime()), fingerprint);
        db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                        + "VALUES (?,?,?,?,?,?,?,?)", UUID.randomUUID().toString(), id, examId, "INPUT",
                inputArtifact.fileName(), inputArtifact.objectKey(), inputArtifact.objectUrl(), inputArtifact.sizeBytes());
        queue.enqueueForDeliveryIfReady(examId);
        return examId;
    }

    // PDFs may match an existing XML exam; an XML may only fill a PDF-only placeholder.
    String matchExam(String username, String requestedExamId, String orgId, boolean admin, ExamMetadata metadata) {
        return matchExam(username, requestedExamId, orgId, admin, metadata, true);
    }

    private String matchExam(String username, String requestedExamId, String orgId, boolean admin,
                             ExamMetadata metadata, boolean sourcePdf) {
        if (orgId == null || orgId.isBlank()) throw new ApiException(HttpStatus.BAD_REQUEST, "Select an organization for the exam.");
        // Lock the organization so PDF-first and XML-first arrivals cannot create competing placeholders.
        if (db.queryForList("SELECT id FROM organization WHERE id = ? FOR UPDATE", String.class, orgId).isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Select a valid organization.");
        }
        String stem = metadata.recordingStem();
        Exam selected = null;
        if (requestedExamId != null && !requestedExamId.isBlank()) {
            validateExam(requestedExamId, username, orgId, admin, metadata);
            selected = findExam(requestedExamId, username, orgId, admin).orElseThrow();
            if (!sourcePdf && hasXml(selected.id())) throw new ApiException(HttpStatus.BAD_REQUEST,
                    "This exam already has an XML recording. Upload the XML without selecting an existing exam.");
        } else {
            selected = db.query("SELECT e.* FROM exam e WHERE e.org_id = ? AND e.recording_stem = ? "
                            + "AND NOT EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = e.id AND j.status = 'DISCARDED') "
                            + "ORDER BY e.created_at DESC, e.id DESC FOR UPDATE", this::mapExam, orgId, stem).stream()
                    .filter(exam -> Objects.equals(exam.recordingStem(), stem))
                    .filter(exam -> sourcePdf || !hasXml(exam.id())).findFirst().orElse(null);
        }
        if (selected != null) return selected.id();
        String examId = UUID.randomUUID().toString();
        db.update("INSERT INTO exam(id,username,org_id,patient_id,patient_name,birth_date,sex,exam_time,age_years,created_at,exam_date,recording_stem) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", examId, username, orgId, metadata.patientId(), metadata.patientName(),
                sqlDate(metadata.birthDate()), metadata.sex(), sqlTime(metadata.examTime()), metadata.ageYears(),
                Timestamp.from(Instant.now()), sqlDate(metadata.examTime().toLocalDate()), stem);
        return examId;
    }

    private boolean hasXml(String examId) {
        return db.queryForObject("SELECT COUNT(*) FROM analysis_job WHERE exam_id = ?", Integer.class, examId) != 0;
    }

    public void validateExam(String id, String username, String orgId, boolean admin, ExamMetadata metadata) {
        if (id == null || id.isBlank()) return;
        var exam = findExam(id, username, orgId, admin)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Exam not found."));
        if (!Objects.equals(exam.orgId(), orgId) || !Objects.equals(exam.recordingStem(), metadata.recordingStem())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The exam must have the same organization and complete recording filename.");
        }
    }

    public Optional<Job> duplicate(String username, String orgId, String fingerprint) {
        return db.query("SELECT j.* FROM analysis_job j JOIN exam e ON e.id = j.exam_id "
                        + "WHERE j.username = ? AND e.org_id = ? AND j.input_fingerprint = ? "
                        + "AND j.status <> 'DISCARDED' ORDER BY j.created_at DESC, j.id DESC LIMIT 1",
                this::mapJob, username, orgId, fingerprint).stream().findFirst();
    }

    private void refreshExamType(String examId) {
        var types = db.queryForList("SELECT analysis_type FROM analysis_job WHERE exam_id = ?", String.class, examId);
        String type = types.contains("STRESS") ? "Stress"
                : types.contains("REST") ? "Rest"
                : types.contains("CCT") ? "CCT"
                : types.contains("SZY") ? "SZY" : null;
        db.update("UPDATE exam SET type = ? WHERE id = ?", type, examId);
    }

    public List<Exam> exams(String username, String orgId, boolean admin) {
        return db.query("SELECT e.* FROM exam e WHERE " + EXAM_OWNER + " AND " + ORG_SCOPE
                + " AND " + CURRENT_EXAM + " ORDER BY e.created_at DESC LIMIT 100", this::mapExam, username, username, username, admin, orgId, orgId);
    }
    public List<Exam> recentExams(String username, String orgId, boolean admin) {
        return examPage(username, orgId, admin, 0);
    }
    // Admins can monitor every exam, as in the delivery overview. Recording and
    // artifact reads still use the uploader's authorization below.
    public List<Exam> examPage(String username, String orgId, boolean admin, int page) {
        return examPage(username, orgId, admin, page, EXAM_PAGE_SIZE);
    }
    public List<Exam> examPage(String username, String orgId, boolean admin, int page, int size) {
        return examPage(username, orgId, admin, ExamFilter.NONE, page, size);
    }
    public List<Exam> examPage(String username, String orgId, boolean admin, ExamFilter filter, int page, int size) {
        var parameters = new ArrayList<Object>();
        String where = visibleExams(username, orgId, admin, filter, parameters);
        parameters.add(size);
        parameters.add((long) page * size);
        return db.query("SELECT e.* FROM exam e WHERE " + where
                + " ORDER BY e.exam_time DESC, e.created_at DESC, e.id DESC LIMIT ? OFFSET ?",
                this::mapExam, parameters.toArray());
    }
    public long examCount(String username, String orgId, boolean admin) {
        return examCount(username, orgId, admin, ExamFilter.NONE);
    }
    public long examCount(String username, String orgId, boolean admin, ExamFilter filter) {
        var parameters = new ArrayList<Object>();
        String where = visibleExams(username, orgId, admin, filter, parameters);
        return db.queryForObject("SELECT COUNT(*) FROM exam e WHERE " + where, Long.class, parameters.toArray());
    }
    // Exam history search. Every condition is optional and they combine with AND.
    // The keyword matches patient name, patient ID or organization name as a
    // case-insensitive substring; dates are inclusive calendar days of exam_time.
    private String visibleExams(String username, String orgId, boolean admin, ExamFilter filter, List<Object> parameters) {
        var where = new StringBuilder("(? OR " + EXAM_OWNER + ") AND " + ORG_SCOPE + " AND " + CURRENT_EXAM);
        parameters.addAll(List.of(admin, username, username, username, admin));
        parameters.add(orgId);
        parameters.add(orgId);
        if (filter.keyword() != null) {
            String like = "%" + filter.keyword().toLowerCase(java.util.Locale.ROOT)
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            where.append(" AND (LOWER(e.patient_name) LIKE ? ESCAPE '!' OR LOWER(e.patient_id) LIKE ? ESCAPE '!'"
                    + " OR EXISTS (SELECT 1 FROM organization o WHERE o.id = e.org_id AND LOWER(o.name) LIKE ? ESCAPE '!'))");
            parameters.addAll(List.of(like, like, like));
        }
        if (filter.orgId() != null) {
            where.append(" AND e.org_id = ?");
            parameters.add(filter.orgId());
        }
        if (filter.from() != null) {
            where.append(" AND e.exam_time >= ?");
            parameters.add(Timestamp.valueOf(filter.from().atStartOfDay()));
        }
        if (filter.to() != null) {
            where.append(" AND e.exam_time < ?");
            parameters.add(Timestamp.valueOf(filter.to().plusDays(1).atStartOfDay()));
        }
        if (filter.type() != null) {
            where.append(" AND e.type = ?");
            parameters.add(filter.type());
        }
        return where.toString();
    }
    public List<Job> recordingsForExams(List<String> examIds, String username, String orgId, boolean admin) {
        if (examIds.isEmpty()) return List.of();
        var parameters = new ArrayList<Object>(List.of(username, admin));
        parameters.add(orgId);
        parameters.add(orgId);
        parameters.addAll(examIds);
        return db.query("SELECT j.* FROM analysis_job j JOIN exam e ON e.id = j.exam_id "
                        + "WHERE j.username = ? AND " + ORG_SCOPE + " AND j.status <> 'DISCARDED' "
                        + "AND j.exam_id IN (" + placeholders(examIds.size()) + ") "
                        + "ORDER BY j.analysis_type, j.recording_time, j.created_at",
                this::mapJob, parameters.toArray());
    }
    public Map<String, List<Artifact>> artifactsForJobs(List<String> jobIds) {
        if (jobIds.isEmpty()) return Map.of();
        return db.query("SELECT * FROM exam_artifact WHERE job_id IN (" + placeholders(jobIds.size())
                        + ") ORDER BY kind, file_name", (rs, n) -> Map.entry(rs.getString("job_id"), mapArtifact(rs, n)),
                jobIds.toArray()).stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }
    private String placeholders(int count) { return String.join(",", Collections.nCopies(count, "?")); }
    public Optional<Exam> findExam(String id, String username, String orgId, boolean admin) {
        return db.query("SELECT e.* FROM exam e WHERE e.id = ? AND " + EXAM_OWNER + " AND " + ORG_SCOPE,
                this::mapExam, id, username, username, username, admin, orgId, orgId).stream().findFirst();
    }
    public long pending() {
        return db.queryForObject("SELECT COUNT(*) FROM analysis_job WHERE status IN ('QUEUED','RUNNING','RETRY')", Long.class);
    }
    public List<Job> list(String username, String orgId, boolean admin) {
        return db.query("SELECT j.* FROM analysis_job j JOIN exam e ON e.id = j.exam_id "
                        + "WHERE j.username = ? AND " + ORG_SCOPE + " ORDER BY j.created_at DESC LIMIT 100",
                this::mapJob, username, admin, orgId, orgId);
    }
    public Optional<Job> find(String id, String username, String orgId, boolean admin) {
        return db.query("SELECT j.* FROM analysis_job j JOIN exam e ON e.id = j.exam_id "
                        + "WHERE j.id = ? AND j.username = ? AND " + ORG_SCOPE,
                this::mapJob, id, username, admin, orgId, orgId).stream().findFirst();
    }
    @Transactional
    public Optional<Job> claimNext() {
        var jobs = db.query("SELECT * FROM analysis_job WHERE status IN ('QUEUED','RETRY') "
                + "AND (retry_at IS NULL OR retry_at <= ?) ORDER BY created_at, id LIMIT 1", this::mapJob, Timestamp.from(Instant.now()));
        if (jobs.isEmpty()) return Optional.empty();
        Job job = jobs.getFirst();
        lockExam(job.examId());
        return db.update("UPDATE analysis_job SET status = 'RUNNING', attempt_count = attempt_count + 1, retry_at = NULL "
                + "WHERE id = ? AND status IN ('QUEUED','RETRY')", job.id()) == 1
                ? db.query("SELECT * FROM analysis_job WHERE id = ?", this::mapJob, job.id()).stream().findFirst() : Optional.empty();
    }
    @Transactional
    public void interruptedJobs() {
        for (String id : db.queryForList("SELECT id FROM analysis_job WHERE status = 'RUNNING'", String.class)) {
            fail(id, "Processing was interrupted by a service restart.");
        }
    }
    public boolean detected(String id, AnalysisType type) {
        return withExamLocked(id, examId -> {
            if (db.update("UPDATE analysis_job SET analysis_type = ? WHERE id = ? AND status = 'RUNNING'", type.name(), id) == 0) {
                return false;
            }
            refreshExamType(examId);
            return true;
        });
    }
    public boolean complete(String id, List<StoredArtifact> artifacts) {
        return withExamLocked(id, examId -> publish(id, examId, artifacts));
    }
    private boolean publish(String id, String examId, List<StoredArtifact> artifacts) {
        if (!isRunning(id)) return false;
        // Publish one current result set atomically; failed attempts keep the previous files.
        queueCleanup(db.queryForList("SELECT object_key FROM exam_artifact WHERE job_id = ? AND kind = 'OUTPUT'", String.class, id));
        db.update("DELETE FROM exam_artifact WHERE job_id = ? AND kind = 'OUTPUT'", id);
        for (var artifact : artifacts) {
            db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                            + "VALUES (?,?,?,?,?,?,?,?)", UUID.randomUUID().toString(), id, examId, "OUTPUT",
                    artifact.fileName(), artifact.objectKey(), artifact.objectUrl(), artifact.sizeBytes());
        }
        db.update("UPDATE analysis_job SET status = 'SUCCEEDED', finished_at = ?, error_message = NULL, retry_at = NULL WHERE id = ?", Timestamp.from(Instant.now()), id);
        queue.enqueueForDeliveryIfReady(examId);
        return true;
    }
    /**
     * Runs work in a transaction that holds the job's exam lock. Every transaction locks the exam
     * before its job or PDF rows: inserting an artifact or linking a PDF takes a shared foreign-key
     * lock on the job row, so locking the job first deadlocks with the source-PDF store. A job's
     * exam_id never changes, so it is read before the transaction starts; a plain read inside it
     * would fix the snapshot before the lock is held and hide work committed while waiting.
     */
    private <T> T withExamLocked(String jobId, java.util.function.Function<String, T> work) {
        String examId = db.queryForObject("SELECT exam_id FROM analysis_job WHERE id = ?", String.class, jobId);
        return transaction.execute(status -> {
            lockExam(examId);
            return work.apply(examId);
        });
    }
    private void lockExam(String examId) {
        db.queryForObject("SELECT id FROM exam WHERE id = ? FOR UPDATE", String.class, examId);
    }
    public boolean isRunning(String id) {
        return db.queryForObject("SELECT COUNT(*) FROM analysis_job WHERE id = ? AND status = 'RUNNING'", Long.class, id) == 1;
    }
    public void recordAnalysisDuration(String id, long durationMs) {
        db.update("UPDATE analysis_job SET analysis_duration_ms = COALESCE(analysis_duration_ms, 0) + ? WHERE id = ?", durationMs, id);
    }
    public void fail(String id, String reason) {
        withExamLocked(id, examId -> {
            int attempts = db.queryForObject("SELECT attempt_count FROM analysis_job WHERE id = ?", Integer.class, id);
            boolean retry = attempts < MAX_ATTEMPTS;
            db.update("UPDATE analysis_job SET status = ?, finished_at = ?, retry_at = ?, error_message = ? WHERE id = ? "
                            + "AND status IN ('QUEUED', 'RUNNING')", retry ? "RETRY" : "FAILED",
                    retry ? null : Timestamp.from(Instant.now()), retry ? Timestamp.from(Instant.now().plusSeconds(30)) : null,
                    reason.substring(0, Math.min(reason.length(), 1000)), id);
            return null;
        });
    }
    public void retry(String id) {
        withExamLocked(id, examId -> {
            String status = db.queryForObject("SELECT status FROM analysis_job WHERE id = ?", String.class, id);
            if (List.of("QUEUED", "RUNNING", "RETRY").contains(status)) return null;
            if (!status.equals("FAILED")) throw new ApiException(HttpStatus.CONFLICT, "Only failed recordings can be retried.");
            db.update("UPDATE analysis_job SET status = 'QUEUED', attempt_count = 0, retry_at = NULL, "
                    + "finished_at = NULL, error_message = NULL, analysis_duration_ms = NULL WHERE id = ?", id);
            return null;
        });
    }
    public List<CleanupArtifact> pendingCleanup() {
        return db.query("SELECT id, object_key FROM artifact_cleanup LIMIT 100",
                (rs, n) -> new CleanupArtifact(rs.getString("id"), rs.getString("object_key")));
    }
    public boolean matchesFingerprint(String id, String fingerprint) {
        return db.queryForObject("SELECT COUNT(*) FROM analysis_job WHERE id = ? AND input_fingerprint = ?",
                Integer.class, id, fingerprint) == 1;
    }
    public void reanalyze(String id) {
        withExamLocked(id, examId -> {
            String status = db.queryForObject("SELECT status FROM analysis_job WHERE id = ?", String.class, id);
            if (List.of("QUEUED", "RUNNING", "RETRY").contains(status)) return null;
            if (!List.of("SUCCEEDED", "FAILED").contains(status)) {
                throw new ApiException(HttpStatus.CONFLICT, "Only completed or failed recordings can be reanalyzed.");
            }
            db.update("DELETE FROM exam_queue WHERE exam_id = ?", examId);
            db.update("UPDATE exam SET completed_at = NULL WHERE id = ?", examId);
            db.update("UPDATE analysis_job SET status = 'QUEUED', attempt_count = 0, retry_at = NULL, "
                    + "finished_at = NULL, error_message = NULL, analysis_duration_ms = NULL WHERE id = ?", id);
            return null;
        });
    }
    public void cleaned(String id) { db.update("DELETE FROM artifact_cleanup WHERE id = ?", id); }
    public Optional<String> packageKey(String id) {
        return db.queryForList("SELECT package_object_key FROM analysis_job WHERE id = ? AND package_object_key IS NOT NULL",
                String.class, id).stream().findFirst();
    }
    public Map<String, String> packageKeys(List<String> jobIds) {
        if (jobIds.isEmpty()) return Map.of();
        return db.query("SELECT id, package_object_key FROM analysis_job WHERE package_object_key IS NOT NULL AND id IN ("
                        + placeholders(jobIds.size()) + ")", (rs, n) -> Map.entry(rs.getString("id"), rs.getString("package_object_key")),
                jobIds.toArray()).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }
    public void setPackageKey(String id, String key) {
        db.update("UPDATE analysis_job SET package_object_key = ? WHERE id = ?", key, id);
    }
    public Optional<LocalState> localState(String id) {
        return db.query("SELECT status, finished_at, package_object_key FROM analysis_job WHERE id = ?", (rs, n) -> {
            Timestamp finished = rs.getTimestamp("finished_at");
            return new LocalState(rs.getString("status"), finished == null ? null : finished.toInstant(),
                    rs.getString("package_object_key"));
        }, id).stream().findFirst();
    }
    /** What work-directory cleanup needs to know about a job. */
    public record LocalState(String status, Instant finishedAt, String packageKey) { }
    @Transactional
    public void queueCleanup(List<String> keys) {
        for (String key : keys) {
            db.update("INSERT INTO artifact_cleanup(id, object_key) VALUES (?,?)", UUID.randomUUID().toString(), key);
        }
    }
    public List<Artifact> artifacts(String jobId) {
        return db.query("SELECT * FROM exam_artifact WHERE job_id = ? ORDER BY kind, file_name", this::mapArtifact, jobId);
    }
    private Artifact mapArtifact(ResultSet rs, int row) throws SQLException {
        return new Artifact(rs.getString("id"), rs.getString("file_name"), rs.getString("object_key"),
                rs.getString("object_url"), rs.getLong("size_bytes"), rs.getString("exam_id"), rs.getString("kind"));
    }
    private Job mapJob(ResultSet rs, int row) throws SQLException {
        Timestamp finished = rs.getTimestamp("finished_at");
        Timestamp recordingTime = rs.getTimestamp("recording_time");
        return new Job(rs.getString("id"), rs.getString("username"), rs.getString("original_name"),
                AnalysisType.valueOf(rs.getString("requested_type")), rs.getString("analysis_type"),
                rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                finished == null ? null : finished.toInstant(), rs.getString("error_message"), rs.getString("exam_id"),
                recordingTime == null ? null : recordingTime.toLocalDateTime(),
                rs.getObject("analysis_duration_ms", Long.class), rs.getInt("attempt_count"),
                rs.getTimestamp("retry_at") == null ? null : rs.getTimestamp("retry_at").toInstant());
    }
    private Exam mapExam(ResultSet rs, int row) throws SQLException {
        var birthDate = rs.getDate("birth_date");
        var examTime = rs.getTimestamp("exam_time");
        Integer ageYears = rs.getObject("age_years", Integer.class);
        var examDate = rs.getDate("exam_date");
        String type = rs.getString("type");
        return new Exam(rs.getString("id"), rs.getString("org_id"),
                rs.getString("patient_id"), rs.getString("patient_name"),
                birthDate == null ? null : birthDate.toLocalDate(), rs.getString("sex"),
                examTime == null ? null : examTime.toLocalDateTime(), ageYears,
                "Stress".equals(type) || "both".equals(type), "Rest".equals(type) || "both".equals(type),
                examDate == null ? null : examDate.toLocalDate(), type, rs.getString("recording_stem"),
                rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant());
    }
    private java.sql.Date sqlDate(LocalDate value) { return value == null ? null : java.sql.Date.valueOf(value); }
    private Timestamp sqlTime(LocalDateTime value) { return value == null ? null : Timestamp.valueOf(value); }
    public record Job(String id, String username, String originalName, AnalysisType requestedType,
                      String analysisType, String status, Instant createdAt, Instant finishedAt, String errorMessage,
                      String examId, LocalDateTime recordingTime, Long analysisDurationMs, int attemptCount, Instant retryAt) { }
    public record Exam(String id, String orgId, String patientId, String patientName, LocalDate birthDate, String sex,
                       LocalDateTime examTime, Integer ageYears, boolean hasStress, boolean hasRest,
                       LocalDate examDate, String type, String recordingStem, Instant completedAt) { }
    /** Optional exam history search; null fields are not applied. {@code type} is the stored "Stress"/"Rest". */
    public record ExamFilter(String keyword, String orgId, LocalDate from, LocalDate to, String type) {
        public static final ExamFilter NONE = new ExamFilter(null, null, null, null, null);
    }
    public record CleanupArtifact(String id, String objectKey) { }
    public record StoredArtifact(String fileName, String objectKey, String objectUrl, long sizeBytes) { }
    public record Artifact(String id, String fileName, String objectKey, String objectUrl, long sizeBytes,
                           String examId, String kind) { }
}
