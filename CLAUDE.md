# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

@AGENTS.md

`AGENTS.md` (imported above) holds the binding domain rules: filename format, exam/PDF matching, duplicate reuse, queueing, and organization rules. `README.md` is the detailed behavior spec. When you change behavior, update the matching README section, since it documents each migration and API route.

## Git workflow

This repository has a single developer. Commit and push directly to `main`; do not create feature branches or pull requests unless asked. If a session starts on another branch, switch to `main` (`git fetch origin main && git checkout -B main origin/main`) before making changes.

## Commands

The project targets **JDK 27** (`java.version` in `pom.xml`) and Spring Boot 4.1.1. The PowerShell scripts expect Windows and use `.tools/jdk-27*` when it exists. On another host with JDK 27 and Maven, call `mvn` directly:

```sh
mvn -B -ntp verify                                   # compile, run all tests, package target/workflow-api-1.0.0-SNAPSHOT.jar
mvn -B -ntp test -Dtest=WorkflowIntegrationTest      # one test class
mvn -B -ntp test -Dtest='WorkflowIntegrationTest#methodName'  # one test method
node --check src/main/resources/static/app.js        # frontend syntax check (also i18n.js)
python scripts/delivery_stub.py --port 8090          # local delivery endpoint; set DELIVERY_ENDPOINT=http://127.0.0.1:8090/exams
```

On Windows: `./scripts/maven.ps1 -B -ntp verify` and `./scripts/start.ps1`. Release packaging uses `./scripts/build-release.ps1` (the `release` Maven profile builds into `target/release-build` without `application.properties`) and is verified by `./scripts/verify-release.ps1`. `./scripts/verify-reports.ps1` runs the real Windows analyzer/report bundles on saved BSPs.

There is no linter or formatter configured.

In a Linux container without JDK 27, `LANG=C.UTF-8 LC_ALL=C.UTF-8 mvn -B -ntp -Djava.version=21 test` runs the suite on JDK 21. The UTF-8 locale is required for the Chinese test filenames, and the Windows-only analyzer tests are skipped.

## Architecture

The service is a single Spring Boot app with four packages under `com.cib.workflow`: `auth`, `jobs`, `delivery`, and `storage`. Persistence uses `JdbcTemplate` with hand-written SQL in `*Repository` classes, not JPA. Schema changes go through Flyway. Most migrations are SQL files in `src/main/resources/db/migration`, but the data-reshaping ones are Java migrations in `src/main/java/db/migration` (V9, V16). Add the next version number after the highest one in either location. Migrations must run on both MySQL and H2 in MySQL mode.

**Auth.** `SecurityConfig` and `AuthService` authenticate requests with opaque bearer tokens stored in plain text in `api_token`. Two kinds of caller exist: the admin, who logs in with a password and can manage organizations and tokens and must pass `orgId` on uploads, and issued API-token users, who are bound to one organization and see only their own jobs. `ExamUploadAccess` resolves which organization an upload belongs to.

**Upload → job pipeline (`jobs`).**
1. `JobController`/`JobService` accept a ZIP and validate it (`ZipExtractor` checks size, entry count, and paths). `ExamMetadataParser` parses demographics from the XML *filename*. `RecordingInspector` detects Stress or Rest from the XML body. `RecordingFingerprint` computes a SHA-256 over XML and waveform bytes to detect identical reuploads. The input XML is stored in COS as an `INPUT` artifact, and the ZIP is kept at `WORK_DIRECTORY/<jobId>/upload.zip` while the job is processed. `JobPackages` archives that ZIP to COS (`analysis_job.package_object_key`) once the job finishes and restores it for retry/reanalysis. `WorkDirectoryCleanup` deletes succeeded job folders right away and failed ones after `app.local-cleanup.failed-retention`; its hourly sweep runs on the worker thread, and deletes go through the synchronized `JobService.discardLocal`. The only copy of a ZIP is never deleted.
2. `JobWorker` is a `@Scheduled` single worker. It holds a file lock on `WORK_DIRECTORY/worker.lock`. It claims jobs from the DB queue (`JobRepository.claimNext`), re-extracts the retained ZIP, and calls `Analyzer.analyze`. It checks that every output is present and non-empty, uploads them to COS, then calls `JobRepository.complete`. That one transaction inserts the `OUTPUT` rows, marks the job `SUCCEEDED`, and calls `ExamQueueRepository.enqueueIfReady`. On failure, the job goes to `RETRY` (four attempts total, 30 s apart) or `FAILED`, and attempted COS keys go to `artifact_cleanup` (handled by `ArtifactCleanup`). The worker checks `jobs.isRunning` between steps so a job that changed state concurrently is abandoned.
3. `NativeAnalyzer` runs the Windows x64 CLIs of the packaged HyperQ desktop suite in `HyperQDesktop/Analyzer {Stress,Rest}/bin` through `ProcessRunner`, with `-hqlab` so analysis bypasses the desktop license. `HyperQDesktop/` is a whole copy of a HyperQDesktop release package's `HyperBio HyperQ Analyzer` folder; replace it with `./scripts/update-desktop.ps1`, never by editing files in it. It passes an argument list, applies a timeout, kills the process tree, and caps logs. It runs the analysis CLI and then the matching report CLI. It refuses to run on non-Windows hosts.
4. `PdfService`/`PdfRepository` handle source PDFs. A PDF is staged in `WORK_DIRECTORY/pending-pdfs` as `WAITING_XML` until an XML with the exact same stem is accepted. It is then uploaded as an `INPUT` artifact, also finishing in a transaction that calls `enqueueIfReady`.
5. `ExamQueueRepository.enqueueIfReady` requires an existing transaction (`Propagation.MANDATORY`). It adds an `exam_queue` row only when the exam's single job succeeded and every required artifact is stored, including the stored exact-stem source PDF.

