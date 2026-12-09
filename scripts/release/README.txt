HyperQCloud -- Windows x64 portable release

QUICK START
1. Extract the entire ZIP into a writable folder with a short path, such as
   D:\HyperQCloud: some analyzer files sit about 140 characters deep and
   Windows limits full paths to 260 characters. Paths containing spaces and
   Chinese characters are supported. Do not run the app inside the ZIP.
2. Copy config/environment.example.json to config/environment.json, then fill
   in your database, administrator, and Tencent COS settings. Existing process
   environment variables take precedence over the JSON file. Keep the configured
   file private: passwords are loaded into the launch process's environment.
3. Double-click check.cmd to verify the package and Windows requirements.
4. Double-click start.cmd. Leave its console open and visit
   http://localhost:8080/ (or the PORT you configured). Press Ctrl+C to stop.
   Console logs are also saved to logs/service.log.
   To also log the full delivery JSON sent to and received from
   DELIVERY_ENDPOINT, run `start.cmd --log-delivery-json` (or
   `start.cmd -LogDeliveryJson`). Keep logs/service.log private when enabled:
   delivery payloads contain patient details and signed download URLs.
   Java's temporary socket files use data\java-sockets to avoid startup
   failures observed with the Windows system TEMP folder.

UPLOAD AGENT (CLINIC COMPUTERS)
The Windows Upload Agent is built and distributed separately from HyperQDesktop
(HyperQDesktop/upload-agent/). Recording filenames accept age-gender or
gender-age order; matching XML and PDF files must use exactly the same filename
stem, including field order.

INCLUDED
- Java 27 runtime, application JAR, web interface, and database migrations.
- The complete HyperQ desktop suite (HyperQDesktop folder: Analyzer Stress,
  Analyzer Rest, System), x64. The service runs the Stress and Rest analysis and
  report CLIs from it. Analysis runs need no desktop license and use no license
  tests.
- Launchers and package/Windows requirement checks.
No separate Java, Maven, Node.js, Python, .NET SDK, or Microsoft Excel installation
is needed to run this package. Windows PowerShell 5.1 supplied with Windows is
used by the launchers; PowerShell 7 is not required.

REMAINING REQUIREMENTS
- 64-bit Windows 10/11 or Windows Server 2016+ with .NET Framework 4.8 or newer
  (the analyzers are x64).
- Microsoft Print to PDF enabled and its printer named Microsoft Print to PDF.
  Windows Print Spooler must be running. These Windows components cannot be
  bundled as an application-private runtime with the current report generators.
- A reachable MySQL 8.4+ database and a private Tencent COS bucket. Both can be
  remote: no local MySQL installation is needed when DB_URL points to a server.
  A web browser is needed to use the interface.

DATABASE AND COS
Create a dedicated UTF-8 database and grant the configured DB_USER access to it.
The application creates/migrates its tables automatically. Set DB_URL, DB_USER,
DB_PASSWORD, ADMIN_USERNAME, ADMIN_PASSWORD (12-100 characters), COS_REGION,
COS_BUCKET, COS_SECRET_ID, and COS_SECRET_KEY. The COS account must be able to
upload, download, and delete objects. Keep the bucket private.
Example DB_URL:
jdbc:mysql://db-server:3306/workflow_api?connectionTimeZone=UTC
Changing ADMIN_PASSWORD does not reset an administrator already in the database.

EXAM DELIVERY
Optional. Set DELIVERY_ENDPOINT to an http or https URL to POST each finished
exam as JSON to another system; DELIVERY_TOKEN, if set, is sent as a Bearer
token. The endpoint must reply {"status":"OK","examId":"<exam id>"} before the
exam leaves the queue; other replies are retried automatically. Use HTTPS outside
a trusted network. Leave DELIVERY_ENDPOINT empty to keep delivery off.
Pass `--log-delivery-json` to start.cmd (or set DELIVERY_LOG_PAYLOAD to "true")
to record the sent request JSON and received response body in the console and
logs/service.log for troubleshooting (the bearer token is never logged).

DATA AND UPGRADES
WORK_DIRECTORY defaults to ./data and holds recordings being processed and
source PDFs waiting for their XML. It does not grow with the number of
recordings: each recording's original upload.zip is archived in COS, and the
local folder is deleted once the job succeeds. Failed recordings keep their local
folder for 30 days (app.local-cleanup.failed-retention), then it is archived and
deleted too. An hourly sweep also removes leftovers, including the folders of
recordings finished by earlier versions. Retry and Reanalyze exam download the
archived ZIP when it is needed. Reanalysis keeps the same exam, replaces generated
results after success, and queues delivery again once its source PDF is stored.
Keep that directory and the database across restarts/upgrades. To upgrade, extract
the new ZIP to a new folder, use the same deployment environment or copy your
private config/environment.json, and set WORK_DIRECTORY to the previous absolute
data path. Back up the database before upgrading. Do not run two processing
instances against the same database at once.

BUILD AND INTEGRITY
release-manifest.json lists relative package paths, sizes, and SHA-256 hashes.
Its testsSkipped field records whether the package was built without tests.
The ZIP also has a SHA-256 sidecar file. check.cmd verifies the immutable package
files; local configuration, runtime data, and newly created logs are not included
in the manifest. Analyzer data/report paths in bsp.properties were made relative
for this release; algorithm settings and binaries are preserved.
Development credentials, licenses, patient recordings, generated reports, logs,
and debug symbols are excluded. Runtime legal notices are under runtime/legal.
This is a portable application package, not a Windows service installer.
