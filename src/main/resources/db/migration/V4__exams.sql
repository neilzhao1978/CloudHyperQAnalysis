CREATE TABLE exam (
    id CHAR(36) PRIMARY KEY,
    username VARCHAR(100) NOT NULL,
    patient_id VARCHAR(100),
    patient_name VARCHAR(255),
    birth_date DATE,
    sex VARCHAR(16),
    exam_time DATETIME(6),
    created_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (username) REFERENCES app_user(username)
);
CREATE INDEX idx_exam_owner ON exam(username, created_at);

INSERT INTO exam(id, username, created_at)
SELECT id, username, created_at FROM analysis_job;

ALTER TABLE analysis_job ADD COLUMN exam_id CHAR(36) NULL;
UPDATE analysis_job SET exam_id = id;
ALTER TABLE analysis_job MODIFY COLUMN exam_id CHAR(36) NOT NULL;
ALTER TABLE analysis_job ADD CONSTRAINT fk_job_exam FOREIGN KEY (exam_id) REFERENCES exam(id);
CREATE INDEX idx_job_exam ON analysis_job(exam_id);

ALTER TABLE output_artifact ADD COLUMN exam_id CHAR(36) NULL;
UPDATE output_artifact SET exam_id =
    (SELECT exam_id FROM analysis_job WHERE analysis_job.id = output_artifact.job_id);
ALTER TABLE output_artifact MODIFY COLUMN exam_id CHAR(36) NOT NULL;
ALTER TABLE output_artifact ADD CONSTRAINT fk_artifact_exam FOREIGN KEY (exam_id) REFERENCES exam(id);
CREATE INDEX idx_artifact_exam ON output_artifact(exam_id);
