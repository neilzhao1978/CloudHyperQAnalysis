-- HyperQ Workflow: MySQL schema snapshot through Flyway V19
-- Base exported at: 2026-10-12T06:48:49.075163600Z
-- Base source MySQL: 8.0.37; live Flyway: V16
-- Updated on 2026-10-12 with exam_delivery from V17__exam_delivery.sql.
-- Updated on 2026-10-20 with source PDF version fields/table/index from V18/V19.
-- Schema only: no table data, database names, or connection credentials.
-- Live AUTO_INCREMENT counters are omitted.
-- Tables are ordered by foreign-key dependencies.
-- No views, routines, triggers, or events were present.
-- Select an empty target database before importing. See README.md.

SET @hyperq_ddl_character_set_client = @@character_set_client;
SET @hyperq_ddl_character_set_results = @@character_set_results;
SET @hyperq_ddl_collation_connection = @@collation_connection;
SET NAMES utf8mb4;

-- Table: app_user
CREATE TABLE `app_user` (
  `username` varchar(100) COLLATE utf8mb4_unicode_ci NOT NULL,
  `password` varchar(100) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: organization
CREATE TABLE `organization` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(150) COLLATE utf8mb4_unicode_ci NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: exam
CREATE TABLE `exam` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `username` varchar(100) COLLATE utf8mb4_unicode_ci NOT NULL,
  `patient_id` varchar(100) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `patient_name` varchar(255) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `birth_date` date DEFAULT NULL,
  `sex` varchar(16) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `exam_time` datetime(6) DEFAULT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  `org_id` char(36) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `age_years` smallint DEFAULT NULL,
  `exam_date` date DEFAULT NULL,
  `type` varchar(8) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `recording_stem` varchar(255) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `completed_at` timestamp(6) NULL DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_exam_owner` (`username`,`created_at`),
  KEY `idx_exam_org` (`org_id`,`created_at`),
  KEY `idx_exam_match` (`org_id`,`exam_date`,`patient_name`,`age_years`,`sex`),
  KEY `idx_exam_stem` (`org_id`,`recording_stem`),
  CONSTRAINT `exam_ibfk_1` FOREIGN KEY (`username`) REFERENCES `app_user` (`username`),
  CONSTRAINT `fk_exam_organization` FOREIGN KEY (`org_id`) REFERENCES `organization` (`id`),
  CONSTRAINT `ck_exam_type` CHECK ((`type` in (_utf8mb4'Stress',_utf8mb4'Rest',_utf8mb4'both')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: analysis_job
CREATE TABLE `analysis_job` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `username` varchar(100) COLLATE utf8mb4_unicode_ci NOT NULL,
  `original_name` varchar(255) COLLATE utf8mb4_unicode_ci NOT NULL,
  `requested_type` varchar(10) COLLATE utf8mb4_unicode_ci NOT NULL,
  `analysis_type` varchar(10) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `finished_at` timestamp(6) NULL DEFAULT NULL,
  `error_message` varchar(1000) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `exam_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `recording_time` datetime(6) DEFAULT NULL,
  `analysis_duration_ms` bigint DEFAULT NULL,
  `input_fingerprint` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `attempt_count` int NOT NULL DEFAULT '0',
  `retry_at` timestamp(6) NULL DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_job_exam` (`exam_id`),
  KEY `idx_job_owner` (`username`,`created_at`),
  KEY `idx_job_queue` (`status`,`created_at`),
  KEY `idx_job_exam` (`exam_id`),
  KEY `idx_job_recording` (`exam_id`,`analysis_type`,`recording_time`),
  KEY `idx_job_fingerprint` (`username`,`input_fingerprint`),
  KEY `idx_job_retry` (`status`,`retry_at`,`created_at`),
  CONSTRAINT `analysis_job_ibfk_1` FOREIGN KEY (`username`) REFERENCES `app_user` (`username`),
  CONSTRAINT `fk_job_exam` FOREIGN KEY (`exam_id`) REFERENCES `exam` (`id`),
  CONSTRAINT `ck_job_analysis_duration` CHECK ((`analysis_duration_ms` >= 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: api_token
CREATE TABLE `api_token` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `token_value` char(43) COLLATE utf8mb4_unicode_ci NOT NULL,
  `username` varchar(100) COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(10) COLLATE utf8mb4_unicode_ci NOT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `expires_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `revoked_at` timestamp(6) NULL DEFAULT NULL,
  `org_id` char(36) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `token_value` (`token_value`),
  KEY `idx_token_expiry` (`expires_at`),
  KEY `idx_token_owner` (`username`,`created_at`),
  KEY `idx_token_org` (`org_id`),
  CONSTRAINT `api_token_ibfk_1` FOREIGN KEY (`username`) REFERENCES `app_user` (`username`),
  CONSTRAINT `fk_api_token_organization` FOREIGN KEY (`org_id`) REFERENCES `organization` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: artifact_cleanup
CREATE TABLE `artifact_cleanup` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `object_key` varchar(1024) COLLATE utf8mb4_unicode_ci NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: exam_artifact
CREATE TABLE `exam_artifact` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `job_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `file_name` varchar(255) COLLATE utf8mb4_unicode_ci NOT NULL,
  `object_key` varchar(1024) COLLATE utf8mb4_unicode_ci NOT NULL,
  `object_url` varchar(2048) COLLATE utf8mb4_unicode_ci NOT NULL,
  `size_bytes` bigint NOT NULL,
  `exam_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `kind` varchar(10) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'OUTPUT',
  PRIMARY KEY (`id`),
  KEY `idx_artifact_exam` (`exam_id`),
  KEY `idx_artifact_job_kind` (`job_id`,`kind`),
  CONSTRAINT `exam_artifact_ibfk_1` FOREIGN KEY (`job_id`) REFERENCES `analysis_job` (`id`),
  CONSTRAINT `fk_artifact_exam` FOREIGN KEY (`exam_id`) REFERENCES `exam` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: exam_queue
CREATE TABLE `exam_queue` (
  `exam_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `type` varchar(8) COLLATE utf8mb4_unicode_ci NOT NULL,
  `entered_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`exam_id`),
  KEY `idx_exam_queue_entered` (`entered_at`,`exam_id`),
  CONSTRAINT `fk_queue_exam` FOREIGN KEY (`exam_id`) REFERENCES `exam` (`id`) ON DELETE CASCADE,
  CONSTRAINT `ck_queue_type` CHECK ((`type` in (_utf8mb4'Stress',_utf8mb4'Rest',_utf8mb4'both')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: exam_delivery (from Flyway V17)
-- One row per queue notification; queued_at copies exam_queue.entered_at.
CREATE TABLE `exam_delivery` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `exam_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `queued_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL,
  `attempt_count` int NOT NULL DEFAULT '0',
  `last_attempt_at` timestamp(6) NULL DEFAULT NULL,
  `next_attempt_at` timestamp(6) NULL DEFAULT NULL,
  `delivered_at` timestamp(6) NULL DEFAULT NULL,
  `http_status` int DEFAULT NULL,
  `error_message` varchar(1000) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_delivery_notification` (`exam_id`,`queued_at`),
  KEY `idx_delivery_recent` (`last_attempt_at`),
  CONSTRAINT `fk_delivery_exam` FOREIGN KEY (`exam_id`) REFERENCES `exam` (`id`) ON DELETE CASCADE,
  CONSTRAINT `ck_delivery_status` CHECK ((`status` in (_utf8mb4'SENDING',_utf8mb4'RETRY',_utf8mb4'DELIVERED')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: flyway_schema_history
CREATE TABLE `flyway_schema_history` (
  `installed_rank` int NOT NULL,
  `version` varchar(50) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `description` varchar(200) COLLATE utf8mb4_unicode_ci NOT NULL,
  `type` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL,
  `script` varchar(1000) COLLATE utf8mb4_unicode_ci NOT NULL,
  `checksum` int DEFAULT NULL,
  `installed_by` varchar(100) COLLATE utf8mb4_unicode_ci NOT NULL,
  `installed_on` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `execution_time` int NOT NULL,
  `success` tinyint(1) NOT NULL,
  PRIMARY KEY (`installed_rank`),
  KEY `flyway_schema_history_s_idx` (`success`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: uploaded_pdf
CREATE TABLE `uploaded_pdf` (
  `id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `username` varchar(100) COLLATE utf8mb4_unicode_ci NOT NULL,
  `exam_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `file_name` varchar(255) COLLATE utf8mb4_unicode_ci NOT NULL,
  `recording_time` datetime(6) NOT NULL,
  `size_bytes` bigint NOT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL,
  `job_id` char(36) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `analysis_type` varchar(10) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `error_message` varchar(1000) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `attempt_key` varchar(1024) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `retry_at` datetime(6) DEFAULT NULL,
  `local_deleted` tinyint(1) NOT NULL DEFAULT '0',
  `content_sha256` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `staging_id` char(36) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `stem_sha256` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_pdf_source` (`exam_id`,`username`,`stem_sha256`),
  KEY `job_id` (`job_id`),
  KEY `idx_pdf_match` (`exam_id`,`recording_time`),
  KEY `idx_pdf_owner` (`username`,`created_at`),
  KEY `idx_pdf_queue` (`status`,`retry_at`),
  CONSTRAINT `uploaded_pdf_ibfk_1` FOREIGN KEY (`username`) REFERENCES `app_user` (`username`),
  CONSTRAINT `uploaded_pdf_ibfk_2` FOREIGN KEY (`exam_id`) REFERENCES `exam` (`id`),
  CONSTRAINT `uploaded_pdf_ibfk_3` FOREIGN KEY (`job_id`) REFERENCES `analysis_job` (`id`),
  CONSTRAINT `ck_uploaded_pdf_status` CHECK ((`status` in (_utf8mb4'WAITING_XML',_utf8mb4'UPLOADING',_utf8mb4'STORED',_utf8mb4'RETRY',_utf8mb4'DISCARDED'))),
  CONSTRAINT `ck_uploaded_pdf_type` CHECK ((`analysis_type` in (_utf8mb4'REST',_utf8mb4'STRESS')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Table: uploaded_pdf_version (from Flyway V18)
CREATE TABLE `uploaded_pdf_version` (
  `version_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `pdf_id` char(36) COLLATE utf8mb4_unicode_ci NOT NULL,
  `file_name` varchar(255) COLLATE utf8mb4_unicode_ci NOT NULL,
  `size_bytes` bigint NOT NULL,
  `content_sha256` char(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL,
  `job_id` char(36) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `analysis_type` varchar(10) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `archived_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `error_message` varchar(1000) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `attempt_key` varchar(1024) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `retry_at` datetime(6) DEFAULT NULL,
  `local_deleted` tinyint(1) NOT NULL DEFAULT '0',
  `object_key` varchar(1024) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `object_url` varchar(2048) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  PRIMARY KEY (`version_id`),
  KEY `idx_pdf_version_parent` (`pdf_id`,`created_at`),
  KEY `idx_pdf_version_queue` (`status`,`retry_at`),
  CONSTRAINT `fk_pdf_version_parent` FOREIGN KEY (`pdf_id`) REFERENCES `uploaded_pdf` (`id`),
  CONSTRAINT `fk_pdf_version_job` FOREIGN KEY (`job_id`) REFERENCES `analysis_job` (`id`),
  CONSTRAINT `ck_pdf_version_status` CHECK ((`status` in (_utf8mb4'WAITING_XML',_utf8mb4'UPLOADING',_utf8mb4'STORED',_utf8mb4'RETRY',_utf8mb4'DISCARDED'))),
  CONSTRAINT `ck_pdf_version_type` CHECK ((`analysis_type` in (_utf8mb4'REST',_utf8mb4'STRESS')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

SET character_set_client = @hyperq_ddl_character_set_client;
SET character_set_results = @hyperq_ddl_character_set_results;
SET collation_connection = @hyperq_ddl_collation_connection;
