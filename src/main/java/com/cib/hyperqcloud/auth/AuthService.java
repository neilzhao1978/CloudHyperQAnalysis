package com.cib.hyperqcloud.auth;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.AppProperties;
import java.security.Principal;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService implements ApplicationRunner {
    private final JdbcTemplate db;
    private final AppProperties properties;
    private final BCryptPasswordEncoder legacyPasswords = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();
    private final ArrayDeque<Instant> attempts = new ArrayDeque<>();

    public AuthService(JdbcTemplate db, AppProperties properties) {
        this.db = db;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        var bootstrap = properties.bootstrap();
        if (bootstrap.username() == null || !bootstrap.username().matches("[A-Za-z0-9._-]{1,100}")) {
            throw new IllegalStateException("Set ADMIN_USERNAME to a valid admin account name.");
        }
        if (db.queryForObject("SELECT COUNT(*) FROM app_user WHERE username = ?", Long.class, bootstrap.username()) == 0) {
            if (bootstrap.password() == null || bootstrap.password().length() < 12 || bootstrap.password().length() > 100) {
                throw new IllegalStateException("Set a 12-100 character ADMIN_PASSWORD for first startup.");
            }
            db.update("INSERT INTO app_user(username,password) VALUES (?,?)", bootstrap.username(), bootstrap.password());
        }
    }

    public TokenResponse login(String username, String password) {
        checkRateLimit();
        if (!properties.bootstrap().username().equals(username)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password.");
        }
        List<String> stored = db.queryForList("SELECT password FROM app_user WHERE username = ?", String.class, username);
        String current = stored.isEmpty() ? null : stored.getFirst();
        boolean legacy = current != null && current.matches("\\$2[aby]\\$[0-9]{2}\\$[./A-Za-z0-9]{53}");
        if (current == null || !(password.equals(current) || legacy && legacyPasswords.matches(password, current))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password.");
        }
        if (legacy && !password.equals(current)) {
            db.update("UPDATE app_user SET password = ? WHERE username = ? AND password = ?", password, username, current);
        }
        var issued = createToken(username, "ADMIN", Instant.now().plus(properties.tokenLifetime()), null, null);
        return new TokenResponse(issued.token(), "Bearer", issued.expiresAt());
    }

    // A bounded global login budget also limits attempts with invented usernames.
    private synchronized void checkRateLimit() {
        Instant cutoff = Instant.now().minusSeconds(60);
        while (!attempts.isEmpty() && attempts.peekFirst().isBefore(cutoff)) attempts.removeFirst();
        if (attempts.size() >= 30) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Too many login attempts. Try again in one minute.");
        attempts.addLast(Instant.now());
    }

    @Transactional
    public TokenView issue(String username, Instant expiresAt, String orgId, String organizationName) {
        if (username == null || !username.matches("[A-Za-z0-9._-]{1,100}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Enter a valid token user.");
        }
        Instant expiry = expiresAt == null ? Instant.now().plus(properties.tokenLifetime()) : expiresAt;
        if (!expiry.isAfter(Instant.now())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Expiry must be in the future.");
        }
        boolean hasOrgId = orgId != null && !orgId.isBlank();
        boolean hasName = organizationName != null && !organizationName.isBlank();
        if (hasOrgId == hasName) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Select an organization or enter a new organization name.");
        }
        String name;
        if (hasName) {
            name = organizationName.trim();
            if (name.length() > 150) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Organization name must be at most 150 characters.");
            }
            orgId = UUID.randomUUID().toString();
            try { db.update("INSERT INTO organization(id,name) VALUES (?,?)", orgId, name); }
            catch (DuplicateKeyException e) {
                throw new ApiException(HttpStatus.CONFLICT, "Organization already exists. Select it from the list.");
            }
        } else {
            List<String> names = db.queryForList("SELECT name FROM organization WHERE id = ? FOR UPDATE", String.class, orgId);
            if (names.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "Select a valid organization.");
            name = names.getFirst();
        }
        if (db.queryForObject("SELECT COUNT(*) FROM app_user WHERE username = ?", Long.class, username) == 0) {
            try { db.update("INSERT INTO app_user(username,password) VALUES (?,NULL)", username); }
            catch (DuplicateKeyException ignored) { }
        }
        return createToken(username, "API", expiry, orgId, name);
    }

    public List<OrganizationView> organizations() {
        return db.query("SELECT id,name FROM organization ORDER BY name", (rs, row) ->
                new OrganizationView(rs.getString("id"), rs.getString("name")));
    }

    public List<TokenView> list() {
        return db.query("SELECT t.id,t.token_value,t.username,t.org_id,o.name AS organization_name,"
                + "t.created_at,t.expires_at,t.revoked_at FROM api_token t "
                + "LEFT JOIN organization o ON o.id = t.org_id "
                + "WHERE t.kind = 'API' ORDER BY t.created_at DESC", (rs, row) -> {
            Timestamp revoked = rs.getTimestamp("revoked_at");
            return new TokenView(rs.getString("id"), rs.getString("token_value"), rs.getString("username"),
                    rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("expires_at").toInstant(),
                    revoked == null ? null : revoked.toInstant(), rs.getString("org_id"),
                    rs.getString("organization_name"));
        });
    }

    public void revoke(String id) {
        int updated = db.update("UPDATE api_token SET revoked_at = ? WHERE id = ? AND kind = 'API' AND revoked_at IS NULL",
                Timestamp.from(Instant.now()), id);
        if (updated == 0 && db.queryForObject("SELECT COUNT(*) FROM api_token WHERE id = ? AND kind = 'API'", Long.class, id) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Token not found.");
        }
    }

    public void logout(String token) {
        db.update("UPDATE api_token SET revoked_at = ? WHERE token_value = ? AND kind = 'ADMIN' AND revoked_at IS NULL",
                Timestamp.from(Instant.now()), token);
    }

    public Optional<Identity> authenticate(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        return db.query("SELECT username,kind,org_id FROM api_token WHERE token_value = ? AND expires_at > ? AND revoked_at IS NULL",
                (rs, row) -> new Identity(rs.getString("username"), rs.getString("kind"), rs.getString("org_id")),
                token, Timestamp.from(Instant.now())).stream().findFirst();
    }

    private TokenView createToken(String username, String kind, Instant expiresAt, String orgId, String organizationName) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String id = UUID.randomUUID().toString();
        Instant createdAt = Instant.now();
        db.update("INSERT INTO api_token(id,token_value,username,kind,created_at,expires_at,org_id) VALUES (?,?,?,?,?,?,?)",
                id, token, username, kind, Timestamp.from(createdAt), Timestamp.from(expiresAt), orgId);
        return new TokenView(id, token, username, createdAt, expiresAt, null, orgId, organizationName);
    }

    public record Identity(String username, String kind, String orgId) implements Principal {
        @Override public String getName() { return username; }
        public boolean admin() { return "ADMIN".equals(kind); }
    }
    public record TokenResponse(String accessToken, String tokenType, Instant expiresAt) { }
    public record TokenView(String id, String token, String username, Instant createdAt, Instant expiresAt,
                            Instant revokedAt, String orgId, String organizationName) { }
    public record OrganizationView(String id, String name) { }
}
