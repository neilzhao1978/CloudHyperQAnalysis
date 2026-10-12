-- One row per exam_queue notification the delivery thread has started sending.
-- queued_at copies exam_queue.entered_at, so a newer notification for the same exam gets its own row.
-- Explicit timestamp defaults stop MySQL from adding ON UPDATE to the first TIMESTAMP column.
CREATE TABLE exam_delivery (
    id CHAR(36) PRIMARY KEY,
    exam_id CHAR(36) NOT NULL,
    queued_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    status VARCHAR(16) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    last_attempt_at TIMESTAMP(6) NULL DEFAULT NULL,
    next_attempt_at TIMESTAMP(6) NULL DEFAULT NULL,
    delivered_at TIMESTAMP(6) NULL DEFAULT NULL,
    http_status INT NULL,
    error_message VARCHAR(1000) NULL,
    CONSTRAINT fk_delivery_exam FOREIGN KEY (exam_id) REFERENCES exam(id) ON DELETE CASCADE,
    CONSTRAINT uq_delivery_notification UNIQUE (exam_id, queued_at),
    CONSTRAINT ck_delivery_status CHECK (status IN ('SENDING', 'RETRY', 'DELIVERED'))
);
CREATE INDEX idx_delivery_recent ON exam_delivery(last_attempt_at);
