package com.cib.hyperqcloud.auth;

import com.cib.hyperqcloud.ApiException;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrganizationService {
    private static final String SELECT = "SELECT o.id, o.name, "
            + "(SELECT COUNT(*) FROM exam e WHERE e.org_id = o.id) AS exam_count, "
            + "(SELECT COUNT(*) FROM api_token t WHERE t.org_id = o.id) AS token_count FROM organization o";
    private final JdbcTemplate db;

    public OrganizationService(JdbcTemplate db) { this.db = db; }

    public List<Organization> list() { return db.query(SELECT + " ORDER BY o.name", this::map); }

    public Organization get(String id) {
        return db.query(SELECT + " WHERE o.id = ?", this::map, id).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Organization not found."));
    }

    @Transactional
    public Organization create(String requestedId, String name) {
        name = name(name);
        String id = requestedId == null ? UUID.randomUUID().toString() : id(requestedId);
        try { db.update("INSERT INTO organization(id,name) VALUES (?,?)", id, name); }
        catch (DuplicateKeyException e) { throw duplicate(); }
        return get(id);
    }

    @Transactional
    public Organization update(String id, String requestedId, String name) {
        name = name(name);
        String updatedId = requestedId == null ? id : id(requestedId);
        lock(id);
        // ON UPDATE CASCADE keeps exams and all issued tokens attached to this organization.
        try { db.update("UPDATE organization SET id = ?, name = ? WHERE id = ?", updatedId, name, id); }
        catch (DuplicateKeyException e) { throw duplicate(); }
        return get(updatedId);
    }

    @Transactional
    public void delete(String id) {
        lock(id);
        var organization = get(id);
        if (organization.examCount() != 0 || organization.tokenCount() != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "Organizations with exams or issued tokens cannot be deleted.");
        }
        db.update("DELETE FROM organization WHERE id = ?", id);
    }

    private void lock(String id) {
        if (db.queryForList("SELECT id FROM organization WHERE id = ? FOR UPDATE", String.class, id).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Organization not found.");
        }
    }

    private String name(String value) {
        String name = value == null ? "" : value.trim();
        if (name.isEmpty() || name.length() > 150) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Enter an organization name of 1-150 characters.");
        }
        return name;
    }

    private String id(String value) {
        String id = value.trim();
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,35}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "Organization ID must be 1-36 letters, digits, hyphens, or underscores and start with a letter or digit.");
        }
        return id;
    }

    private ApiException duplicate() { return new ApiException(HttpStatus.CONFLICT, "Organization ID or name already exists."); }

    private Organization map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Organization(rs.getString("id"), rs.getString("name"), rs.getLong("exam_count"), rs.getLong("token_count"));
    }

    public record Organization(String id, String name, long examCount, long tokenCount) { }
}
