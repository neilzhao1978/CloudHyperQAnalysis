-- COS key of the recording's original upload ZIP (XML plus waveforms), archived once the job
-- finishes so the local copy in WORK_DIRECTORY can be removed. NULL = not archived yet.
ALTER TABLE analysis_job ADD COLUMN package_object_key VARCHAR(1024) NULL;
