ALTER TABLE uploaded_pdf ADD COLUMN content_sha256 CHAR(64);
ALTER TABLE uploaded_pdf ADD COLUMN staging_id CHAR(36);
ALTER TABLE uploaded_pdf ADD COLUMN stem_sha256 CHAR(64);
-- A storage-state or cleanup update must not change the received-version order.
ALTER TABLE uploaded_pdf MODIFY COLUMN created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);

-- uploaded_pdf remains the current logical source PDF. Older versions retain
-- their private COS location or staged bytes and processing state here.
CREATE TABLE uploaded_pdf_version (
    version_id CHAR(36) PRIMARY KEY,
    pdf_id CHAR(36) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    size_bytes BIGINT NOT NULL,
    content_sha256 CHAR(64),
    status VARCHAR(16) NOT NULL,
    job_id CHAR(36),
    analysis_type VARCHAR(10),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    archived_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    error_message VARCHAR(1000),
    attempt_key VARCHAR(1024),
    retry_at DATETIME(6),
    local_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    object_key VARCHAR(1024),
    object_url VARCHAR(2048),
    FOREIGN KEY (pdf_id) REFERENCES uploaded_pdf(id),
    FOREIGN KEY (job_id) REFERENCES analysis_job(id),
    CONSTRAINT ck_pdf_version_status CHECK (status IN ('WAITING_XML', 'UPLOADING', 'STORED', 'RETRY', 'DISCARDED')),
    CONSTRAINT ck_pdf_version_type CHECK (analysis_type IN ('REST', 'STRESS'))
);
CREATE INDEX idx_pdf_version_parent ON uploaded_pdf_version(pdf_id, created_at);
CREATE INDEX idx_pdf_version_queue ON uploaded_pdf_version(status, retry_at);
