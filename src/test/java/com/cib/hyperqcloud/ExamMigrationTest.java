package com.cib.hyperqcloud;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.assertThat;

class ExamMigrationTest {
    @Test void queuesOnlyCompleteExistingExamsAndDoesNotRequeueConsumedEntriesOnRestart() {
        // H2 check constraints can retain the migration session; keep it open while inserting upgrade fixtures.
        var dataSource = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                "jdbc:h2:mem:queue_upgrade;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "", true);
        try {
            Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("11")).load().migrate();
            var db = new JdbcTemplate(dataSource);
            db.update("INSERT INTO app_user(username,password) VALUES ('legacy',NULL)");
            String ready = queueExam(db, "Rest");
            queueRecording(db, ready, "REST", true);
            String discarded = queueRecording(db, ready, "STRESS", false);
            db.update("UPDATE analysis_job SET status = 'DISCARDED' WHERE id = ?", discarded);
            String both = queueExam(db, "both");
            queueRecording(db, both, "REST", true);
            queueRecording(db, both, "STRESS", true);
            String noSource = queueExam(db, "Stress");
            queueRecording(db, noSource, "STRESS", false);
            String incomplete = queueExam(db, "both");
            queueRecording(db, incomplete, "REST", true);
            String unfinished = queueRecording(db, incomplete, "STRESS", true);
            db.update("UPDATE analysis_job SET status = 'RUNNING' WHERE id = ?", unfinished);
            String failed = queueExam(db, "Rest");
            String failedJob = queueRecording(db, failed, "REST", true);
            db.update("UPDATE analysis_job SET status = 'FAILED' WHERE id = ?", failedJob);
            String missingOutput = queueExam(db, "Rest");
            String missingJob = queueRecording(db, missingOutput, "REST", true);
            db.update("DELETE FROM exam_artifact WHERE job_id = ? AND file_name LIKE '%.xlsx'", missingJob);
            String waiting = queueExam(db, "Rest");
            queueRecording(db, waiting, "REST", true);
            db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,created_at) "
                    + "VALUES (?,'legacy',?,'Waiting-20261010-100000-46岁-女.pdf','2026-10-10 10:00:00',42,'WAITING_XML',CURRENT_TIMESTAMP)",
                    UUID.randomUUID().toString(), waiting);
            queueExam(db, null);

            Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("14")).load().migrate();

            assertThat(db.queryForList("SELECT exam_id FROM exam_queue", String.class)).containsExactlyInAnyOrder(ready, both);
            assertThat(db.queryForObject("SELECT type FROM exam_queue WHERE exam_id = ?", String.class, both)).isEqualTo("both");
            assertThat(db.queryForObject("SELECT entered_at FROM exam_queue WHERE exam_id = ?", java.sql.Timestamp.class, ready))
                    .isNotNull();
            db.update("DELETE FROM exam_queue WHERE exam_id = ?", ready);
            Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("14")).load().migrate();
            assertThat(db.queryForList("SELECT exam_id FROM exam_queue", String.class)).containsExactly(both);
        } finally {
            dataSource.destroy();
        }
    }

    private String queueExam(JdbcTemplate db, String type) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO exam(id,username,type,created_at) VALUES (?,'legacy',?,CURRENT_TIMESTAMP)", id, type);
        return id;
    }

    private String queueRecording(JdbcTemplate db, String examId, String type, boolean sourcePdf) {
        String id = UUID.randomUUID().toString();
        String time = type.equals("REST") ? "08:00:00" : "09:00:00";
        String stem = "Migration Patient-20261010-" + time.replace(":", "") + "-46岁-女";
        db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at,exam_id,recording_time) "
                + "VALUES (?,'legacy','recording.zip','AUTO',?,'SUCCEEDED',CURRENT_TIMESTAMP,?,?)", id, type, examId,
                java.sql.Timestamp.valueOf("2026-10-10 " + time));
        for (String suffix : java.util.List.of(".xml", "_bsp", ".pdf", ".xlsx")) {
            db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                            + "VALUES (?,?,?,?,?,'test/key','https://example.test/test',42)", UUID.randomUUID().toString(),
                    id, examId, suffix.equals(".xml") ? "INPUT" : "OUTPUT", stem + suffix);
        }
        if (sourcePdf) {
            String pdfId = UUID.randomUUID().toString();
            db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,job_id,analysis_type,created_at) "
                    + "VALUES (?,'legacy',?,?,?,42,'STORED',?,?,CURRENT_TIMESTAMP)", pdfId, examId, stem + ".pdf",
                    java.sql.Timestamp.valueOf("2026-10-10 " + time), id, type);
            db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                    + "VALUES (?,?,?,'INPUT',?,'test/pdf','https://example.test/pdf',42)", pdfId, id, examId, stem + ".pdf");
        }
        return id;
    }

    @Test void backfillsExistingJobsAndArtifacts() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:exam_upgrade;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("3")).load().migrate();
        var db = new JdbcTemplate(dataSource);
        String jobId = UUID.randomUUID().toString();
        String artifactId = UUID.randomUUID().toString();
        db.update("INSERT INTO app_user(username,password) VALUES ('legacy',NULL)");
        db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at) "
                + "VALUES (?,?,?,'AUTO','REST','SUCCEEDED',CURRENT_TIMESTAMP)", jobId, "legacy", "old.zip");
        db.update("INSERT INTO output_artifact(id,job_id,file_name,object_key,object_url,size_bytes) "
                + "VALUES (?,?,?,?,?,?)", artifactId, jobId, "old.bsp", "old/key", "https://example.test/old", 42);

        Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("14")).load().migrate();

        assertThat(db.queryForObject("SELECT exam_id FROM analysis_job WHERE id = ?", String.class, jobId))
                .isEqualTo(jobId);
        assertThat(db.queryForObject("SELECT exam_id FROM exam_artifact WHERE id = ?", String.class, artifactId))
                .isEqualTo(jobId);
        assertThat(db.queryForObject("SELECT kind FROM exam_artifact WHERE id = ?", String.class, artifactId))
                .isEqualTo("OUTPUT");
        assertThat(db.queryForObject("SELECT username FROM exam WHERE id = ?", String.class, jobId))
                .isEqualTo("legacy");
        assertThat(db.queryForObject("SELECT org_id FROM exam WHERE id = ?", String.class, jobId))
                .isNull();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM exam", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT type FROM exam", String.class)).isEqualTo("Rest");
        assertThat(db.queryForObject("SELECT analysis_duration_ms FROM analysis_job", Long.class)).isNull();
    }

    @Test void backfillsExamTypeAndPerRecordingTimesFromLegacyInputs() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:recording_upgrade;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("7")).load().migrate();
        var db = new JdbcTemplate(dataSource);
        db.update("INSERT INTO app_user(username,password) VALUES ('legacy',NULL)");
        String examId = UUID.randomUUID().toString();
        db.update("INSERT INTO exam(id,username,patient_name,sex,age_years,exam_time,created_at) "
                + "VALUES (?,'legacy','Migration Patient','F',46,'2026-10-08 08:00:00',CURRENT_TIMESTAMP)", examId);
        for (String type : java.util.List.of("REST", "STRESS")) {
            String jobId = UUID.randomUUID().toString();
            db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at,exam_id) "
                    + "VALUES (?,'legacy','old.zip','AUTO',?,'SUCCEEDED',CURRENT_TIMESTAMP,?)", jobId, type, examId);
            String time = type.equals("REST") ? "080000" : "103000";
            db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                    + "VALUES (?,?,?,'INPUT',?,'old/key','https://example.test/old',42)", UUID.randomUUID().toString(),
                    jobId, examId, "Migration Patient-20261008-" + time + "-46岁-女.XML");
        }
        Flyway.configure().dataSource(dataSource).target(MigrationVersion.fromVersion("14")).load().migrate();
        assertThat(db.queryForObject("SELECT type FROM exam", String.class)).isEqualTo("both");
        assertThat(db.queryForObject("SELECT exam_date FROM exam", java.sql.Date.class).toLocalDate())
                .isEqualTo(java.time.LocalDate.of(2026, 10, 8));
        assertThat(db.queryForObject("SELECT recording_time FROM analysis_job WHERE analysis_type = 'STRESS'", java.sql.Timestamp.class)
                .toLocalDateTime()).isEqualTo(java.time.LocalDateTime.of(2026, 10, 8, 10, 30));
    }
}
