-- Servers with implicit TIMESTAMP defaults otherwise add ON UPDATE to the first timestamp column.
ALTER TABLE exam_queue MODIFY COLUMN entered_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
