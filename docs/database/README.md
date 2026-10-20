# Database schema snapshot

[schema.sql](schema.sql) contains the MySQL schema through **Flyway V19**. Its base was exported on **2026-10-12 at 06:48:49 UTC** from **MySQL 8.0.37**, with **Flyway V16** applied. The `exam_delivery` definition was added from V17 on the same date. On **October 20, 2026**, the source-PDF version fields, table, unique index, and receipt timestamp definition were added from V18/V19. These additions are migration-derived, not a new live database export.

The script includes twelve tables: `app_user`, `organization`, `exam`, `analysis_job`, `api_token`, `artifact_cleanup`, `exam_artifact`, `exam_queue`, `exam_delivery`, `flyway_schema_history`, `uploaded_pdf`, and `uploaded_pdf_version`. The ten base definitions come from `SHOW CREATE TABLE`, with the versioned PDF schema changes applied. No views, routines, triggers, or scheduled events were present in the base export.

`exam_delivery` stores one row per queue notification, identified by the unique pair `(exam_id, queued_at)`. It records `SENDING`, `RETRY`, or `DELIVERED` status, attempt count, attempt/retry/delivery timestamps, HTTP status, and the last error. Its exam foreign key cascades on deletion, and `idx_delivery_recent` indexes `last_attempt_at`. Timestamp defaults match V17 and do not acquire an implicit `ON UPDATE` clause. The table uses the same InnoDB engine and `utf8mb4_unicode_ci` collation as the base tables.

The snapshot contains no table rows, patient recordings, credentials, tokens, stored artifact locations, or Flyway history records. Live auto-increment counters are omitted. It contains no database creation/selection or destructive statements. Tables are ordered so referenced tables are created first, keeping foreign-key checks enabled.

`uploaded_pdf` holds one current logical PDF per `(exam_id, username, stem_sha256)`; the SHA-256 of the exact filename stem avoids case-insensitive filename grouping. `content_sha256` detects duplicate bytes, and `staging_id` identifies the current version's temporary directory. Receipt timestamps do not change during status updates. `uploaded_pdf_version` retains replaced versions, their storage/retry state, staging IDs, and private COS keys/URLs. V19 consolidates legacy duplicate rows, preserving their old objects and staged files as history; only the current version remains in `exam_artifact`.

## Inspect or import the snapshot

Select an **empty, dedicated MySQL database** in your SQL client, then run `schema.sql`. Use a MySQL version that supports the exported definitions, including enforced check constraints. With a MySQL command-line client installed, run this from the repository root, replacing the example username and database:

```powershell
mysql --default-character-set=utf8mb4 --user=your_user --password --database=your_empty_database --execute="SOURCE docs/database/schema.sql"
```

The command prompts for the password. The script creates the tables and temporarily sets the connection character set to UTF-8, restoring its previous character-set settings afterward. It is intended for inspection or manual schema provisioning; it does not restore existing records.

## Application deployment

For normal application setup and upgrades, use the versioned Flyway migrations rather than importing this snapshot. Start the application against an empty database and let Flyway create the schema and migration history.

Importing the snapshot creates an empty `flyway_schema_history` table. Starting the application against that imported schema without separately configuring its Flyway baseline/history will fail, because Flyway has no record of V1-V19 having run and will attempt migrations against tables that already exist.

For an existing application database, start the updated application to let Flyway apply its pending migrations, including V18/V19; do not run this full snapshot against a populated database. Back up the database before upgrading.

Historical allowed values such as `both` and `DISCARDED` remain in the exported constraints because they are present in the live schema. Current application rules still give each distinct XML its own exam and never discard earlier recordings or combine Rest and Stress exams.

## Export verification

The base export used a read-only JDBC connection. All ten exported table definitions were compared with live `SHOW CREATE TABLE` reads, ignoring only live auto-increment counters. The V17 addition and the then-current eleven statements passed MySQL server syntax validation using `PREPARE` without executing the DDL. V18/V19 are covered by H2 MySQL-mode migration and workflow tests, including legacy duplicate consolidation, ownership boundaries, replacement, and interrupted uploads. The October 20 changes have not been applied to or verified against the production MySQL database. No production schema or records were modified while preparing this update.
