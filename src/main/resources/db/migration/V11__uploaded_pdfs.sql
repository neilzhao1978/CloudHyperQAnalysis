-- Raw PDFs wait locally until an XML with the exact same filename stem determines their type.
CREATE TABLE uploaded_pdf (
    id CHAR(36) PRIMARY KEY,
    username VARCHAR(100) NOT NULL,
    exam_id CHAR(36) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    recording_time DATETIME(6) NOT NULL,
    size_bytes BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    job_id CHAR(36),
    analysis_type VARCHAR(10),
    created_at TIMESTAMP(6) NOT NULL,
    error_message VARCHAR(1000),
    attempt_key VARCHAR(1024),
    retry_at DATETIME(6),
    local_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    FOREIGN KEY (username) REFERENCES app_user(username),
    FOREIGN KEY (exam_id) REFERENCES exam(id),
    FOREIGN KEY (job_id) REFERENCES analysis_job(id),
    CONSTRAINT ck_uploaded_pdf_status CHECK (status IN ('WAITING_XML', 'UPLOADING', 'STORED', 'RETRY', 'DISCARDED')),
    CONSTRAINT ck_uploaded_pdf_type CHECK (analysis_type IN ('REST', 'STRESS'))
);
CREATE INDEX idx_pdf_match ON uploaded_pdf(exam_id, recording_time);
CREATE INDEX idx_pdf_owner ON uploaded_pdf(username, created_at);
CREATE INDEX idx_pdf_queue ON uploaded_pdf(status, retry_at);
