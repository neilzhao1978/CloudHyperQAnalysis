package db.migration;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.regex.Pattern;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V9__Recording_times_from_filenames extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var pattern = Pattern.compile("^.+-([0-9]{8})-([0-9]{6})-[0-9]{1,3}岁-(男|女)\\.xml$",
                Pattern.CASE_INSENSITIVE);
        var format = DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);
        try (var query = context.getConnection().prepareStatement(
                "SELECT job_id, file_name FROM exam_artifact WHERE kind = 'INPUT'");
             var rows = query.executeQuery();
             var update = context.getConnection().prepareStatement(
                     "UPDATE analysis_job SET recording_time = ? WHERE id = ?")) {
            while (rows.next()) {
                var match = pattern.matcher(rows.getString("file_name"));
                if (!match.matches()) continue;
                LocalDateTime time;
                try { time = LocalDateTime.parse(match.group(1) + match.group(2), format); }
                catch (java.time.format.DateTimeParseException invalid) { continue; }
                update.setTimestamp(1, java.sql.Timestamp.valueOf(time));
                update.setString(2, rows.getString("job_id"));
                update.executeUpdate();
            }
        }
    }
}
