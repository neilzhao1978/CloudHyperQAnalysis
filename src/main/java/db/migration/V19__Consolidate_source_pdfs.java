package db.migration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

public class V19__Consolidate_source_pdfs extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var db = new JdbcTemplate(new SingleConnectionDataSource(context.getConnection(), true));
        var current = new HashMap<List<String>, String>();
        var digest = MessageDigest.getInstance("SHA-256");
        // Newest received version becomes current. Retain every older COS object,
        // local staging ID, uploader, and processing state as version history.
        for (var pdf : db.queryForList("SELECT * FROM uploaded_pdf ORDER BY created_at DESC, id DESC")) {
            String id = (String) pdf.get("id");
            String name = (String) pdf.get("file_name");
            String stem = name.substring(0, name.length() - 4);
            String stemHash = HexFormat.of().formatHex(digest.digest(stem.getBytes(StandardCharsets.UTF_8)));
            var key = List.of((String) pdf.get("exam_id"), (String) pdf.get("username"), stem);
            String logicalId = current.putIfAbsent(key, id);
            if (logicalId == null) {
                db.update("UPDATE uploaded_pdf SET staging_id = id, stem_sha256 = ? WHERE id = ?", stemHash, id);
                continue;
            }
            db.update("""
                    INSERT INTO uploaded_pdf_version(version_id,pdf_id,file_name,size_bytes,content_sha256,status,
                        job_id,analysis_type,created_at,archived_at,error_message,attempt_key,retry_at,local_deleted,object_key,object_url)
                    SELECT p.id,?,p.file_name,p.size_bytes,p.content_sha256,p.status,p.job_id,p.analysis_type,p.created_at,?,
                        p.error_message,p.attempt_key,p.retry_at,p.local_deleted,a.object_key,a.object_url
                    FROM uploaded_pdf p LEFT JOIN exam_artifact a ON a.id = p.id WHERE p.id = ?
                    """, logicalId, Timestamp.from(Instant.now()), id);
            db.update("DELETE FROM exam_artifact WHERE id = ?", id);
            db.update("DELETE FROM uploaded_pdf WHERE id = ?", id);
        }
        db.execute("CREATE UNIQUE INDEX uq_pdf_source ON uploaded_pdf(exam_id,username,stem_sha256)");
    }
}
