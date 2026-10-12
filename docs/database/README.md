# Database schema snapshot

[schema.sql](schema.sql) contains the current live MySQL DDL, exported on **2026-10-12 at 06:48:49 UTC** from **MySQL 8.0.37**, with **Flyway V16** applied.

The export includes all ten tables: `app_user`, `organization`, `exam`, `analysis_job`, `api_token`, `artifact_cleanup`, `exam_artifact`, `exam_queue`, `flyway_schema_history`, and `uploaded_pdf`. Each definition comes from `SHOW CREATE TABLE` and preserves columns, defaults, indexes, foreign keys, check constraints, storage engines, character sets, and collations. No views, routines, triggers, or scheduled events were present.

The snapshot contains no table rows, patient recordings, credentials, tokens, stored artifact locations, or Flyway history records. Live auto-increment counters are omitted. It contains no database creation/selection or destructive statements. Tables are ordered so referenced tables are created first, keeping foreign-key checks enabled.

## Inspect or import the snapshot

Select an **empty, dedicated MySQL database** in your SQL client, then run `schema.sql`. Use a MySQL version that supports the exported definitions, including enforced check constraints. With a MySQL command-line client installed, run this from the repository root, replacing the example username and database:

```powershell
mysql --default-character-set=utf8mb4 --user=your_user --password --database=your_empty_database --execute="SOURCE docs/database/schema.sql"
```

The command prompts for the password. The script creates the tables and temporarily sets the connection character set to UTF-8, restoring its previous character-set settings afterward. It is intended for inspection or manual schema provisioning; it does not restore existing records.

## Application deployment

For normal application setup and upgrades, use the versioned Flyway migrations rather than importing this snapshot. Start the application against an empty database and let Flyway create the schema and migration history.

Importing the snapshot creates an empty `flyway_schema_history` table. Starting the application against that imported schema without separately configuring its Flyway baseline/history will fail, because Flyway has no record of V1-V16 having run and will attempt migrations against tables that already exist.

Historical allowed values such as `both` and `DISCARDED` remain in the exported constraints because they are present in the live schema. Current application rules still give each distinct XML its own exam and never discard earlier recordings or combine Rest and Stress exams.

## Export verification

The export used a read-only JDBC connection. All ten exported table definitions were compared with a second live `SHOW CREATE TABLE` read, ignoring only live auto-increment counters. No production schema or records were modified.
