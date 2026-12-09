# HyperQCloud

A standalone Windows service for Stress and Rest recording analysis. It includes an administrator web workspace, expiring bearer tokens, a persistent job queue, Tencent Cloud COS artifact storage, and MySQL metadata. This project lives in `E:\git\HyperQCloud`; the legacy application remains separately in `E:\Workflow`.

The interface supports English and Simplified Chinese. On page load it chooses the first supported language in the browser's preferred-language list; Chinese language variants use Simplified Chinese, and unsupported languages fall back to English. Login, uploads, tokens, exam types/statuses, dates, durations, and known error messages use the selected language. Uploaded filenames, patient names, and organization names retain their original text. `docs/chinese-exams.png` shows the Chinese exam list with synthetic data.

The server workspace has six focused pages: **Exams** (the landing page), **Upload files**, **Delivery activity**, **Organizations**, **API tokens**, and **My session**. Sidebar navigation becomes a compact menu on mobile. Hash routes such as `/#/deliveries` support direct links and browser Back/Forward without losing the in-memory session. Upload guidance and the administrator session token have their own pages.

All four record lists have page counts, numbered pages, Previous/Next, and 10/20/50 records per page. Desktop controls also include First/Last. Controls appear above and below each list; the selected page and size survive navigation and refresh. Exams and delivery activity use server pagination. Organizations and tokens paginate their complete existing API lists locally and support search by organization name/ID or token user/organization. Creation forms expand within the relevant page. Empty results and load errors are shown inline; a failed page request keeps the last successful results. Automatic refresh is disabled on every server workspace page. Data loads when opening a page, using its Refresh or pagination controls, or completing an action; idle pages do not send periodic requests.

The screenshots use synthetic fixtures: [Exams](docs/workspace-redesign.png), [Upload files](docs/workspace-upload.png), [Delivery activity](docs/workspace-deliveries.png), and [Chinese mobile layout](docs/workspace-mobile-zh.png). Run `node scripts/test-workspace-ui.cjs` with Playwright on `NODE_PATH` (optionally `BROWSER_CHANNEL=msedge`) to verify navigation, pagination, upload controls, organization/token actions, retry races, localization, and session cleanup without connecting to production data.

Clinic computers can upload automatically with the **HyperQ Upload Agent**, a Windows service in [`upload-agent/`](upload-agent/README.md). It watches two folders, zips each correctly named XML saved that day with its referenced waveforms, uploads it and its source PDF with the configured organization ID and API token, and keeps an upload history in SQLite. Its settings page is at `http://localhost:9001`. `upload-agent/installer/build-package.ps1` builds a ZIP whose `install.cmd` installs or upgrades it. See the [Upload Agent user guide](docs/upload-agent-guide.md) for installation, configuration, and troubleshooting.

## Stack and prerequisites

- JDK **27**, Spring Boot **4.1.1**, Tencent COS Java SDK **5.6.281**. Versions were checked against published release metadata on October 7, 2026. Spring Boot manages Spring Security, JDBC, Flyway, Jackson, and MySQL Connector/J versions.
- Maven 3.9+, MySQL 8.4 or newer, and a private Tencent COS bucket.
- Windows with .NET Framework 4.8 and the native prerequisites/licensing required by the supplied x86 analyzers. The Java process can be x64; each analyzer is a separate x86 process.

The service uses Tomcat's NIO2 connector. This avoids a selector wakeup socket failure observed with JDK 27 on this Windows host; real HTTP startup is covered by an integration test.

## Configure and run

Create a dedicated database and user. Do not point this application at the legacy application's database. Flyway creates `app_user`, `organization`, `api_token`, `exam`, `analysis_job`, `exam_artifact`, `uploaded_pdf`, `exam_queue`, `exam_delivery`, `exam_redelivery_request`, and `artifact_cleanup` on startup.

The schema-only MySQL script is available in [docs/database/schema.sql](docs/database/schema.sql), with [export details and import instructions](docs/database/README.md). It combines the live V16 export from October 12, 2026 with schema changes through Flyway V19. Use Flyway migrations for normal application deployment.

```sql
CREATE DATABASE workflow_api CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'workflow'@'localhost' IDENTIFIED BY 'replace-with-a-strong-password';
GRANT ALL PRIVILEGES ON workflow_api.* TO 'workflow'@'localhost';
```

In PowerShell, from this project directory:

```powershell
$env:DB_URL = 'jdbc:mysql://localhost:3306/workflow_api?connectionTimeZone=UTC'
$env:DB_USER = 'workflow'
$env:DB_PASSWORD = '<database password>'
$env:ADMIN_USERNAME = 'admin'
$env:ADMIN_PASSWORD = '<a unique password of 12-100 characters>'
$env:COS_REGION = 'ap-guangzhou'
$env:COS_BUCKET = 'cloud-hyperq-analysis-1259366620'
$env:COS_SECRET_ID = '<secret ID>'
$env:COS_SECRET_KEY = '<secret key>'
./scripts/maven.ps1 -B -ntp verify
./scripts/start.ps1
```

