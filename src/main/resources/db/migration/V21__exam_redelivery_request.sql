-- Persist the administrator's action before the delivery worker starts sending.
-- A completed notification accepts one redelivery request; repeating it is idempotent.
CREATE TABLE exam_redelivery_request (
    id CHAR(36) PRIMARY KEY,
    previous_delivery_id CHAR(36) NOT NULL,
    exam_id CHAR(36) NOT NULL,
    queued_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    requested_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    requested_by VARCHAR(100) NOT NULL,
    CONSTRAINT fk_redelivery_previous FOREIGN KEY (previous_delivery_id) REFERENCES exam_delivery(id) ON DELETE CASCADE,
    CONSTRAINT fk_redelivery_exam FOREIGN KEY (exam_id) REFERENCES exam(id) ON DELETE CASCADE,
    CONSTRAINT uq_redelivery_previous UNIQUE (previous_delivery_id),
    CONSTRAINT uq_redelivery_notification UNIQUE (exam_id, queued_at)
);
