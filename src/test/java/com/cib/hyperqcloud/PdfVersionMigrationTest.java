package com.cib.hyperqcloud;

import java.sql.Timestamp;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.assertj.core.api.Assertions.*;

class PdfVersionMigrationTest {
    @Test void consolidatesLegacyDuplicatesAndPreservesLocationsStagingAndOwnerBoundaries() {
        var source = new SingleConnectionDataSource("jdbc:h2:mem:pdf_versions_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "", true);
        try {
            Flyway.configure().dataSource(source).target(MigrationVersion.fromVersion("17")).load().migrate();
            var db = new JdbcTemplate(source);
            db.update("INSERT INTO app_user(username,password) VALUES ('legacy',NULL),('other',NULL)");
            String exam = exam(db);
            String otherExam = exam(db);
            String stem = "Migration Patient-20261010-080000-46岁-女";
            String old = pdf(db, exam, "legacy", stem + ".pdf", 1);
            String current = pdf(db, exam, "legacy", stem + ".PDF", 2);
            String otherUser = pdf(db, exam, "other", stem + ".pdf", 1);
            String otherRecording = pdf(db, otherExam, "legacy", stem + ".pdf", 1);
            String differentCase = pdf(db, exam, "legacy", stem.toUpperCase(java.util.Locale.ROOT) + ".pdf", 1);
            String job = UUID.randomUUID().toString();
            db.update("INSERT INTO analysis_job(id,username,original_name,requested_type,analysis_type,status,created_at,exam_id) "
                    + "VALUES (?,'legacy','recording.zip','AUTO','REST','SUCCEEDED',CURRENT_TIMESTAMP,?)", job, exam);
            db.update("UPDATE uploaded_pdf SET status = 'STORED', job_id = ?,analysis_type = 'REST',local_deleted = TRUE WHERE id = ?", job, old);
            db.update("INSERT INTO exam_artifact(id,job_id,exam_id,kind,file_name,object_key,object_url,size_bytes) "
                    + "VALUES (?,?,?,'INPUT',?,'private/old.pdf','https://example.test/old.pdf',42)", old, job, exam, stem + ".pdf");

            Flyway.configure().dataSource(source).load().migrate();

            assertThat(db.queryForList("SELECT id FROM uploaded_pdf", String.class))
                    .containsExactlyInAnyOrder(current, otherUser, otherRecording, differentCase);
            assertThat(db.queryForObject("SELECT pdf_id FROM uploaded_pdf_version WHERE version_id = ?", String.class, old)).isEqualTo(current);
            assertThat(db.queryForObject("SELECT object_key FROM uploaded_pdf_version WHERE version_id = ?", String.class, old)).isEqualTo("private/old.pdf");
            assertThat(db.queryForObject("SELECT local_deleted FROM uploaded_pdf_version WHERE version_id = ?", Boolean.class, old)).isTrue();
            assertThat(db.queryForObject("SELECT status FROM uploaded_pdf WHERE id = ?", String.class, current)).isEqualTo("WAITING_XML");
            assertThat(db.queryForObject("SELECT staging_id FROM uploaded_pdf WHERE id = ?", String.class, current)).isEqualTo(current);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM exam_artifact WHERE id = ?", Integer.class, old)).isZero();
            String hash = db.queryForObject("SELECT stem_sha256 FROM uploaded_pdf WHERE id = ?", String.class, current);
            assertThat(hash).hasSize(64);
            assertThatThrownBy(() -> db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,created_at,stem_sha256) "
                    + "VALUES (?,'legacy',?,?,CURRENT_TIMESTAMP,42,'WAITING_XML',CURRENT_TIMESTAMP,?)", UUID.randomUUID().toString(), exam, stem + ".pdf", hash))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            Flyway.configure().dataSource(source).load().migrate();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM uploaded_pdf_version", Integer.class)).isEqualTo(1);
        } finally { source.destroy(); }
    }

    private String exam(JdbcTemplate db) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO exam(id,username,created_at) VALUES (?,'legacy',CURRENT_TIMESTAMP)", id);
        return id;
    }

    private String pdf(JdbcTemplate db, String exam, String user, String name, int second) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO uploaded_pdf(id,username,exam_id,file_name,recording_time,size_bytes,status,created_at) "
                + "VALUES (?,?,?,?,?,42,'WAITING_XML',?)", id, user, exam, name,
                Timestamp.valueOf("2026-10-10 08:00:00"), Timestamp.valueOf("2026-10-10 09:00:0" + second));
        return id;
    }
}