Open [http://localhost:8080](http://localhost:8080). Only the configured admin can sign in with a password. The admin can issue and revoke API tokens for named users and choose each expiry. Token values and the admin password are stored as plain text in MySQL. The initial admin account is created when it is missing; changing `ADMIN_PASSWORD` later does not reset an existing password. A login token expires after eight hours by default, and signing out revokes it. The page keeps its login token only in memory, so a page reload requires another login.

Flyway migration V2 replaces the old hashed-token table, invalidating previously issued tokens. Existing admin password hashes are converted to plain text on the first successful admin login. Users created for API tokens have no password and cannot sign in.

Flyway V4 gives each existing job an exam with the same UUID and links its existing artifacts to that exam. Older recordings have no parsed patient details because their input XML was not retained in the database.

Flyway V5 adds `exam.org_id` with a foreign key to `organization`. Historical exams remain unassigned because their organization was not recorded. New exams require an organization: API tokens use their assigned organization, and admin uploads select one explicitly.

Flyway V6 renames `output_artifact` to `exam_artifact` and marks existing rows as `OUTPUT`. Each new job also stores its input XML as an `INPUT` artifact in private COS when the job is accepted. The input remains available if analysis fails.

Flyway V7 adds `exam.age_years`. New exam demographics come from the recording XML's filename; the XML body is still inspected for recording type, waveform references, and safe parsing. Existing birth dates and patient IDs remain available for historical exams, but new filenames do not supply them.

Flyway V11 adds `uploaded_pdf` to track source PDFs, their matching exam/XML, local staging, and COS storage status. A PDF-only exam has a null `type` until XML arrives.

Flyway V12 adds `exam_queue` with one row per finished exam: `exam_id` (primary key referencing `exam`), `type` (`Stress`, `Rest`, or `both`), and `entered_at` (UTC entry time). The migration queues existing exams that already meet the completion requirements.

Flyway V13 keeps `exam_queue.entered_at` stable when the type changes, including on MySQL servers with automatic timestamp defaults.

Flyway V14 keeps job creation timestamps stable and adds recording fingerprints, retry attempt counts, and scheduled retry times.

Flyway V17 adds `exam_delivery`, which records each attempt to send a finished exam to the configured delivery endpoint. See [Exam delivery](#exam-delivery). Flyway V21 adds `exam_redelivery_request` to persist each administrator redelivery request, including the requester, request time, original delivery ID, exam ID, and new queue timestamp.

Flyway V18/V19 add source-PDF version history and consolidate existing duplicate PDFs by exam, uploader, and exact filename stem. The newest received row remains current; older COS locations and pending staged files are preserved in `uploaded_pdf_version`. No historical COS objects are deleted. Existing rows have no content hash, so their first reupload may create a history version even when the bytes are identical. Subsequent uploads use SHA-256 to reuse identical current bytes. PDF receipt timestamps no longer change during status or local-cleanup updates.

The scripts use the locally downloaded `.tools/jdk-27*` when present, otherwise your installed JDK. On another machine, install JDK 27 and Maven and set `JAVA_HOME`. You can also run `mvn verify` and `java -jar target/hyperq-cloud-1.0.0-SNAPSHOT.jar` directly. Always start from this project directory or configure absolute paths.

Optional environment variables: `PORT`, `WORK_DIRECTORY`, `STRESS_EXECUTABLE`, `REST_EXECUTABLE`, `COS_PREFIX`, `DELIVERY_ENDPOINT`, and `DELIVERY_TOKEN` (see [Exam delivery](#exam-delivery)). The matching report CLI must be beside each configured analysis executable. Other limits are in `src/main/resources/application.yml`. Put credentials in your deployment environment, never source control. Use HTTPS for remote access, and run the service with a dedicated Windows account that can access its working directory, the `HyperQDesktop` folder, and the **Microsoft Print to PDF** printer. The Windows Print Spooler must be running. The COS account needs object upload, download, and delete permissions within the configured prefix. Keep the bucket private; downloads use authorized, ten-minute signed URLs. MySQL stores stable object URLs and keys, not expiring signatures.

## Portable Windows release

Run `./scripts/build-release.ps1` on the build machine (Windows x64 JDK 27, Maven 3.9+, Go 1.26+, and PowerShell 7). It runs the complete Java and Upload Agent test suites using the `release` Maven profile for Java, builds a separate JAR under `target/release-build` without private `application.properties`, creates a bundled Java runtime, and packages the git-tracked `HyperQDesktop` folder (see [Analyzer execution](#analyzer-execution)). The ZIP also includes an `upload-agent` folder with the Windows x64 agent, installation/uninstallation scripts, and user guide; copy that folder to clinic computers and run its `install.cmd`. The x64 desktop suite needs no separate Visual C++ runtime. The development JAR and running service are unaffected. The ZIP and SHA-256 sidecar are written to `target/releases`.

`build-release.ps1` and `maven.ps1` use `mvn.cmd` from PATH, or else the portable Maven in `.tools/apache-maven-*`. Extract the release to a short folder such as `D:\HyperQCloud`: the desktop suite's deepest files sit about 140 characters below the package folder, and `check.cmd` stops with a clear message when full paths would reach Windows' 260-character limit.

Use `./scripts/build-release.ps1 -SkipTests` to build the deployment ZIP without compiling/running Java tests or running Upload Agent tests. The release manifest records whether tests were skipped. Package assembly still excludes private configuration and refuses recordings, logs, or licences tracked in `HyperQDesktop`; extracted-package and live acceptance checks are separate commands.

Analyzer settings come from the desktop package: `HyperQDesktop/Analyzer Stress/Config/bsp.properties` and `HyperQDesktop/Analyzer Rest/Config/bsp.properties`. The release only rewrites their `FILES_DIRECTORY` and `PDF_DIRECTORY` to relative defaults.

On the destination, extract the ZIP, copy `config/environment.example.json` to `config/environment.json` and supply your deployment settings, run `check.cmd`, and launch `start.cmd` (or `start.cmd --log-delivery-json` to record sent/received delivery JSON payloads in the console and `logs/service.log`). The launch scripts use Windows PowerShell 5.1 and the included Java runtime, so Java, Maven, PowerShell 7, Node.js, Python, the .NET SDK, and Excel do not need separate installation. Environment variables override values in the optional JSON file; keep that configured file private. See the package's `README.txt` for configuration, stopping, data retention, and upgrades.

The portable launcher uses `data\java-sockets` for Java's temporary sockets to avoid selector/HTTP-client startup failures observed with the Windows system TEMP folder. Release tests and the extracted-package verification also use dedicated socket directories; the extracted package is checked from a path containing spaces and Chinese characters.

The analyzers still require **Windows .NET Framework 4.8+, Microsoft Print to PDF, and a running Print Spooler**. They need no desktop license: analysis runs with `-hqlab`. These are Windows/driver requirements, not application-private libraries, so this architecture is not fully independent of operating-system components. MySQL 8.4+ and Tencent COS must be reachable; MySQL may run on another server. Startup checks identify missing Windows components. No patient data, local secrets, license files, existing logs, generated reports, or debug symbols are copied into the release. Algorithm settings and binary hashes are preserved; analyzer GUI data/report paths are changed to relative defaults in the package only.

Build-machine verification: `./scripts/verify-release.ps1 -ReleaseZip <release.zip>` extracts to a temporary path with spaces and Chinese characters, checks hashes and private-data exclusions, and starts the bundled runtime with a restricted PATH and an isolated H2 database. It needs the test H2 JAR in the local Maven cache (or `-H2Jar`). It makes no production database/COS changes. To verify actual report generation from the extracted runtime, use `./scripts/verify-reports.ps1 -BundleDirectory <extracted-release-directory> -StressBsp <saved-stress-bsp> -RestBsp <saved-rest-bsp>`; it uses temporary saved-recording copies.

## API

See the [complete API reference](docs/api-reference.md) for server endpoints, request formats, Upload Agent local APIs, and outbound delivery acknowledgements.

| Method and route | Purpose |
| --- | --- |
| `POST /api/auth/token` | Admin password login; JSON `{ "username": "...", "password": "..." }` returns an admin `accessToken`, `tokenType`, and `expiresAt` |
| `POST /api/auth/logout` | Revoke the current admin login token |
| `GET /api/organizations` | Admin-only list of organizations available for token issuance and exam uploads |
| `GET /api/organizations/{id}` | Admin-only organization details and exam/token counts |
| `POST /api/organizations` | Admin-only create; JSON `{ "id": "clinic-01", "name": "Clinic name" }`; omit `id` to generate a UUID |
| `PUT /api/organizations/{id}` | Admin-only edit; JSON `{ "id": "new-clinic-id", "name": "New name" }`; omit `id` to retain it. Linked exams and tokens follow ID changes |
| `DELETE /api/organizations/{id}` | Admin-only delete of an organization with no exams or issued tokens; otherwise `409` |
| `GET /api/tokens` | Admin-only list of issued API tokens, their users, expiry, and revocation state |
| `POST /api/tokens` | Admin-only issue; JSON `{ "username": "...", "orgId": "<organization ID>", "expiresAt": "2026-10-09T12:00:00Z" }`, or replace `orgId` with `"organizationName": "New organization"` to create one; expiry defaults to eight hours |
| `DELETE /api/tokens/{id}` | Admin-only revoke of an issued API token |
| `GET /api/exams` | Latest 100 exams visible to the caller, including `orgId`, patient name, age, sex, exam time, and whether Rest or Stress jobs are present |
| `GET /api/exams/recent` | Latest 20 visible exams by exam time (newest first); admins see exam summaries from all uploaders/organizations, API-token users see only their own organization's exams they contributed to. Each has authorized recordings/input/output metadata and current `delivery` state (or `null`); other uploaders' recordings and PDFs remain excluded |
| `GET /api/exams/history?page=0&size=20` | Same visibility and ordering as `/recent`, with zero-based pagination and optional size (1–100, default 20). Returns `{items, page, pageSize, total}`; negative pages and invalid sizes are rejected, pages beyond the end return empty `items`. Optional search parameters combine with AND: `q` (up to 100 characters; case-insensitive substring of patient name, patient ID, or organization name), `orgId`, `type` (`STRESS` or `REST`), and `from`/`to` (inclusive `yyyy-MM-dd` exam dates). Blank values are ignored; an unknown type, an invalid date, or `from` after `to` returns `400`. Search never widens the caller's owner/organization scope, and `total` counts only matching exams |
| `GET /api/deliveries` | Admin-only delivery overview: whether delivery is enabled, the endpoint without credentials or query string, waiting/retrying counts, and the latest 20 notifications with their delivery state |
| `GET /api/deliveries/history?page=0&size=20` | Admin-only paginated delivery history, including unattempted notifications and all past delivery activity. Returns service summary plus `{items, page, pageSize, total}`; size 1–100, default 20 |
| `POST /api/deliveries/{deliveryId}/redeliver` | Admin-only: save a redelivery request and queue the completed exam again using its current stored files. Returns the persisted request with HTTP 202; repeating the same delivery ID reuses that request |
| `POST /api/jobs` | Multipart `file` ZIP, optional `type=AUTO`, `STRESS`, or `REST`; creates one exam per distinct XML. Optional `examId` may select an exact-stem PDF-only placeholder or the identical existing job. Admin requests need `orgId` for a new exam; API tokens use their own organization. Returns `202` with job and exam IDs |
| `GET /api/jobs` | Latest 100 jobs owned by the caller |
| `GET /api/jobs/{id}` | Status, error if any, and separate `inputs` and `outputs` metadata |
| `POST /api/jobs/{id}/retry` | Retry an owned failed recording using its saved ZIP; returns `202` with the same job ID; active jobs are unchanged, and completed/discarded jobs return `409` |
| `GET /api/jobs/{id}/input/download` | Temporary signed COS URL for the job's input XML |
| `GET /api/jobs/{id}/inputs/{artifactId}/download` | Temporary signed COS URL for a specific input artifact |
| `GET /api/jobs/{id}/outputs/{artifactId}/download` | Temporary signed COS URL for an output artifact |
| `POST /api/pdfs` | Multipart `file` PDF, optional `examId` and `orgId` with the same organization rules as ZIP uploads; returns `202` with PDF status and exam ID; type is determined only by matching XML |
| `GET /api/pdfs` | Latest 100 source PDF uploads owned by the caller in the token's organization |
| `GET /api/pdfs/{id}` | PDF status, matching XML job ID, and detected analysis type |
| `GET /api/pdfs/{id}/download` | Temporary signed COS URL for a stored source PDF; returns `409` while awaiting XML or storage |
| `GET /api/pdfs/{id}/versions` | Current and historical source-PDF versions, newest receipt first; uploader/organization access applies |
| `GET /api/pdfs/{id}/versions/{versionId}/download` | Temporary signed COS URL for an authorized stored PDF version |

All routes except admin password login require `Authorization: Bearer <accessToken>`. Admin login tokens can manage API tokens and submit jobs. Issued API tokens can submit, list, and download only their owner's jobs in their assigned organization; they cannot manage tokens. Older API tokens without an organization can read only unassigned historical records and must be reissued before submitting new jobs.

Administrators can enter an organization ID when creating it, or edit the ID and name in **Organizations**. Leave the creation ID blank to generate a UUID. Custom IDs use 1-36 ASCII letters, digits, hyphens, or underscores, starting with a letter or digit; IDs and names must be unique. Flyway V20 adds cascading ID updates so existing exams, PDF history, issued tokens (including revoked tokens), and delivery records retain their organization. Existing COS keys remain unchanged and authorized downloads continue to work; new recordings use the updated ID. Update upload agents or integrations configured with the old ID after changing it. `docs/organization-ids.png` shows the form with synthetic organizations.

```powershell
$admin = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/auth/token `
  -ContentType 'application/json' -Body (@{username=$env:ADMIN_USERNAME; password=$env:ADMIN_PASSWORD} | ConvertTo-Json)
$adminHeaders = @{Authorization="Bearer $($admin.accessToken)"}
$issued = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/tokens `
  -Headers $adminHeaders -ContentType 'application/json' -Body (@{username='api-client'; organizationName='Example Organization'} | ConvertTo-Json)
$headers = @{Authorization="Bearer $($issued.token)"}
$job = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/jobs `
  -Headers $headers -Form @{type='AUTO'; file=(Get-Item './recording.zip')}
Invoke-RestMethod -Uri "http://localhost:8080/api/jobs/$($job.job.id)" -Headers $headers
```

The multipart PowerShell example requires PowerShell 7. A ZIP contains **one recording XML** and its associated `.ful` waveform files, if required, optionally in subdirectories. The XML filename must be `patientName-yyyyMMdd-HHmmss-age岁-gender.xml` or `patientName-yyyyMMdd-HHmmss-gender-age岁.xml`, for example `郭四姣-20260930-115403-51岁-女.xml` or `冠脉狭窄合缺血案例一-20211103-155311-男-48岁.xml`; gender is `男` or `女`, age is 0-130, and date/time must be valid. The ZIP filename itself can be arbitrary. UTF-8 and Chinese Windows ZIP names are supported. Upload raw recordings without prior generated results. Limits: 200 MB compressed, 512 MB expanded, 2,000 entries, 100 pending jobs. Paths, duplicate entries, XML entities, and references outside the ZIP are rejected.

The upload form also accepts **standalone source PDFs**, up to 200 MB. Name them `patientName-yyyyMMdd-HHmmss-age岁-gender.pdf` or `patientName-yyyyMMdd-HHmmss-gender-age岁.pdf`, for example `郭四姣-20260930-115403-51岁-女.pdf` or `冠脉狭窄合缺血案例一-20211103-155311-男-48岁.pdf`. The complete filename stem must match an XML within the same organization, including spelling, case, recording time, and age/gender order; extensions are case-insensitive. PDFs do not run through the analyzers and do not replace generated reports. Upload PDFs separately from recording ZIPs.

PDFs may arrive before or after their XML. A PDF first creates or reuses the matching exam and is saved under `WORK_DIRECTORY/pending-pdfs/<version-id>/<filename>` with status `WAITING_XML`, shown as **Waiting for XML**. Matching the exam alone does not determine type: the XML must have the **exact same filename stem, including recording time**, within the same organization. Its detected type supplies Rest or Stress. When that XML is accepted, the PDF uploads to private COS under the XML's organization/filename/job folder in `source-pdfs/`, and one `INPUT` row is added to `exam_artifact` with the stable logical PDF ID, XML job ID, exam ID, original filename, stable URL/key, and size. The PDF then becomes `STORED`, and its temporary directory is removed. It remains available even if XML analysis or report generation fails.

`uploaded_pdf` and the staging folder survive service restart. Interrupted uploads recover automatically; failed COS uploads or artifact transactions become `RETRY`, keep the local file, and retry after 30 seconds. Attempted objects are queued for deletion in `artifact_cleanup`. Keep the working directory when restarting or upgrading. PDFs without matching XML remain staged until that XML arrives; there is no automatic expiry.

There is one current `uploaded_pdf` row per exam, uploader, and exact filename stem. Identical PDF bytes reuse that row without uploading another COS object or sending a new completion notification. Different bytes replace the current version while retaining its logical PDF ID. The prior version's bytes and private COS location remain in `uploaded_pdf_version`; versions received before XML continue storing in the background after XML arrives. Only the current version appears in `exam_artifact` and delivery payloads. A pending replacement removes the previous active artifact and withdraws completion until the replacement stores successfully; the old stored version remains downloadable through the version API. Historical pending versions do not block completion. Different uploaders keep their own logical PDF records and access permissions.

Re-uploading identical XML/FUL data reuses the existing exam/job and source PDF. Changed XML or waveform data with the same filename creates a separate exam; previously stored PDFs stay attached to their original exam. Automatic PDF matching selects the most recently created exam with the exact filename stem. To select an earlier same-stem exam, supply its accessible `examId` or use the PDF upload exam selector. PDF lists, version history, and downloads remain restricted to the PDF uploader and organization, including when another user uploaded the matching XML.

```powershell
$pdf = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/pdfs `
  -Headers $headers -Form @{file=(Get-Item './郭四姣-20260930-115403-51岁-女.pdf')}
Invoke-RestMethod -Uri "http://localhost:8080/api/pdfs/$($pdf.id)" -Headers $headers
```

## Processing and executable packages

The XML detector follows the legacy `HyperqAnalyzerController.isStress` rules: Schiller `EXERCISE_ECG`, Edan `exerciseTime`, then an `effectiveTime` duration over eight minutes. Detection runs on upload; an explicit type that disagrees is rejected before storage or analysis. Each job has a UUID directory. Every accepted distinct recording is analyzed regardless of recording or upload order. A failed attempt moves from `RUNNING` to `RETRY`, with a 30-second delay before another attempt. There are at most four attempts per cycle: the initial analysis plus **three automatic retries**, including PDF/Excel generation and output storage. Success becomes `SUCCEEDED`; failure on the fourth attempt becomes `FAILED`. New uploads never discard earlier recordings.

Every transaction that changes a job, a source PDF, or the exam queue locks the `exam` row first and only then touches its `analysis_job`, `uploaded_pdf`, or `exam_queue` rows; storing a source PDF takes foreign-key locks on the job row, so any other order deadlocks on MySQL. A job's or PDF's `exam_id` is read before its transaction starts, so the transaction's snapshot is taken after the exam lock. The worker repeats a claim, detection, completion, or failure step up to three times when it loses a lock conflict, instead of spending an analysis attempt on it.

The API exposes `attemptCount` and `retryAt`; the workspace displays the attempts and next retry time. A `FAILED` recording has a **Retry analysis** button, or can be retried with `POST /api/jobs/{id}/retry`. Manual retry starts a fresh four-attempt cycle on the same job and clears its previous error and elapsed duration. Saved ZIPs allow retries after restart; a job with no saved ZIP, locally or in COS, needs the original package uploaded again. Per-attempt failure details and analyzer/report logs are kept under `WORK_DIRECTORY/<job_id>/attempts` while the job is incomplete. See [Work directory cleanup](#work-directory-cleanup) for what stays local and for how long. `docs/analysis-retries.png` shows the retry controls with synthetic data.

A completed exam shows **Reanalyze exam** in its header, beside the type and status badges. It analyzes the recording XML again to regenerate the BSP and PDF (and the `_vis.xml` and Excel report) without asking for a file. `POST /api/jobs/{id}/reanalyze` starts a fresh four-attempt cycle on the same recording and exam with uploader/organization authorization. It withdraws any pending delivery and clears completion until analysis succeeds and the exact-stem source PDF is stored. Successful reanalysis atomically replaces the generated results, cleans up the superseded COS outputs, and queues a new delivery notification with a new `deliveryId`; source XML/PDF artifacts and previous delivery history remain. Failed attempts keep the previous generated files but never deliver them as new results. While the recording is queued, running, or waiting to retry, the workspace hides those previous output downloads so they are not mistaken for the new results; they reappear after success (replaced) or after the final failed attempt. Duplicate requests while queued/running/retrying reuse that cycle. For completed jobs from older versions whose ZIP was deleted, the server downloads the stored input XML from COS and rebuilds a single-XML package from it. That works only for recordings without external waveforms: COS never stores `.ful` files, so a recording that references one is rejected with `409` and keeps its existing results. API clients can still restore such a package by sending the original ZIP as multipart `file`; the endpoint verifies the recording fingerprint before restoring it, and rejects a different XML/waveform package. Historical jobs without a fingerprint cannot verify a replacement package; upload those through the regular upload form as a new exam. `docs/workspace-reanalysis.png` shows the button with synthetic data.

Each analysis records elapsed milliseconds in `analysis_job.analysis_duration_ms`, exposed as `analysisDurationMs` in job API responses and displayed as **Analysis + reports** in the workspace. A monotonic timer measures the analyzer call, including native XML analysis, PDF and Excel report generation, and their output checks. Queue waiting, retry delays, ZIP extraction, COS uploads, and cleanup are excluded. Durations accumulate across automatic attempts in the current cycle and reset on manual retry. Failed or timed-out attempts record the elapsed time up to failure. Jobs that never started analysis and historical jobs without measurements have a null duration. Timing is recorded before COS upload and remains available if output storage subsequently fails.

On upload, the service reads patient name, recording date/time, age, and sex from the XML filename, not the XML body. Each distinct XML gets a separate exam, even for the same patient on the same day or for different recording types. An XML can fill an existing PDF-only placeholder with the exact same stem and organization. Supplying `examId` cannot add a second distinct XML to an existing recording exam. New exams have no exact birth date or patient ID unless supplied by earlier historical data.

Re-uploading identical XML and waveform bytes under the same filename by the same user in the same organization returns the existing exam/job: queued/running/retrying/completed jobs are unchanged, and a failed job receives the uploaded ZIP and starts a fresh retry cycle. SHA-256 fingerprints ignore ZIP compression, outer packaging folders, and XML extension case. Different XML or waveform bytes create a distinct exam and job. Historical jobs without a fingerprint cannot be identified from the filename alone. Migration V14 makes `analysis_job.created_at` stable, removing MySQL's implicit `ON UPDATE` behavior so status changes cannot reorder uploads.

The `exam.type` column is `Stress` or `Rest`, determined by that exam's XML, and updates on upload rather than waiting for analysis. PDF-only placeholders and legacy recordings without a known type have a null type until detection. `exam.recording_stem` stores the complete filename stem, `exam.exam_date` stores its date, and `analysis_job.recording_time` and `exam.exam_time` store its timestamp. Source PDFs may attach across users within an organization; XML jobs and artifact downloads retain their original user/organization restrictions. Users see exams they created or contributed to. Every input/output artifact has both its job ID and exam ID. COS stores them under `<COS_PREFIX>/<org_id>/<patientName-date-time-age-gender>/<job_id>/`.

Migrations V15/V16 split existing grouped exams into one exam per XML job, preserving artifact IDs, COS keys/URLs, ownership, and source PDF links. Pending PDFs are partitioned by exact stem. Complete split recordings get individual queue notifications; consumed notifications for unchanged single-XML exams stay consumed. A unique constraint prevents two jobs sharing an exam. Historical `DISCARDED` jobs remain available in job history and never enter the finished queue; files removed by the previous discard logic cannot be recovered by this migration. Upload their original ZIPs again if analysis is needed.

An exam enters `exam_queue` only after its single XML job succeeds and its nonempty input XML, BSP, generated PDF, Excel report, and **original source PDF** are stored in COS and recorded in `exam_artifact`. Each source PDF must be `STORED` and linked to its exact-stem XML job; a generated PDF does not satisfy this requirement. Pending PDFs attached to that exam block completion. PDFs and XMLs attached to other exams do not block it. `exam.completed_at` records completion and is exposed as `completedAt` in exam responses.

Queue updates occur in the same transaction as final artifact registration, whether generated files or the source PDF finish last. Rest and Stress exams have independent notifications and never become `both`. A new or changed current PDF clears that exam's completion/queue entry until its storage finishes, then inserts a new notification. Identical XML or current-PDF reuploads do not create new notifications for already completed exams. When `DELIVERY_ENDPOINT` is set, the built-in delivery thread is the consumer (see [Exam delivery](#exam-delivery)). There is no periodic re-enqueue: deleting a queue row consumes that notification, and ordinary polling/restarts do not recreate it. With delivery off, external consumers can read `SELECT exam_id, type, entered_at FROM exam_queue ORDER BY entered_at, exam_id` and delete handled rows; deleting an exam also removes its queue row.

The workspace's **Exams** page defaults to 20 exams per page (10/20/50 selectable), sorted by exam time descending, with creation time and ID resolving ties. Numbered pages, First/Last, Previous/Next controls, and a page/total count let users browse all visible exams, including older recordings uploaded or delivered recently; manual refresh preserves the selected page. Admins see exam summaries from every uploader and organization, matching the delivery overview's scope. API-token users remain limited to exams they contributed to in their organization. Recording/PDF/download/retry permissions remain uploader-specific, so an admin viewing another uploader's exam sees its summary and delivery state with no private recording files or actions. The PDF upload exam selector keeps its existing contributor scope.

Each exam appears once with patient details, organization, exam time, type, and completion state. Its accessible recording shows the input XML filename, uploaded ZIP filename, processing status, analysis/report duration, and XML, source PDF, and generated-result downloads. Legacy jobs without XML artifact metadata show their uploaded filename instead. PDF-only exams appear while waiting for matching XML. Historical discarded recordings remain in API job history and are omitted from exam cards. The Exams page loads recording/artifact metadata in batches, independent of the 100-job history limit. Use its Refresh button to check for new results; there is no automatic refresh timer. The search form above the list filters by patient name, patient ID or organization name, organization (admin only), exam type, and exam date range; **Search** applies it from the first page and **Clear** shows all exams again. Paging and Refresh keep the applied search. `docs/workspace-redesign.png` shows the dedicated Exams page with synthetic data.

**Retry analysis** shows progress while the request is pending, then updates that recording directly from the server response. An older refresh response cannot restore its previous failed state. Rejections (for example, a missing retained ZIP or a full queue) appear beside the retry button and remain visible through manual refreshes. Error text and action buttons occupy separate rows. [Retry UI example](docs/workspace-retry.png) uses synthetic data.

The admin workspace includes **Organizations** with create, list, rename, and delete controls. Names are trimmed, unique, and 1-150 characters. Renaming refreshes upload/token selectors without changing assignments. Organizations referenced by any exam or issued API token (including expired/revoked tokens) cannot be deleted. `docs/single-exams-organizations.png` shows the updated English interface with synthetic data; `docs/single-exams-organizations-zh.png` shows Chinese.

## Analyzer execution

The analyzers are the packaged HyperQ desktop suite (the `HyperBio HyperQ Analyzer` folder of a HyperQDesktop `HyperQ-<timestamp>-Release-x64` package), copied whole into `HyperQDesktop/`: `Analyzer Stress`, `Analyzer Rest`, and `System`. The service runs:

- Stress: `HyperQDesktop/Analyzer Stress/bin/HyperQAnalysisCli.exe -force -hqlab -lang cn <recording.xml>`.
- Rest: `HyperQDesktop/Analyzer Rest/bin/HyperQAnalysisRestCli.exe -force -hqlab -lang cn <recording.xml> [waveform.ful]`.
- Stress reports: `HyperQDesktop/Analyzer Stress/bin/HyperQReportCli.exe -force -lang cn -out <recording-folder> <recording_bsp>`.
- Rest reports: `HyperQDesktop/Analyzer Rest/bin/HyperQReportRestCli.exe -force -lang cn -out <recording-folder> <recording_bsp>`.

Analysis launches pass the CLIs' internal `-hqlab` switch, so they bypass the desktop license check: no license key is needed, no test counter is used, and no recording is charged. The supported spelling is `-hqlab`, not `-hplab`. The report CLIs are not license-gated and use the arguments shown above. Each analyzer reads `../Config/bsp.properties` relative to its `bin` folder.

When HyperQDesktop builds a new package, replace the whole folder:

```powershell
./scripts/update-desktop.ps1                       # newest package in ..\HyperQDesktop\package
./scripts/update-desktop.ps1 -Source 'D:\pkg\HyperBio HyperQ Analyzer'
```

The script checks that both analysis and report CLIs, templates, resources, and configuration are present, copies into a staging folder with checksum verification, and then swaps it in. It skips runtime data (logs, licences, `reports` contents, `user.db`, recordings, and results). Commit the result; git keeps the folder byte-for-byte (`.gitattributes`). `DesktopBundleTest` checks that the default executable paths in `application.yml` resolve into the folder. The current copy is the `HyperQ-20261125-215454-Release-x64` package (HyperQDesktop commit `31ba518`): x64, with the managed C# engine.

The analysis CLIs run the existing engines and support Edan XML directly; the old intermediate Rest conversion executable is not needed. Their standard outputs are `_bsp` for Stress and `_bsp` plus `_vis.xml` for Rest. After analysis, the service invokes the matching report CLI, which reads the saved result without rewriting it and produces `<recording>-S.pdf`/`.xlsx` for Stress or `<recording>-R.pdf`/`.xlsx` for Rest. A job succeeds only when its BSP, PDF, and Excel report all exist and are non-empty. Report errors fail the job and are captured in its local `report.log`.

After all generated files are ready, the worker uploads the BSP, PDF, Excel report, and Rest visualization XML to private COS in the input recording's organization/filename/job folder. Once every upload succeeds, one database transaction inserts an `OUTPUT` row per file in `exam_artifact` and marks the job `SUCCEEDED`. Each row records `job_id`, `exam_id`, `file_name`, `object_key`, the stable `object_url`, and `size_bytes`. Authorized downloads generate temporary signed URLs from the stored key. If an upload or database insert fails, output rows are rolled back and the worker removes the attempted output objects; the previously stored input XML remains available.

Report generation uses an off-screen WinForms window and the GUI's print plugin. The PDF contains the GUI summary followed by the Excel report pages, printed together through Microsoft Print to PDF. Keep the Stress recording XML beside its BSP so the report CLI identifies the correct device. Rest rejects a stored “QRS too wide” result when current settings require reanalysis; rerun the analysis under the intended settings rather than automatically retrying. A saved Rest result without heart-rate data leaves that report cell blank rather than printing zero. Report demographics come from the saved analyzer patient data; the application's exam metadata comes from the recording filename.

The former x86 bundles in `executables/` (copied from the StressILSpy and RestILSpy builds) and their copy and patch scripts were removed; git history keeps them.

Executables remain beside the Java JAR, outside it. Deploy this directory's `HyperQDesktop/` and configuration with the JAR. Each job uses a separate native engine directory for analysis and reporting; processing is serialized. Each process has a ten-minute timeout, child processes are terminated on timeout, and diagnostic output is capped at 1 MB per process log. Partial uploads are deleted on failure where COS is reachable.

### Work directory cleanup

`WORK_DIRECTORY` (default `./data`) does not grow with the number of recordings. Each recording's original upload ZIP (XML plus any external waveforms) is archived in private COS beside its stored XML, as `<organization>/<stem>/<job-id>/upload.zip`. Its key is kept in `analysis_job.package_object_key` (migration V22). The local folder is only a working copy:

- **Succeeded jobs:** right after the results are committed, the worker uploads the ZIP to COS and deletes `WORK_DIRECTORY/<job-id>/`.
- **Failed jobs:** the folder, with its ZIP and `attempts/` logs, stays for diagnosis and quick retry. Once `app.local-cleanup.failed-retention` (default 30 days) has passed since the failure, the ZIP is archived and the folder is deleted.
- **Retry and reanalysis** use the local ZIP when it exists. Otherwise the worker downloads the archived one, so external waveforms are kept. A recording from before archiving, with neither copy, is reanalyzed from its stored XML as before.
- **Hourly sweep** (`app.local-cleanup.interval`, default 1 hour), on the worker thread so it never overlaps processing:
  - It archives and removes folders that were left behind, including those of recordings finished before this version, at most `app.local-cleanup.batch-size` (default 50) ZIP uploads per sweep.
  - It deletes leftover `reanalysis-*` staging folders and job folders with no job record, once they are older than `app.local-cleanup.stale-temp` (default 1 day).
  - It never touches `pending-pdfs`, `java-sockets`, or `worker.lock`.
- **The only copy of a ZIP is never deleted.** If COS archiving fails, the folder stays and the next sweep tries again.

Source PDFs that are still waiting for their XML stay in `pending-pdfs` until it arrives. The service log (`logs/service.log` in the release) is outside `WORK_DIRECTORY` and is not cleaned up.

To change the defaults, set the properties in `application.yml`, or set environment variables such as `APP_LOCALCLEANUP_FAILEDRETENTION=7d`. The COS account must be allowed to download objects, which retry and reanalysis need.

Run **one service instance per database and working directory**. A local file lock prevents duplicate workers sharing a directory. Queued/retrying jobs survive restart; interrupted running jobs use the remaining automatic retry budget, becoming `FAILED` if all four attempts were used. Native analysis attempts bypass the desktop license (`-hqlab`). Crashes during cloud upload can leave unreferenced objects; periodically reconcile the COS prefix with `exam_artifact` before deleting anything.

## Exam delivery

Receiver documentation: [Chinese interface contract](docs/exam-delivery-contract-zh.md) and [complete synthetic Rest payload](docs/examples/exam-delivery-rest.json).

When `DELIVERY_ENDPOINT` is set, a dedicated `exam-delivery` thread reads `exam_queue`, oldest entry first, and sends each finished exam to that URL. It runs apart from the analysis worker, so a ten-minute native analysis never delays deliveries. For each entry it reads the exam, its recording, and every stored artifact in one transaction, POSTs them as JSON, and deletes that queue entry only after the endpoint acknowledges that exact exam. With `DELIVERY_ENDPOINT` blank, delivery is off and finished exams stay in `exam_queue` for another consumer.

| Setting (`application.yml`) | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `app.delivery.endpoint` | `DELIVERY_ENDPOINT` | blank (off) | Absolute `http` or `https` URL that receives each finished exam. Startup fails for any other value. Use HTTPS outside a trusted network: the body contains patient details and signed download URLs. |
| `app.delivery.token` | `DELIVERY_TOKEN` | blank | Sent as `Authorization: Bearer <token>` when set. |
| `app.delivery.poll-interval` | | `5s` | Delay between queue scans. |
| `app.delivery.request-timeout` | | `30s` | Time allowed for the endpoint's reply; connecting is limited to 10 seconds. |
| `app.delivery.retry-delay`, `app.delivery.max-retry-delay` | | `30s`, `30m` | Backoff after a failed attempt: 30 s, 1 min, 2 min, and so on, capped at 30 min. Attempts continue while the entry stays queued. |
| `app.delivery.download-lifetime` | | `24h` | Lifetime of the signed COS download URLs in the request body. |
| `app.delivery.log-payload` | `DELIVERY_LOG_PAYLOAD` | `false` | When `true` (or enabled via `start.cmd --log-delivery-json` / `./scripts/start.ps1 --log-delivery-json`), logs the exact JSON sent to `DELIVERY_ENDPOINT` and the HTTP status and response body received. The bearer token is never logged, but logs contain patient details and signed download URLs, so keep them private. |

**Request.** `POST <DELIVERY_ENDPOINT>` with `Content-Type: application/json; charset=utf-8`. Example with synthetic values (artifacts shortened):

```json
{
  "schemaVersion": 1,
  "deliveryId": "6f1c2a9e-0b7d-4c55-9a51-2f8f4d0d6b13",
  "attempt": 1,
  "queuedAt": "2026-10-12T07:14:10.381245Z",
  "sentAt": "2026-10-12T07:14:12.004118Z",
  "exam": {
    "id": "3c6691eb-87f6-4dfc-b69e-c65641f9cbb6",
    "type": "Rest",
    "recordingStem": "郭四姣-20260930-115403-51岁-女",
    "patientName": "郭四姣",
    "patientId": null,
    "sex": "F",
    "ageYears": 51,
    "birthDate": null,
    "examTime": "2026-09-30T11:54:03",
    "examDate": "2026-09-30",
    "completedAt": "2026-10-12T07:14:10.380112Z",
    "createdBy": "api-client",
    "organization": { "id": "5d0f6c1e-8f4b-4a57-b1c3-0e2b9f4d7a21", "name": "Example Organization" }
  },
  "recording": {
    "id": "d41bfb97-04f9-4aee-ac44-33c4931dd578",
    "uploadedBy": "api-client",
    "originalName": "recording.zip",
    "requestedType": "AUTO",
    "analysisType": "REST",
    "status": "SUCCEEDED",
    "recordingTime": "2026-09-30T11:54:03",
    "uploadedAt": "2026-10-12T07:12:58.120004Z",
    "finishedAt": "2026-10-12T07:14:09.912877Z",
    "analysisDurationMs": 48211,
    "attemptCount": 1
  },
  "artifacts": [
    {
      "id": "b7e0c6a2-4f1d-4e8b-9c3a-5d2f1e0a9b84",
      "kind": "INPUT",
      "role": "RECORDING_XML",
      "fileName": "郭四姣-20260930-115403-51岁-女.xml",
      "sizeBytes": 812345,
      "objectKey": "workflow/5d0f6c1e-…/郭四姣-20260930-115403-51岁-女/d41bfb97-…/郭四姣-20260930-115403-51岁-女.xml",
      "objectUrl": "https://<bucket>.cos.ap-guangzhou.myqcloud.com/workflow/…",
      "uploadedBy": "api-client",
      "downloadUrl": "https://<bucket>.cos.ap-guangzhou.myqcloud.com/workflow/…?q-sign-algorithm=sha1&…",
      "downloadUrlExpiresAt": "2026-10-13T07:14:12.004118Z"
    }
  ]
}
```

`exam` comes from the recording filename: `sex` is `M` or `F`, `examTime` is the local recording time, and `type` is `Rest` or `Stress`. `recording` is the exam's single XML job, with `analysisType` `REST` or `STRESS`. `artifacts` lists every stored file of the exam, each with a `role`: `RECORDING_XML` and `SOURCE_PDF` (kind `INPUT`), and `ANALYSIS_RESULT` (`_bsp`), `REPORT_PDF`, `REPORT_EXCEL`, and, for Rest, `REST_VISUALIZATION` (`_vis.xml`) (kind `OUTPUT`). Every source PDF of the exam is included, whoever uploaded it, because the endpoint is an operator-configured integration. `uploadedBy` identifies the PDF uploader for source PDFs and the XML job uploader for XML and generated outputs. Fetch files with `downloadUrl` before `downloadUrlExpiresAt`; `objectKey` locates the same object for systems with their own COS access.

**Reply.** Acknowledge with HTTP 2xx and the JSON object `{"status": "OK", "examId": "<exam.id from the request>"}`. Only this removes the queue entry and records the delivery as `DELIVERED`. Every other outcome is a failed attempt that is retried: a connection failure or timeout, a non-2xx status, a body that is not a JSON object, a `status` other than exactly `OK`, or a different `examId`. To reject with a reason shown in the workspace, reply `{"status": "ERROR", "message": "Unknown patient"}`; the first 500 characters are kept. Only the first 64 KB of a reply are read, and redirects are not followed.

**Guarantees.** Delivery is at least once. If a reply is lost after the endpoint stored the exam, or the service restarts mid-request, the same notification is sent again with the same `deliveryId`, so receivers should treat a repeated `deliveryId` as a duplicate. `attempt` usually increases, but interrupted attempts can repeat their number and preparation failures can cause gaps. Each queue notification has its own `deliveryId`. When a new or changed current source PDF reopens a finished exam, its queue entry is withdrawn until that PDF is stored, then a new notification is queued and delivered with the current PDFs. Replaced versions keep the same logical artifact ID; receivers must update its object key, URL, and size. Historical versions are excluded. If the new notification is queued while the earlier one is still being sent, acknowledging the earlier one leaves the new one queued.

**Local stub endpoint.** `scripts/delivery_stub.py` (Python 3.8+, standard library only) receives deliveries, shows an INFO-level summary on screen, records all HTTP request headers and the full received JSON at DEBUG level in `logs/delivery-stub.log`, and acknowledges with `{"status": "OK", "examId": ...}`. The file includes DEBUG and higher levels; the console shows INFO and higher levels. Headers are recorded before token and body validation, including GET requests and rejected deliveries; repeated header names are preserved. Invalid request bodies are also recorded at DEBUG level. A repeated `deliveryId` is marked as a repeat. The log holds headers (including bearer tokens), patient details and signed URLs, so keep it private; `logs/` is ignored by Git.

```powershell
python scripts/delivery_stub.py --port 8090 --token stub-secret
$env:DELIVERY_ENDPOINT = 'http://127.0.0.1:8090/exams'
$env:DELIVERY_TOKEN = 'stub-secret'
./scripts/start.ps1
```

Run the Python command from the repository root in its own terminal and press `Ctrl+C` to stop it. Use `--fail-first N` to answer HTTP 503 to the first N deliveries, `--reply reject` (with `--message`) or `--reply error` to fail every delivery, `--host 0.0.0.0` to accept other machines, and `--log` for another log file. Run `python scripts/delivery_stub.py --help` for all options.

`exam_delivery` keeps one row per notification as history: `status` (`SENDING`, `RETRY`, or `DELIVERED`), `attempt_count`, `last_attempt_at`, `next_attempt_at`, `delivered_at`, the last `http_status`, and `error_message`.

Use **Redeliver exam** below a **Delivered** badge in Delivery activity to send that exam again. The action inserts an `exam_redelivery_request` audit row and a new `exam_queue` notification in one transaction. The delivery worker sends the current stored files with a new `deliveryId`; earlier delivery records remain unchanged. Missing analysis outputs or an unstored source PDF block the request, and an existing queued/in-progress notification prevents another request. Each delivered row accepts one request, with repeat/concurrent clicks returning the same saved request. After the new delivery succeeds, its own row offers Redeliver exam again. A saved request is marked **Redelivery requested**, including after reload. With delivery disabled, it remains queued until delivery is enabled or an external consumer handles it. The button refreshes the list once after the action; automatic page refresh remains off.

The admin workspace's **Delivery activity** page shows whether delivery is on, the endpoint without credentials or query string, the number of waiting and retrying exams, and paginated notification history (20 per page by default): **Waiting to send**, **Sending**, **Retrying** (with the last error and next attempt time), **Delivered**, or **Withdrawn** (removed from the queue before delivery). Each card in **Exams** shows the same state for that exam. Use the Refresh button to update delivery activity; it does not refresh automatically. `docs/workspace-deliveries.png` shows it with synthetic data.

## Verification

`./scripts/maven.ps1 verify` builds the application and runs tests covering package validation, authentication/authorization, token management, organization CRUD, single-recording exam migration, duplicate reuse, job processing/retries, rollback, process timeouts, native waveform paths, report invocation, incomplete reports, PDF staging/matching/retries, finished queues, exam delivery against a loopback HTTP endpoint (payload, acknowledgement, failures, backoff, timeouts, re-queued and withdrawn notifications, and the background thread), and real HTTP startup. Tests use H2 in MySQL mode and controlled analyzer/COS substitutes. `node --check src/main/resources/static/app.js` checks the dependency-free UI script. `docs/workspace.png` shows the original workspace; `docs/pdf-uploads.png` shows the earlier PDF upload interface with synthetic data.

With Playwright available to Node.js (through `NODE_PATH` if needed), run `node scripts/test-workspace-ui.cjs` for browser regression checks. Set `BROWSER_CHANNEL=msedge` to use an installed Microsoft Edge instead of Playwright's Chromium. The checks cover retry during a stale poll, duplicate clicks, visible server errors across refreshes, XML/ZIP filenames, Chinese translations, and mobile layout. They serve the real UI with synthetic API fixtures and never access a database, COS, patient recordings, or analyzer licenses. Screenshots are saved under ignored `target/ui-verification/`.

To verify the installed bundles with saved results, pass a Stress BSP and a Rest BSP (keep the original same-stem XML beside the Stress BSP):

```powershell
./scripts/verify-reports.ps1 -StressBsp 'D:\recordings\stress-recording_bsp' -RestBsp 'D:\recordings\rest-recording_bsp'
```

In an extracted release it checks package hashes; in a checkout it warns when `HyperQDesktop` differs from the committed copy. It then checks the PDF printer, both report CLIs, real PDF/Excel generation, unchanged BSP hashes, and skipping existing reports. It uses temporary copies under ignored `target/report-verification/`, preserves the original inputs, and does not run fresh recording analysis. Both products generated reports successfully on this computer using saved results from `D:\testData`.

A real clinical ZIP, MySQL credentials, and COS credentials are still required for a live end-to-end acceptance run. No external database or COS bucket is modified by the automated tests.
