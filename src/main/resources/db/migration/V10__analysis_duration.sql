ALTER TABLE analysis_job ADD COLUMN analysis_duration_ms BIGINT NULL;
ALTER TABLE analysis_job ADD CONSTRAINT ck_job_analysis_duration CHECK (analysis_duration_ms >= 0);
