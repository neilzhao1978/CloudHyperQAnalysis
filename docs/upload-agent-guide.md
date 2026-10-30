# HyperQ Upload Agent: installation and user guide

Chinese Word manual: [HyperQ 客户端安装手册](HyperQ客户端安装手册.docx).

The automatic upload client is **HyperQ Upload Agent**, a Windows service installed on the computer where recording XMLs, waveform files, and original PDFs are exported. It watches folders and sends files to CloudHyperQAnalysis. Analysis and report generation run on the server.

## Where to find it

- Source code and technical README: [`upload-agent/`](../upload-agent/README.md).
- Installer package builder: [`upload-agent/installer/build-package.ps1`](../upload-agent/installer/build-package.ps1).
- Installer instructions in English and Chinese: [`upload-agent/installer/README.txt`](../upload-agent/installer/README.txt).
- Package produced by the builder: `upload-agent/dist/HyperQUploadAgent-1.0.0-windows-x64.zip` for the current version.
- Default installed program: `C:\Program Files\HyperQ Upload Agent\upload-agent.exe`.

The generated ZIP is not tracked in Git. Pulling the repository gives you the source and installer scripts; build the ZIP or obtain it from the deployment maintainer. The clinic computer needs no Go, Python, Java, or database installation to run the client. Building the client requires Go 1.26+ and PowerShell.

## Build the installation package

On a development computer with Go 1.26+ on PATH:

```powershell
cd E:\git\CloudHyperQAnalysis\upload-agent
./installer/build-package.ps1
```

This produces a Windows x64 ZIP and a `.sha256` checksum file under `upload-agent/dist`. Copy the ZIP to the clinic computer. Do not copy or reuse another clinic's settings database or API token.

## Install on the clinic computer

1. Extract the entire ZIP to a folder.
2. Double-click `install.cmd` and approve the Windows administrator prompt.
3. The installer installs and starts the `HyperQUploadAgent` service, registers it in Windows Apps, and opens the settings page at **http://localhost:9001/**.
4. Enter the settings below, click **Test connection**, then **Save**.

The service starts with Windows using delayed automatic startup and has failure recovery configured. Closing the browser does not stop uploads. The UI supports English and Simplified Chinese based on browser language.

## Configure the client

| Setting | What to enter |
| --- | --- |
| Service address | Analysis server's base URL, for example `http://192.168.1.20:8080`; use HTTPS for access outside a trusted network. Do not append `/api/jobs`. |
| Organization ID | The organization's ID from the server's admin workspace. |
| Organization name | An optional display label, up to 150 characters. |
| API token | An upload API token issued by the server administrator for this organization. It is required. |
| Watch folder 1 | Full path to an export folder, for example `D:\HyperQExports`. |
| Watch folder 2 | Optional second export folder. Either folder may contain both XML and PDF files. |
| Include subfolders | Enable if exports are stored in subfolders. |

The saved token is not displayed again. Leave the token field blank when editing other settings to keep the saved value. **Test connection** verifies the address/token and checks the organization using an empty PDF request, which the server rejects after its organization check without storing a file.

These addresses and tokens serve different purposes:

| Component | Typical address | Credential |
| --- | --- | --- |
| Upload client settings page | `http://localhost:9001/` on the clinic computer | No UI login; accessible locally by default |
| Analysis server receiving files | `http://analysis-server:8080` | Organization's upload API token, configured in the client |
| Python Stub receiving completed-exam notifications | `http://127.0.0.1:8090/exams` on the Stub computer | Optional `DELIVERY_TOKEN`, configured on the analysis server |

The upload client connects to the **analysis server**, not the Stub. Its API token is separate from `DELIVERY_TOKEN`. On a clinic computer, `localhost:8080` refers to that clinic computer; use the server's network address unless the server runs on the same computer.

## Prepare the files

XML and original PDF names must use the same format:

```text
patientName-yyyyMMdd-HHmmss-age岁-gender.xml
patientName-yyyyMMdd-HHmmss-age岁-gender.pdf
patientName-yyyyMMdd-HHmmss-gender-age岁.xml
patientName-yyyyMMdd-HHmmss-gender-age岁.pdf
```

For example, these synthetic files are a matching pair:

```text
示例患者-20261012-103307-45岁-男.xml
示例患者-20261012-103307-45岁-男.pdf
```

The age and gender may appear in either order. The XML and PDF must have exactly the same filename stem, including that order. Use `男` or `女`, a valid recording date/time, and an age from 0 to 130. Extensions are case-insensitive. Referenced `.ful` waveform files must exist inside the XML's folder or its subfolders and use safe relative paths in the XML. Keep their names and relative locations consistent with the XML references.

The client:

