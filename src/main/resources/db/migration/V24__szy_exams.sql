-- Allow SZY exams (direct .pdf uploads stored in COS and delivered without ECG analysis).
ALTER TABLE exam DROP CONSTRAINT ck_exam_type;
ALTER TABLE exam ADD CONSTRAINT ck_exam_type CHECK (type IN ('Stress', 'Rest', 'both', 'CCT', 'SZY'));

ALTER TABLE exam_queue DROP CONSTRAINT ck_queue_type;
ALTER TABLE exam_queue ADD CONSTRAINT ck_queue_type CHECK (type IN ('Stress', 'Rest', 'both', 'CCT', 'SZY'));
