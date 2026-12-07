package com.cib.hyperqcloud;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SingleXmlExamMigrationTest {
    private static final String REST_STEM = "Migration Patient-20261010-080000-46岁-女";
    private static final String STRESS_STEM = "Migration Patient-20261010-090000-46岁-女";

    @Test void splitsGroupedExamsAndPreservesEveryArtifactAndSourcePdfLocation() {
        var source = source();
        try {
            var db = new JdbcTemplate(source);
            String original = exam(db, "both");
            String rest = recording(db, original, "REST", REST_STEM, true);
            String stress = recording(db, original, "STRESS", STRESS_STEM, true);
            var entered = Timestamp.valueOf("2026-10-10 12:34:56.123456");
            db.update("INSERT INTO exam_queue(exam_id,type,entered_at) VALUES (?,'both',?)", original, entered);
            var locations = db.queryForList("SELECT id,object_key,object_url FROM exam_artifact ORDER BY id");

            migrate(source);

            String restExam = jobExam(db, rest);
            String stressExam = jobExam(db, stress);
            assertThat(restExam).isEqualTo(original);
            assertThat(stressExam).isNotEqualTo(restExam);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isEqualTo(2);
            assertThat(db.queryForList("SELECT id,object_key,object_url FROM exam_artifact ORDER BY id")).isEqualTo(locations);
            for (String job : List.of(rest, stress)) {
                String id = jobExam(db, job);
                assertThat(db.queryForList("SELECT exam_id FROM exam_artifact WHERE job_id = ?", String.class, job))
                        .hasSize(5).containsOnly(id);
                assertThat(db.queryForObject("SELECT exam_id FROM uploaded_pdf WHERE job_id = ?", String.class, job)).isEqualTo(id);
                assertThat(db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", Timestamp.class, id)).isNotNull();
                assertThat(db.queryForObject("SELECT entered_at FROM exam_queue WHERE exam_id = ?", Timestamp.class, id)).isEqualTo(entered);
            }
            assertThat(db.queryForObject("SELECT type FROM exam_queue WHERE exam_id = ?", String.class, restExam)).isEqualTo("Rest");
            assertThat(db.queryForObject("SELECT type FROM exam_queue WHERE exam_id = ?", String.class, stressExam)).isEqualTo("Stress");
            assertThat(db.queryForObject("SELECT recording_stem FROM exam WHERE id = ?", String.class, stressExam)).isEqualTo(STRESS_STEM);
            assertThat(db.queryForObject("SELECT exam_time FROM exam WHERE id = ?", Timestamp.class, stressExam))
                    .isEqualTo(Timestamp.valueOf("2026-10-10 09:00:00"));
            assertThatThrownBy(() -> recording(db, restExam, "STRESS", STRESS_STEM, false))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally { source.destroy(); }
    }

    @Test void separatesPendingPdfsByExactStemAndQueuesOnlyIndividuallyCompleteXmls() {
        var source = source();
        try {
            var db = new JdbcTemplate(source);
            String original = exam(db, "both");
            String rest = recording(db, original, "REST", REST_STEM, true);
            String stress = recording(db, original, "STRESS", STRESS_STEM, false);
            String stressPdf = pendingPdf(db, original, STRESS_STEM, "09:00:00");
            String unrelated = pendingPdf(db, original, "Migration Patient-20261010-110000-46岁-女", "11:00:00");

            migrate(source);

            assertThat(db.queryForList("SELECT exam_id FROM exam_queue", String.class)).containsExactly(jobExam(db, rest));
            assertThat(db.queryForObject("SELECT exam_id FROM uploaded_pdf WHERE id = ?", String.class, stressPdf)).isEqualTo(jobExam(db, stress));
            assertThat(db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", Timestamp.class, jobExam(db, stress))).isNull();
            String placeholder = db.queryForObject("SELECT exam_id FROM uploaded_pdf WHERE id = ?", String.class, unrelated);
            assertThat(placeholder).isNotIn(jobExam(db, rest), jobExam(db, stress));
            assertThat(db.queryForObject("SELECT type FROM exam WHERE id = ?", String.class, placeholder)).isNull();
            assertThat(db.queryForObject("SELECT recording_stem FROM exam WHERE id = ?", String.class, placeholder))
                    .isEqualTo("Migration Patient-20261010-110000-46岁-女");
        } finally { source.destroy(); }
    }

    @Test void preservesConsumedSingleExamNotificationsAndDoesNotQueueDiscardedHistory() {
        var source = source();
        try {
            var db = new JdbcTemplate(source);
            String consumed = exam(db, "Rest");
            recording(db, consumed, "REST", REST_STEM, true);
            String group = exam(db, "both");
            String ready = recording(db, group, "REST", REST_STEM, true);
            String discarded = recording(db, group, "STRESS", STRESS_STEM, true);
            db.update("UPDATE analysis_job SET status = 'DISCARDED' WHERE id = ?", discarded);
            // Even fully retained historical artifacts do not make a discarded job complete.

            migrate(source);

            assertThat(db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", Timestamp.class, consumed)).isNotNull();
            assertThat(db.queryForList("SELECT exam_id FROM exam_queue", String.class)).containsExactly(jobExam(db, ready));
            assertThat(jobExam(db, discarded)).isNotEqualTo(group);
            assertThat(db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", Timestamp.class, jobExam(db, discarded))).isNull();
            migrate(source);
            assertThat(db.queryForList("SELECT exam_id FROM exam_queue", String.class)).containsExactly(jobExam(db, ready));
        } finally { source.destroy(); }
    }

    @Test void removesHistoricalQueueEntriesWithoutAllRequiredArtifacts() {
        var source = source();
        try {
            var db = new JdbcTemplate(source);
            String noPdf = exam(db, "Stress");
            recording(db, noPdf, "STRESS", STRESS_STEM, false);
            db.update("INSERT INTO exam_queue(exam_id,type,entered_at) VALUES (?,'Stress',CURRENT_TIMESTAMP)", noPdf);
            migrate(source);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_queue", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT completed_at FROM exam WHERE id = ?", Timestamp.class, noPdf)).isNull();
        } finally { source.destroy(); }
    }

    private SingleConnectionDataSource source() {
        var source = new SingleConnectionDataSource("jdbc:h2:mem:single_xml_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "", true);
        Flyway.configure().dataSource(source).target(MigrationVersion.fromVersion("14")).load().migrate();
        new JdbcTemplate(source).update("INSERT INTO app_user(username,password) VALUES ('legacy',NULL)");
        return source;
    }

    private void migrate(SingleConnectionDataSource source) { Flyway.configure().dataSource(source).load().migrate(); }

    private String exam(JdbcTemplate db, String type) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO exam(id,username,type,created_at) VALUES (?,'legacy',?,CURRENT_TIMESTAMP)", id, type);
        return id;
    }

    private String jobExam(JdbcTemplate db, String job) {
        return db.queryForObject("SELECT exam_id FROM analysis_job WHERE id = ?", String.class, job);
    }

    private String recording(JdbcTemplate db, String exam, String type, String stem, boolean sourcePdf) {
        String id = UUID.randomUUID().toString();
        var time = Timestamp.valueOf("2026-10-10 " + (type.equals("REST") ? "08:00:00" : "09:00:00"));
        // Deterministic old-group ordering keeps Rest as the original exam.
        db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at,exam_id,recording_time) "
                + "VALUES (?,'legacy',?,'AUTO',?,'SUCCEEDED',?,?,?)", id, stem + ".zip", type, time, exam, time);
        for (String suffix : List.of(".XML", "_bsp", ".pdf", ".xlsx")) {
            artifact(db, UUID.randomUUID().toString(), id, exam, suffix.equals(".XML") ? "INPUT" : "OUTPUT", stem + suffix);
        }
        if (sourcePdf) {
            String pdf = UUID.randomUUID().toString();
            db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,job_id,analysis_type,created_at) "
                    + "VALUES (?,'legacy',?,?,?,42,'STORED',?,?,CURRENT_TIMESTAMP)", pdf, exam, stem + ".pdf", time, id, type);
            artifact(db, pdf, id, exam, "INPUT", stem + ".pdf");
        }
        return id;
    }

    private void artifact(JdbcTemplate db, String id, String job, String exam, String kind, String name) {
        db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) VALUES (?,?,?,?,?,?,?,42)",
                id, job, exam, kind, name, "preserved/" + id, "https://example.test/preserved/" + id);
    }

    private String pendingPdf(JdbcTemplate db, String exam, String stem, String time) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,created_at) "
                + "VALUES (?,'legacy',?,?,?,42,'WAITING_XML',CURRENT_TIMESTAMP)", id, exam, stem + ".pdf", Timestamp.valueOf("2026-10-10 " + time));
        return id;
    }
}
