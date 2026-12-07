package db.migration;

import com.cib.hyperqcloud.jobs.ExamMetadataParser;
import com.cib.hyperqcloud.jobs.ExamQueueRepository;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

public class V16__One_xml_per_exam extends BaseJavaMigration {
    @Override
    public void migrate(Context context) {
        var db = new JdbcTemplate(new SingleConnectionDataSource(context.getConnection(), true));
        var queue = new ExamQueueRepository(db);
        for (var original : db.queryForList("SELECT * FROM exam ORDER BY created_at, id")) {
            String originalId = original.get("id").toString();
            var jobs = db.queryForList("SELECT j.*, (SELECT a.file_name FROM exam_artifact a WHERE a.job_id = j.id "
                    + "AND a.kind = 'INPUT' AND LOWER(a.file_name) LIKE '%.xml' LIMIT 1) AS xml_name "
                    + "FROM analysis_job j WHERE j.exam_id = ? ORDER BY CASE WHEN status = 'DISCARDED' THEN 1 ELSE 0 END, created_at, id", originalId);
            var pdfs = db.queryForList("SELECT * FROM uploaded_pdf WHERE exam_id = ? ORDER BY created_at, id", originalId);
            var oldQueue = db.queryForList("SELECT entered_at FROM exam_queue WHERE exam_id = ?", Timestamp.class, originalId);
            var jobExams = new LinkedHashMap<String, String>();
            var stemExams = new LinkedHashMap<String, String>();
            var examIds = new ArrayList<String>();
            for (var job : jobs) {
                String jobId = job.get("id").toString();
                String examId = examIds.isEmpty() ? originalId : UUID.randomUUID().toString();
                if (!examId.equals(originalId)) cloneExam(db, originalId, examId);
                String xml = (String) job.get("xml_name");
                if (xml == null) {
                    String archive = (String) job.get("original_name");
                    if (archive.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) xml = archive.substring(0, archive.length() - 4) + ".xml";
                }
                String stem = setRecording(db, examId, xml, (String) job.get("username"), (String) job.get("analysis_type"));
                if (stem == null && job.get("recording_time") != null) {
                    db.update("UPDATE exam SET exam_time = (SELECT recording_time FROM analysis_job WHERE id = ?) WHERE id = ?", jobId, examId);
                }
                db.update("UPDATE analysis_job SET exam_id = ? WHERE id = ?", examId, jobId);
                db.update("UPDATE exam_artifact SET exam_id = ? WHERE job_id = ?", examId, jobId);
                jobExams.put(jobId, examId);
                if (stem != null && !"DISCARDED".equals(job.get("status"))) stemExams.put(stem, examId);
                examIds.add(examId);
            }
            for (var pdf : pdfs) {
                String pdfId = (String) pdf.get("id");
                String fileName = (String) pdf.get("file_name");
                String stem = fileName.substring(0, fileName.length() - 4);
                String examId = jobExams.get((String) pdf.get("job_id"));
                if (examId == null) examId = stemExams.get(stem);
                if (examId == null) {
                    examId = examIds.isEmpty() ? originalId : UUID.randomUUID().toString();
                    if (!examId.equals(originalId)) cloneExam(db, originalId, examId);
                    setRecording(db, examId, fileName, (String) pdf.get("username"), null);
                    stemExams.put(stem, examId);
                    examIds.add(examId);
                }
                db.update("UPDATE uploaded_pdf SET exam_id = ? WHERE id = ?", examId, pdfId);
            }
            boolean split = examIds.size() > 1;
            if (examIds.isEmpty()) db.update("UPDATE exam SET type = NULL WHERE id = ?", originalId);
            for (String examId : examIds) {
                queue.enqueueIfReady(examId);
                if (!oldQueue.isEmpty()) {
                    db.update("UPDATE exam_queue SET entered_at = ? WHERE exam_id = ?", oldQueue.getFirst(), examId);
                } else if (!split) {
                    // Preserve consumed notifications for exams whose identity did not change.
                    db.update("DELETE FROM exam_queue WHERE exam_id = ?", examId);
                }
            }
            // A historical queued version can be incomplete under the new per-XML rules.
            if (db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", Timestamp.class, originalId) == null) {
                db.update("DELETE FROM exam_queue WHERE exam_id = ?", originalId);
            }
        }
        db.execute("ALTER TABLE analysis_job ADD CONSTRAINT uq_job_exam UNIQUE(exam_id)");
    }

    private void cloneExam(JdbcTemplate db, String source, String target) {
        db.update("INSERT INTO exam(id,username,org_id,patient_id,patient_name,birth_date,sex,exam_time,age_years,created_at,exam_date,type) "
                + "SELECT ?,username,org_id,patient_id,patient_name,birth_date,sex,exam_time,age_years,created_at,exam_date,type FROM exam WHERE id = ?", target, source);
    }

    private String setRecording(JdbcTemplate db, String examId, String fileName, String username, String analysisType) {
        String type = "REST".equals(analysisType) ? "Rest" : "STRESS".equals(analysisType) ? "Stress" : null;
        db.update("UPDATE exam SET username = ?, type = ? WHERE id = ?", username, type, examId);
        if (fileName == null) return null;
        try {
            var parser = new ExamMetadataParser();
            var metadata = fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf") ? parser.parsePdf(fileName) : parser.parse(Path.of(fileName));
            String stem = fileName.substring(0, fileName.length() - 4);
            db.update("UPDATE exam SET recording_stem = ?, patient_name = ?, sex = ?, age_years = ?, exam_time = ?, exam_date = ? WHERE id = ?",
                    stem, metadata.patientName(), metadata.sex(), metadata.ageYears(), Timestamp.valueOf(metadata.examTime()),
                    java.sql.Date.valueOf(metadata.examTime().toLocalDate()), examId);
            return stem;
        } catch (com.cib.hyperqcloud.jobs.InvalidPackageException invalid) {
            return null; // Historical inputs can predate filename validation; preserve their existing metadata.
        }
    }
}
