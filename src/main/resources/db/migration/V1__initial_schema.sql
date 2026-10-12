CREATE TABLE app_user (
    username VARCHAR(100) PRIMARY KEY,
    password_hash VARCHAR(100) NOT NULL
);
CREATE TABLE api_token (
    token_hash CHAR(64) PRIMARY KEY,
    username VARCHAR(100) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (username) REFERENCES app_user(username)
);
CREATE INDEX idx_token_expiry ON api_token(expires_at);
CREATE TABLE analysis_job (
    id CHAR(36) PRIMARY KEY,
    username VARCHAR(100) NOT NULL,
    original_name VARCHAR(255) NOT NULL,
    requested_type VARCHAR(10) NOT NULL,
    analysis_type VARCHAR(10),
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    finished_at TIMESTAMP(6) NULL DEFAULT NULL,
    error_message VARCHAR(1000),
    FOREIGN KEY (username) REFERENCES app_user(username)
);
CREATE INDEX idx_job_owner ON analysis_job(username, created_at);
CREATE INDEX idx_job_queue ON analysis_job(status, created_at);
CREATE TABLE output_artifact (
    id CHAR(36) PRIMARY KEY,
    job_id CHAR(36) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    object_key VARCHAR(1024) NOT NULL,
    object_url VARCHAR(2048) NOT NULL,
    size_bytes BIGINT NOT NULL,
    FOREIGN KEY (job_id) REFERENCES analysis_job(id)
);