**Delivery.** `ExamDeliveryWorker` runs its own `exam-delivery` thread (not the shared `@Scheduled` thread, which a long analysis blocks) when `app.delivery.endpoint` is set. It claims due `exam_queue` entries through `ExamDeliveryRepository.claim`, which locks the exam row first and snapshots the exam, job, and artifacts. It POSTs them as `ExamDeliveryPayload` JSON outside any transaction. Only the reply `{"status":"OK","examId":...}` deletes the queue entry, and only the one whose `entered_at` matches the delivered notification. Each queue notification gets one `exam_delivery` row, with retries and exponential backoff. The admin `/api/deliveries` route and the `delivery` field of `/api/exams/recent` derive the UI state, including `WAITING` and `WITHDRAWN`, which are not stored.

**Storage.** `ObjectStore` is the seam for COS. `CosObjectStore` uploads to a private bucket, and downloads go through short-lived signed URLs built from the stored `object_key`.

**Upload agent (`upload-agent/`).** A separate Go module (Go 1.26+, pure Go SQLite via `modernc.org/sqlite`, no cgo) built as a Windows service with `golang.org/x/sys/windows/svc`. `internal/agent` scans two watch folders and considers only files saved today. The save time is the later of creation and modification time (`savedTime`, Windows-specific), in local time, and the day is fixed when a file is first seen. Files already recorded keep uploading on later days. It waits until a file's size and modification time are unchanged for 10 s. It dedupes by file name and SHA-256 in `agent.db`, zips each XML with the `.ful` files it references, and POSTs to `/api/jobs` (`type=AUTO`) or `/api/pdfs` with `orgId` and the Bearer token. Its file-name regex, waveform-reference rules, and size limits mirror `ExamMetadataParser`, `RecordingInspector`, and `ZipExtractor`; change them together. The embedded web UI (`internal/agent/web`, English and Chinese) is on `127.0.0.1:9001`. It never returns the token and refuses non-loopback `Host` headers and non-JSON or cross-origin writes. Test with `cd upload-agent && go test ./...` and `GOOS=windows GOARCH=amd64 go vet ./...`. `upload-agent/installer` holds the PowerShell installer (`install.cmd`/`install.ps1` self-elevate; they install or upgrade in place, register in Apps & features, and add a firewall rule only for a non-loopback UI) and the uninstaller. `build-package.ps1` writes `upload-agent/dist/HyperQUploadAgent-<version>-windows-x64.zip`. The scripts must stay Windows PowerShell 5.1 compatible and ASCII-only: check with `installer/test-common.ps1` and PSScriptAnalyzer with `installer/PSScriptAnalyzerSettings.psd1`.

**UI.** `src/main/resources/static` holds a dependency-free single page (`index.html`, `app.js`, `i18n.js`). Every user-visible string needs both English and Simplified Chinese entries in `i18n.js`.

## Tests

- `WorkflowIntegrationTest` holds most behavioral coverage. It is a large `@SpringBootTest` with MockMvc and the `test` profile, which uses H2 in MySQL mode and `app.worker-enabled: false`. Its nested `Fakes` config replaces `Analyzer` with `TestAnalyzer` (switchable flags for failures and empty reports) and `ObjectStore` with the in-memory `TestStorage`. Tests advance processing by calling `worker.process(...)`/`tick()` directly instead of relying on the scheduler. Extend this class and its fakes for new pipeline behavior.
- Delivery tests in `WorkflowIntegrationTest` POST to a real loopback `HttpServer` (`Receiver`, with a switchable `reply` function) configured through `@DynamicPropertySource`, and call `delivery.deliverDue()` directly. `ExamDeliveryThreadTest` runs the real background workers end to end.
- `ExamMigrationTest`/`SingleXmlExamMigrationTest` exercise migrations against prepared historical data. `HttpServerTest` starts a real Tomcat on a random port.
- Tests must never contact a real MySQL database, COS bucket, or analyzer license.
- `DesktopBundleTest` checks that the default executable paths in `application.yml` resolve into the tracked `HyperQDesktop` folder.