- Scans every 5 seconds and waits until a file's size and modification time have stayed unchanged for 10 seconds.
- Selects files saved **today**, using the clinic computer's local calendar day. On Windows, save time is the later of creation and modification time. This is independent of the recording date in the filename; copying an older recording into the folder today can make it eligible.
- Leaves older unregistered files alone and lists the reason under **Files not uploaded**. Files already registered continue uploading or retrying on subsequent days.
- Packages each XML with referenced waveforms into a ZIP and posts it to `/api/jobs` with `type=AUTO`.
- Uploads each original PDF unchanged to `/api/pdfs`. Both requests include `orgId` and the upload API token.
- Records uploads locally by filename and SHA-256, avoiding repeat uploads of the same content under the same name. Changed content becomes a new local version.

PDFs may arrive before XMLs; the server stages them until the matching XML identifies the analysis type. Each distinct XML is its own exam. The server queues the finished exam only after analysis outputs and the matching original PDF are stored.

## Confirm that uploads work

The client displays the latest 20 upload records, newest registered record first, across all upload states. The database retains older history; status totals cover all records.

Save or copy a valid XML, its waveforms, and its matching PDF into a watched folder. Wait for file stability, then check the client's upload list and the analysis server's exam/job list.

| Client state | Meaning / action |
| --- | --- |
| Queued / Uploading | File is about to be sent or is being sent. |
| Uploaded | The server accepted the upload. This does **not** mean analysis or report generation has finished. Check progress on the analysis server. |
| Waiting | A referenced waveform is missing or still changing. Restore/finish the waveform; the client checks again after 30 seconds. |
| Retrying | Network/server/queue failure, or invalid token/organization. Fix connectivity or settings. Retries start after 30 seconds, double, and cap at 30 minutes. Saving settings makes retrying uploads due immediately. |
| Rejected | File or request was refused. Read the reason, fix it, then use **Retry** or save changed file content. |
| Missing | File moved, disappeared, or changed before upload. Restore it or let the changed version be discovered. |

Upload acceptance and server analysis run asynchronously. The client's displayed server status comes from the upload response; use the server UI for the current analysis status. An interrupted upload can be resent after restart. Identical XML/waveform reuploads by the same user and organization reuse the server job; repeated PDFs can result in multiple stored source PDFs.

## Start, stop, logs, and troubleshooting

Run service commands in an administrator PowerShell:

```powershell
Get-Service HyperQUploadAgent
Start-Service HyperQUploadAgent
Stop-Service HyperQUploadAgent
```

Default local data:

| Path | Contents |
| --- | --- |
| `C:\ProgramData\HyperQUploadAgent\agent.log` | Client activity and errors |
| `C:\ProgramData\HyperQUploadAgent\agent.log.1` | Previous log after 10 MB rotation |
| `C:\ProgramData\HyperQUploadAgent\agent.db` | Settings, saved API token, and upload history |
| `C:\ProgramData\HyperQUploadAgent\tmp` | Temporary ZIPs and staged upload files |

The installer restricts the data folder to SYSTEM and Administrators. Startup failures also appear in the Windows Application event log under `HyperQUploadAgent`.

| Problem | Check |
| --- | --- |
| Settings page does not open | Service status and whether another process occupies port 9001; inspect `agent.log` and the Windows event log. |
| Connection test fails | Analysis server address, server availability, network access, API token, and matching organization ID. |
| No files uploaded | Full watch paths, file names, save dates, file sizes, stability, and **Files not uploaded** reasons. Empty files, PDFs over 200 MB, invalid PDFs, and oversized XML packages are refused. |
| Watch folder cannot be read | Service account permissions. By default the service runs as LocalSystem. |
| Network drive such as `Z:` is invisible | Use local folders or UNC paths such as `\\server\share\exports` readable by the computer account; alternatively configure the service's Log On account in `services.msc`. |

Keep the default local-only settings UI unless remote configuration is needed. The UI has no login; binding it to `0.0.0.0:9001` lets reachable users change its settings. The installer adds a firewall rule for a non-loopback binding.

For console diagnostics, stop the installed service first and run in an administrator PowerShell:

```powershell
Stop-Service HyperQUploadAgent
& 'C:\Program Files\HyperQ Upload Agent\upload-agent.exe' run
```

Press Ctrl+C to end the console process, then restart the service. Do not run two clients against the same data directory.

## Upgrade and uninstall

To upgrade, extract a newer package and run its `install.cmd`. It stops the service, replaces program files, and restarts it while keeping settings, upload history, the data folder, and UI address.

To uninstall, use Windows Settings > Apps > HyperQ Upload Agent, or run the package's `uninstall.cmd`. The data folder is kept for reinstalling. To remove settings/token/history as well, run `uninstall.ps1 -RemoveData` from an administrator PowerShell. Back up any needed history before choosing this option.
