-- Some MySQL servers implicitly add ON UPDATE to the first TIMESTAMP column.
-- Upload ordering must never change when a job starts, fails, or completes.
ALTER TABLE analysis_job MODIFY COLUMN created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
ALTER TABLE analysis_job ADD COLUMN input_fingerprint CHAR(64) NULL;
ALTER TABLE analysis_job ADD COLUMN attempt_count INT NOT NULL DEFAULT 0;
ALTER TABLE analysis_job ADD COLUMN retry_at TIMESTAMP(6) NULL DEFAULT NULL;
UPDATE analysis_job SET attempt_count = 1 WHERE status IN ('RUNNING', 'SUCCEEDED', 'FAILED');
CREATE INDEX idx_job_fingerprint ON analysis_job(username, input_fingerprint);
CREATE INDEX idx_job_retry ON analysis_job(status, retry_at, created_at);
