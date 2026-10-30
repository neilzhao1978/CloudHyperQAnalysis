# HyperQ Upload Agent

For clinic installation and everyday use, see the [Upload Agent user guide](../docs/upload-agent-guide.md) or the [Chinese Word installation manual](../docs/HyperQ客户端安装手册.docx).

A Windows service for clinic computers that uploads recordings to the HyperQ analysis service automatically. It watches two folders. When a correctly named recording XML or source PDF saved today has stopped changing size, it uploads it with the organization ID and API token configured in its web UI at <http://localhost:9001>. An XML is zipped first, together with any `.ful` waveform files it references. A source PDF is uploaded as it is. Every upload is recorded in a local SQLite database, so each file is sent once and its outcome stays visible.

![Upload agent web UI](docs/upload-agent.png)

`docs/upload-agent.png` and `docs/upload-agent-zh.png` show the UI in English and Chinese with synthetic data. The UI follows the browser's language.

It is a single executable with no runtime dependencies, distributed with Windows installation and upgrade scripts. It uses pure Go SQLite, so no C compiler is needed to build it.

## Build the installer package

Install Go 1.26 or newer and PowerShell (Windows PowerShell 5.1, or PowerShell 7 on any OS), then from this folder:

```powershell
./installer/build-package.ps1
```

This cross-compiles `upload-agent.exe` for 64-bit Windows and writes `dist/HyperQUploadAgent-<version>-windows-x64.zip` and a `.sha256` file. The ZIP contains the program, `install.cmd`, `uninstall.cmd`, the PowerShell scripts they run, and a short English and Chinese `README.txt` for clinic staff. The version comes from `main.go`.

To build only the program: `go build -trimpath -ldflags "-s -w" -o upload-agent.exe .` (on Linux or macOS, prefix `GOOS=windows GOARCH=amd64`).

## Install

1. Extract the ZIP on the clinic computer.
2. Double-click `install.cmd` and choose **Yes** when Windows asks for administrator approval. The installer:
   - copies the program to `C:\Program Files\HyperQ Upload Agent`;
   - installs and starts the service `HyperQUploadAgent` (display name **HyperQ Upload Agent**), which starts with Windows (delayed start) and restarts itself after a failure;
   - adds **HyperQ Upload Agent** to Settings > Apps for uninstalling;
   - waits for the web UI and opens it.
3. On <http://localhost:9001>, enter the settings below. Click **Test connection**, then **Save**. Uploads begin within a few seconds.

**Upgrade.** Run `install.cmd` from a newer package. It stops the service, replaces the program, and starts it again. Settings, upload history, the data folder, and the web UI address are kept.

**Uninstall.** Use Settings > Apps > HyperQ Upload Agent, or `uninstall.cmd`. This removes the service, the program files the installer added, the firewall rule, and the Apps entry. The data folder is kept so that a reinstall continues where it stopped. `uninstall.ps1 -RemoveData` deletes the data folder too, including the token and history.

**Options.** These apply to new installations; to change them later, uninstall first (data is kept):

```powershell
powershell -ExecutionPolicy Bypass -File .\install.ps1 -InstallDir "D:\HyperQ\Agent" -DataDir "D:\HyperQ\AgentData"
powershell -ExecutionPolicy Bypass -File .\install.ps1 -Listen 0.0.0.0:9001 -NoBrowser
```

`-Listen 0.0.0.0:9001` opens the web UI to the network and adds an inbound Windows Firewall rule for domain and private networks. The UI has no login, so use it only on a trusted network.

