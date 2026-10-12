ALTER TABLE exam ADD COLUMN recording_stem VARCHAR(255) NULL;
ALTER TABLE exam ADD COLUMN completed_at TIMESTAMP(6) NULL DEFAULT NULL;
CREATE INDEX idx_exam_stem ON exam(org_id, recording_stem);
