CREATE TABLE exam_queue (
    exam_id CHAR(36) PRIMARY KEY,
    type VARCHAR(8) NOT NULL,
    entered_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_queue_exam FOREIGN KEY (exam_id) REFERENCES exam(id) ON DELETE CASCADE,
    CONSTRAINT ck_queue_type CHECK (type IN ('Stress', 'Rest', 'both'))
);
CREATE INDEX idx_exam_queue_entered ON exam_queue(entered_at, exam_id);

-- Queue existing exams only when every retained XML has its source PDF and generated results.
INSERT INTO exam_queue(exam_id, type, entered_at)
SELECT e.id, e.type, CURRENT_TIMESTAMP FROM exam e
WHERE e.type IN ('Stress', 'Rest', 'both')
  AND EXISTS (SELECT 1 FROM analysis_job j WHERE j.exam_id = e.id AND j.status <> 'DISCARDED')
  AND NOT EXISTS (
      SELECT 1 FROM analysis_job j WHERE j.exam_id = e.id AND j.status <> 'DISCARDED'
        AND (j.status <> 'SUCCEEDED' OR j.analysis_type IS NULL OR j.analysis_type NOT IN ('REST', 'STRESS')
          OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
              AND a.kind = 'INPUT' AND LOWER(a.file_name) LIKE '%.xml' AND a.size_bytes > 0)
          OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
              AND a.kind = 'OUTPUT' AND RIGHT(LOWER(a.file_name), 4) = '_bsp' AND a.size_bytes > 0)
          OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
              AND a.kind = 'OUTPUT' AND LOWER(a.file_name) LIKE '%.pdf' AND a.size_bytes > 0)
          OR NOT EXISTS (SELECT 1 FROM exam_artifact a WHERE a.job_id = j.id AND a.exam_id = e.id
              AND a.kind = 'OUTPUT' AND LOWER(a.file_name) LIKE '%.xlsx' AND a.size_bytes > 0)
          OR NOT EXISTS (SELECT 1 FROM uploaded_pdf p JOIN exam_artifact a ON a.id = p.id
              WHERE p.job_id = j.id AND p.exam_id = e.id AND p.status = 'STORED'
                AND p.analysis_type = j.analysis_type AND p.recording_time = j.recording_time
                AND a.job_id = j.id AND a.exam_id = e.id AND a.kind = 'INPUT'
                AND LOWER(a.file_name) LIKE '%.pdf' AND a.size_bytes > 0))
  )
  AND NOT EXISTS (SELECT 1 FROM uploaded_pdf p WHERE p.exam_id = e.id AND p.status NOT IN ('STORED', 'DISCARDED'));
