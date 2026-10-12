ALTER TABLE exam ADD COLUMN exam_date DATE NULL;
ALTER TABLE exam ADD COLUMN type VARCHAR(8) NULL;
ALTER TABLE exam ADD CONSTRAINT ck_exam_type CHECK (type IN ('Stress', 'Rest', 'both'));
UPDATE exam SET exam_date = CAST(exam_time AS DATE);
CREATE INDEX idx_exam_match ON exam(org_id, exam_date, patient_name, age_years, sex);

ALTER TABLE analysis_job ADD COLUMN recording_time DATETIME(6) NULL;
UPDATE analysis_job SET recording_time =
    (SELECT exam_time FROM exam WHERE exam.id = analysis_job.exam_id);
CREATE INDEX idx_job_recording ON analysis_job(exam_id, analysis_type, recording_time);

UPDATE exam SET type = CASE
    WHEN EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = exam.id AND j.analysis_type = 'STRESS')
     AND EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = exam.id AND j.analysis_type = 'REST') THEN 'both'
    WHEN EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = exam.id AND j.analysis_type = 'STRESS') THEN 'Stress'
    WHEN EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = exam.id AND j.analysis_type = 'REST') THEN 'Rest'
    ELSE NULL
END;

-- Keep deletion requests until COS confirms removal, including across service restarts.
CREATE TABLE artifact_cleanup (
    id CHAR(36) PRIMARY KEY,
    object_key VARCHAR(1024) NOT NULL
);
