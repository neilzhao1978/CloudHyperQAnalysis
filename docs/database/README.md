# Database schema snapshot

[schema.sql](schema.sql) contains the MySQL schema through **Flyway V17**. Its base was exported on **2026-10-12 at 06:48:49 UTC** from **MySQL 8.0.37**, with **Flyway V16** applied. On the same date, the `exam_delivery` definition was added from [V17__exam_delivery.sql](../../src/main/resources/db/migration/V17__exam_delivery.sql) in the newly pulled code. The live database was still at V16 when this update was prepared.

The script includes eleven tables: `app_user`, `organization`, `exam`, `analysis_job`, `api_token`, `artifact_cleanup`, `exam_artifact`, `exam_queue`, `exam_delivery`, `flyway_schema_history`, and `uploaded_pdf`. The ten base definitions come from `SHOW CREATE TABLE` and preserve columns, defaults, indexes, foreign keys, check constraints, storage engines, character sets, and collations. No views, routines, triggers, or scheduled events were present.

`exam_delivery` stores one row per queue notification, identified by the unique pair `(exam_id, queued_at)`. It records `SENDING`, `RETRY`, or `DELIVERED` status, attempt count, attempt/retry/delivery timestamps, HTTP status, and the last error. Its exam foreign key cascades on deletion, and `idx_delivery_recent` indexes `last_attempt_at`. Timestamp defaults match V17 and do not acquire an implicit `ON UPDATE` clause. The table uses the same InnoDB engine and `utf8mb4_unicode_ci` collation as the base tables.

The snapshot contains no table rows, patient recordings, credentials, tokens, stored artifact locations, or Flyway history records. Live auto-increment counters are omitted. It contains no database creation/selection or destructive statements. Tables are ordered so referenced tables are created first, keeping foreign-key checks enabled.

## Inspect or import the snapshot

Select an **empty, dedicated MySQL database** in your SQL client, then run `schema.sql`. Use a MySQL version that supports the exported definitions, including enforced check constraints. With a MySQL command-line client installed, run this from the repository root, replacing the example username and database:

```powershell
mysql --default-character-set=utf8mb4 --user=your_user --password --database=your_empty_database --execute="SOURCE docs/database/schema.sql"
```

The command prompts for the password. The script creates the tables and temporarily sets the connection character set to UTF-8, restoring its previous character-set settings afterward. It is intended for inspection or manual schema provisioning; it does not restore existing records.

## Application deployment

For normal application setup and upgrades, use the versioned Flyway migrations rather than importing this snapshot. Start the application against an empty database and let Flyway create the schema and migration history.

Importing the snapshot creates an empty `flyway_schema_history` table. Starting the application against that imported schema without separately configuring its Flyway baseline/history will fail, because Flyway has no record of V1-V17 having run and will attempt migrations against tables that already exist.

For an existing application database at V16, start the updated application to let Flyway apply V17 and create `exam_delivery`; do not run this full snapshot against that populated database.

Historical allowed values such as `both` and `DISCARDED` remain in the exported constraints because they are present in the live schema. Current application rules still give each distinct XML its own exam and never discard earlier recordings or combine Rest and Stress exams.

## Export verification

The base export used a read-only JDBC connection. All ten exported table definitions were compared with live `SHOW CREATE TABLE` reads, ignoring only live auto-increment counters. The added table was checked against V17's columns, defaults, keys, constraints, and index. All eleven `CREATE TABLE` statements passed MySQL server syntax validation using `PREPARE` without executing the DDL, and foreign-key dependency order was verified. No production schema or records were modified.
