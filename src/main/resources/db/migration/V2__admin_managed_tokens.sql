DROP TABLE api_token;

ALTER TABLE app_user RENAME COLUMN password_hash TO password;
ALTER TABLE app_user MODIFY COLUMN password VARCHAR(100) NULL;

CREATE TABLE api_token (
    id CHAR(36) PRIMARY KEY,
    token_value CHAR(43) NOT NULL UNIQUE,
    username VARCHAR(100) NOT NULL,
    kind VARCHAR(10) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    expires_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_at TIMESTAMP(6) NULL DEFAULT NULL,
    FOREIGN KEY (username) REFERENCES app_user(username)
);
CREATE INDEX idx_token_expiry ON api_token(expires_at);
CREATE INDEX idx_token_owner ON api_token(username, created_at);
