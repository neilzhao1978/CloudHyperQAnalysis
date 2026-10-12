ALTER TABLE output_artifact RENAME TO exam_artifact;
ALTER TABLE exam_artifact ADD COLUMN kind VARCHAR(10) NOT NULL DEFAULT 'OUTPUT';
CREATE INDEX idx_artifact_job_kind ON exam_artifact(job_id, kind);
