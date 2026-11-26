# Repository Guidelines

## Project Structure & Module Organization

This standalone project uses Java 27 and Spring Boot 4.1.1. Application code lives in `src/main/java/com/cib/workflow`: `auth` handles login and API tokens, `jobs` handles ZIP validation and analyzer execution, `delivery` sends finished exams to the configured endpoint, and `storage` integrates Tencent Cloud COS. The dependency-free UI is in `src/main/resources/static`; Flyway migrations are in `src/main/resources/db/migration`. Tests live in `src/test/java`.

`upload-agent` is a separate Go module: a Windows service that watches folders on clinic computers and uploads recordings through `/api/jobs` and `/api/pdfs`. Keep its file-name rules and ZIP packaging in step with `ExamMetadataParser`, `RecordingInspector`, and `ZipExtractor`.

`HyperQDesktop` is a whole copy of the packaged HyperQ desktop suite (`Analyzer Stress`, `Analyzer Rest`, `System`, x64); the service runs its analysis CLIs with `-hqlab`, which bypasses the desktop license. The old x86 bundles in `executables/` are unused. `scripts` provides build, startup, and bundle-copy helpers. `docs/workspace.png` shows the UI. Generated build output and the portable JDK are in ignored `target` and `.tools` directories.

## Build, Test, and Development Commands

Run commands from this project directory:

- `./scripts/maven.ps1 -B -ntp verify`: compile, run tests, and package the application using the portable JDK when available.
- `./scripts/start.ps1`: launch the packaged application after setting the environment variables documented in `README.md`.
- `node --check src/main/resources/static/app.js`: check frontend JavaScript syntax.
- `./scripts/update-desktop.ps1 [-Source <HyperBio HyperQ Analyzer folder>]`: replace `HyperQDesktop` with a new HyperQDesktop release package (default: the newest one in `..\HyperQDesktop\package`).

## Coding Style & Naming Conventions

Use four-space indentation in Java, `PascalCase` classes, and `camelCase` members. Match surrounding JavaScript style. Keep authentication, processing, persistence, and storage responsibilities separate. Use argument lists for executable invocation; never concatenate uploaded values into shell commands.

## Testing Guidelines

Name tests `*Test.java`. The suite covers authentication, ownership, ZIP safety, processing failures, executable timeouts, waveform paths, and real HTTP startup. Tests use H2 and controlled analyzer/COS substitutes. Validate actual recording analysis separately with a MySQL database and COS bucket.

## Commit & Pull Request Guidelines

Use specific imperative subjects, such as `Fix Rest waveform resolution`. Describe behavior changes and validation. Include screenshots for UI changes and document configuration or executable-bundle changes.

## Security & Configuration

Keep credentials in environment variables. Do not commit patient recordings, tokens, generated reports, or failed-job data. Preserve private COS access and per-user job authorization. Update the desktop suite through `scripts/update-desktop.ps1` rather than modifying binaries manually.

Recording XML filenames must follow `patientName-yyyyMMdd-HHmmss-age岁-gender.xml` or `patientName-yyyyMMdd-HHmmss-gender-age岁.xml`, such as `郭四姣-20260930-115403-51岁-女.xml` or `郭四姣-20260930-115403-女-51岁.xml`. Use the filename for exam demographics and preserve its exact stem, including field order. Store COS artifacts under the organization ID and the filename stem.

Source PDFs follow the same format with `.pdf`. Stage them in `WORK_DIRECTORY/pending-pdfs` until an XML with the exact same filename stem identifies their type; record stored current PDFs as `INPUT` artifacts. Keep one logical PDF per exam/uploader/exact stem, reuse identical current bytes, and replace changed bytes while retaining private version history. Only current versions participate in exam completion and delivery. PDF access stays with the PDF uploader and organization.

Each distinct XML recording has its own exam, regardless of patient/date/type or upload order. Identical XML/waveform reuploads by the same user in the same organization reuse the existing exam/job. Never discard an earlier recording or combine Rest and Stress exams. Queue each exam only after analysis outputs and its exact-stem source PDF are stored. Organization CRUD is admin-only; preserve referenced organizations and their patient/token data.
