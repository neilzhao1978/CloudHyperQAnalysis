package com.cib.hyperqcloud;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrganizationIdMigrationTest {
    @Test void upgradesPopulatedSchemaAndCascadesIdChangesWithoutAllowingDeletion() {
        var source = new SingleConnectionDataSource("jdbc:h2:mem:org_upgrade_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "", true);
        try {
            Flyway.configure().dataSource(source).target(MigrationVersion.fromVersion("19")).load().migrate();
            var db = new JdbcTemplate(source);
            db.update("INSERT INTO app_user(username) VALUES ('client')");
            db.update("INSERT INTO organization(id,name) VALUES ('old-id','Clinic')");
            db.update("INSERT INTO api_token(id,token_value,username,kind,org_id) VALUES ('token',?,'client','API','old-id')",
                    "x".repeat(43));
            db.update("INSERT INTO exam(id,username,org_id,created_at) VALUES ('exam','client','old-id',CURRENT_TIMESTAMP)");
            var examBefore = db.queryForMap("SELECT * FROM exam WHERE id = 'exam'");
            var tokenBefore = db.queryForMap("SELECT * FROM api_token WHERE id = 'token'");

            Flyway.configure().dataSource(source).load().migrate();

            assertThat(db.queryForMap("SELECT * FROM exam WHERE id = 'exam'")).isEqualTo(examBefore);
            assertThat(db.queryForMap("SELECT * FROM api_token WHERE id = 'token'")).isEqualTo(tokenBefore);
            db.update("UPDATE organization SET id = 'clinic-01' WHERE id = 'old-id'");
            assertThat(db.queryForObject("SELECT org_id FROM exam WHERE id = 'exam'", String.class)).isEqualTo("clinic-01");
            assertThat(db.queryForObject("SELECT org_id FROM api_token WHERE id = 'token'", String.class)).isEqualTo("clinic-01");
            assertThatThrownBy(() -> db.update("DELETE FROM organization WHERE id = 'clinic-01'"))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally { source.destroy(); }
    }
}