If Group Policy requires signed PowerShell scripts, the launchers cannot run. In that case, copy `upload-agent.exe` to its folder and run `upload-agent.exe install` and `upload-agent.exe start` in an administrator prompt; see [Commands](#commands).

| Setting | Value |
| --- | --- |
| Service address | Base URL of the analysis service, such as `http://analysis-server:8080`. Use `https` outside a trusted network. |
| Organization ID | The organization's ID from the service's admin workspace. It is sent as `orgId` with every upload. |
| Organization name | A label shown in the agent's UI and saved with each upload record. |
| API token | The token the service admin issued for this organization. The UI never shows it again; leave the field blank to keep the saved token. |
| Watch folder 1, Watch folder 2 | Full paths. Either folder may contain XML and PDF files. Leave one blank to watch a single folder. |
| Include subfolders | Also scan folders inside the watch folders. |

**Test connection** checks the address and token, then confirms the token belongs to the organization. It does this by sending an empty PDF, which the service refuses after its organization check without storing anything.

The service runs as **LocalSystem**, which cannot see mapped drive letters such as `Z:`. Use local folders, or UNC paths (`\\server\share\exports`) that the computer account can read. Alternatively, set the service to log on as a specific user in `services.msc`.

### Commands

```
upload-agent.exe [flags] [command]
```

| Command | Purpose |
| --- | --- |
| `run` | Run in the console until Ctrl+C (the default). Useful for a first try or troubleshooting. After `install`, stop the service first and use an administrator prompt, because the data folder is restricted. |
| `install` | Install the service (administrator). Flags given here are saved in the service configuration. |
| `uninstall` | Stop and remove the service. The data folder is kept. |
| `start`, `stop` | Start or stop the installed service. |

| Flag | Default | Purpose |
| --- | --- | --- |
| `-data` | `C:\ProgramData\HyperQUploadAgent` | Database, log, and temporary files. |
| `-listen` | `127.0.0.1:9001` | Web UI address. The UI has no login, so it only accepts connections from the same computer by default. `-listen 0.0.0.0:9001` opens it to the network, where anyone who can reach the port can change the settings; use that only on a trusted network. |

To upgrade, run `stop`, replace `upload-agent.exe`, and run `start`. To change flags, run `uninstall` and then `install` with the new flags; settings and upload history are kept in the data folder.

## Which files are uploaded

- **Name.** `patientName-yyyyMMdd-HHmmss-age岁-gender` or `patientName-yyyyMMdd-HHmmss-gender-age岁`, ending in `.xml` or `.pdf`, with gender `男` or `女`, for example `周海宁-20260930-103307-45岁-男.XML` or `周海宁-20260930-103307-男-45岁.XML`. Matching XML and PDF files must use exactly the same complete filename stem, including age/gender order. The extension may be any case. The date and time must be valid and the age must be 0–130, exactly as the service checks. Other `.xml` and `.pdf` files are listed under **Files not uploaded** with the reason. Files with any other extension are ignored.
- **Saved today.** Only files saved to disk today, in the computer's time zone, are uploaded. The save time is the later of the file's creation and modification times, so a file exported today, or copied into the folder today, counts. Older files are left alone and listed as saved before today, so installing the agent on a computer with an archive does not upload the archive. The day is fixed when the agent first sees a file, so a file saved just before midnight is still uploaded after it. A file recorded on the day it was saved is still uploaded, or retried, on later days. Saving an older file again makes it today's file.
- **Size.** A file is uploaded once its size and modification time have not changed for 10 seconds (folders are scanned every 5 seconds) and it can be opened for reading. Empty files, PDFs over 200 MB, XMLs over 512 MB, and `.pdf` files that are not PDFs are listed with the reason instead.
- **XML packaging.** The XML goes to `/api/jobs` as `<name>.zip` with `type=AUTO`. The ZIP contains the XML and any waveform it references: an element whose text ends in `.ful`, or an `external_reference` element, resolved relative to the XML. This matches how the service reads the package. If a referenced waveform does not exist yet, or is still being written, the XML waits (**Waiting**) and is checked again every 30 seconds. A reference to an absolute path, outside the XML's folder, or to a non-`.ful` file is rejected locally, because the service would refuse it.
- **PDFs** go to `/api/pdfs` unchanged, under their original name.
- **Once per file.** A file is identified by its name and SHA-256. Rescans, renamed copies with the same name, and the same file in both folders are not uploaded again. If a file's content changes, the new content is uploaded as a new version, which the service treats as a separate recording.

Every request carries `Authorization: Bearer <token>` and the form field `orgId`.

## Upload states

The upload list shows only the latest 20 records, newest registered record first, including pending and failed uploads. Older records stay in the local database for deduplication, retries, and status totals.

| State | Meaning |
| --- | --- |
| Queued, Uploading | Found and about to be sent, or being sent. |
| Uploaded | The service accepted it (HTTP 202). The service's exam ID, job or PDF ID, and status are shown. |
| Retrying | The service was unreachable, busy (HTTP 429 or 5xx), or refused the token or organization (HTTP 401 or 403). It is retried after 30 s, then 1, 2, 4… minutes, at most every 30 minutes. Saving settings retries at once. |
| Waiting | The XML references a waveform that is not ready yet. |
| Rejected | The service refused the file (HTTP 400, 404, 409, or 413), or a local check showed it would. The service's reason is shown. Fix the file and it is uploaded as a new version, or click **Retry**. |
| Missing | The file was moved, deleted, or changed before upload. It is uploaded if the same content reappears. |

Uploads interrupted by a restart are sent again, so a PDF could occasionally reach the service twice. The service keeps duplicate PDFs and ignores an identical XML.

## Data

The data folder holds `agent.db` (settings, including the token, and upload history), `agent.log` (one previous file is kept as `agent.log.1` once it reaches 10 MB), and `tmp\` for ZIPs being sent. `install` restricts the folder to SYSTEM and Administrators because it holds the token. Startup failures, such as port 9001 already being in use, are also written to the Windows Application event log under `HyperQUploadAgent`.

## Development

```sh
go test ./...                       # unit and integration tests against a fake service
go test -race ./...                 # needs cgo
go run . -data ./data run           # run on any OS; service commands are Windows-only
GOOS=windows GOARCH=amd64 go vet ./...
pwsh -NoProfile -File installer/test-common.ps1    # installer helpers, on any OS
Invoke-ScriptAnalyzer -Path installer -Recurse -Settings installer/PSScriptAnalyzerSettings.psd1
```

The analyzer settings include compatibility checks against Windows PowerShell 5.1, which the installer must run on.

Tests cover the file-name rules, waveform references (including GB2312/GBK XML), ZIP contents, stability waiting, deduplication, new versions, retry and reject handling, missing files and folders, the web UI's token masking and validation, its protection against cross-site requests and DNS rebinding, and the connection check.
