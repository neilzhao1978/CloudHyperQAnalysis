param(
    [Parameter(Mandatory = $true)][string]$ReleaseZip,
    [string]$H2Jar
)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
Add-Type -AssemblyName System.IO.Compression.FileSystem
$ReleaseZip = (Get-Item -LiteralPath $ReleaseZip).FullName
if (-not $H2Jar) {
    $H2Jar = Join-Path $env:USERPROFILE '.m2/repository/com/h2database/h2/2.4.240/h2-2.4.240.jar'
}
$H2Jar = (Get-Item -LiteralPath $H2Jar).FullName
$expectedHash = ((Get-Content -LiteralPath "$ReleaseZip.sha256" -Raw).Trim() -split '\s+')[0]
if ((Get-FileHash -LiteralPath $ReleaseZip -Algorithm SHA256).Hash -ne $expectedHash) { throw 'Release ZIP checksum mismatch.' }
# Kept short: the package's deepest files must stay under Windows' 260-character path limit.
$verificationDirectory = Join-Path $projectDirectory "target/rv/$([Guid]::NewGuid().ToString('N').Substring(0, 8))/Portable 中文 test"
New-Item -ItemType Directory -Path $verificationDirectory -Force | Out-Null
[IO.Compression.ZipFile]::ExtractToDirectory($ReleaseZip, $verificationDirectory)
$roots = @(Get-ChildItem -LiteralPath $verificationDirectory -Directory)
if ($roots.Count -ne 1) { throw 'Expected one top-level release directory.' }
$releaseDirectory = $roots[0].FullName
. (Join-Path $releaseDirectory 'scripts/common.ps1')
$javaSocketDirectory = Get-ReleaseJavaSocketDirectory

# Exercise the exact inbox PowerShell version used by the double-click launchers.
& "$env:SystemRoot/System32/WindowsPowerShell/v1.0/powershell.exe" -NoProfile -ExecutionPolicy Bypass `
    -File (Join-Path $releaseDirectory 'scripts/check.ps1')
if ($LASTEXITCODE -ne 0) { throw 'Release package/Windows checks failed.' }
$manifest = Get-Content -LiteralPath (Join-Path $releaseDirectory 'release-manifest.json') -Raw | ConvertFrom-Json
foreach ($entry in $manifest.files) {
    # The desktop suite's own user manuals (HyperQDesktop/<analyzer>/Help/*.pdf) are product files.
    if ($entry.file -match '^HyperQDesktop/[^/]+/Help/[^/]+\.pdf$') { continue }
    if ($entry.file -match '(^|/)(data|logs|licenses|reports|pending-pdfs)/|(_bsp|_vis\.xml|\.ful|\.pdf|\.pdb)$' -or
        $entry.file -eq 'config/environment.json') { throw 'Unexpected private/runtime data in release.' }
}
$jarPath = Join-Path $releaseDirectory 'app/workflow-api.jar'
$jar = [IO.Compression.ZipFile]::OpenRead($jarPath)
try {
    if ($jar.GetEntry('BOOT-INF/classes/application.properties') -or
        @($jar.Entries | Where-Object FullName -match '^BOOT-INF/classes/application-local\.').Count) {
        throw 'Private application configuration leaked into the release.'
    }
    # Compare only in memory; never print this workstation's credential values.
    $localConfiguration = Join-Path $projectDirectory 'src/main/resources/application.properties'
    if (Test-Path -LiteralPath $localConfiguration) {
        $privateValues = @(Get-Content -LiteralPath $localConfiguration | ForEach-Object {
            if ($_ -match '^\s*[^#!][^=]*(password|secret-id|secret-key)\s*=\s*(.+)$' -and $Matches[2].Trim().Length -ge 8) {
                $Matches[2].Trim()
            }
        })
        foreach ($entry in $jar.Entries | Where-Object FullName -like 'BOOT-INF/classes/*') {
            $reader = [IO.StreamReader]::new($entry.Open())
            try { $contents = $reader.ReadToEnd() } finally { $reader.Dispose() }
            foreach ($value in $privateValues) {
                if ($contents.Contains($value)) { throw 'A local credential appeared in the release JAR.' }
            }
        }
        foreach ($file in Get-ChildItem -LiteralPath $releaseDirectory -Recurse -File | Where-Object Extension -in @('.txt','.json','.ps1','.cmd','.config','.properties','.yml','.yaml')) {
            $contents = [IO.File]::ReadAllText($file.FullName)
            foreach ($value in $privateValues) {
                if ($contents.Contains($value)) { throw 'A local credential appeared in a release configuration/document.' }
            }
        }
    }
} finally { $jar.Dispose() }
Write-Host 'PASS: ZIP hash, clean configuration, and no local credentials or patient/report data.'

foreach ($required in @('upload-agent.exe', 'install.cmd', 'install.ps1', 'uninstall.cmd',
    'uninstall.ps1', 'common.ps1', 'README.txt', 'USER-GUIDE.md')) {
    if (-not (Test-Path -LiteralPath (Join-Path $releaseDirectory "upload-agent/$required") -PathType Leaf)) {
        throw "Upload Agent package file missing: $required"
    }
}
$agentExecutable = Join-Path $releaseDirectory 'upload-agent/upload-agent.exe'
$agentVersion = & $agentExecutable 'version'
if ($LASTEXITCODE -ne 0 -or $agentVersion -notmatch '^\d+\.\d+\.\d+') {
    throw 'Packaged Upload Agent did not report its version.'
}
Write-Host "PASS: Upload Agent $agentVersion runs from the extracted package; installer, uninstaller, and guides are included."

$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$listener.Start()
$port = $listener.LocalEndpoint.Port
$listener.Stop()
$process = [Diagnostics.Process]::new()
$startInfo = [Diagnostics.ProcessStartInfo]::new()
$startInfo.FileName = Join-Path $releaseDirectory 'runtime/bin/java.exe'
$startInfo.WorkingDirectory = $releaseDirectory
$startInfo.UseShellExecute = $false
$startInfo.CreateNoWindow = $true
$startInfo.WindowStyle = [Diagnostics.ProcessWindowStyle]::Hidden
$startInfo.RedirectStandardOutput = $true
$startInfo.RedirectStandardError = $true
$startInfo.StandardOutputEncoding = [Text.Encoding]::UTF8
$startInfo.StandardErrorEncoding = [Text.Encoding]::UTF8
# H2 is an external verification fixture, not a deployment dependency or ZIP asset.
foreach ($argument in @("-Dloader.path=$H2Jar", '-Dfile.encoding=UTF-8',
    "-Djdk.net.unixdomain.tmpdir=$javaSocketDirectory", '-cp', $jarPath,
    'org.springframework.boot.loader.launch.PropertiesLauncher',
    '--spring.config.location=classpath:/application.yml', '--app.worker-enabled=false',
    '--spring.datasource.url=jdbc:h2:mem:release_check;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE',
    '--spring.datasource.driver-class-name=org.h2.Driver', '--spring.datasource.username=sa', '--spring.datasource.password=',
    '--app.bootstrap.username=release-tester', '--app.bootstrap.password=release-smoke-password-12345',
    '--app.cos.region=ap-guangzhou', '--app.cos.bucket=release-check-1250000000',
    '--app.cos.secret-id=offline-test-id', '--app.cos.secret-key=offline-test-key',
    '--app.work-directory=./data', '--server.address=127.0.0.1', "--server.port=$port")) {
    $startInfo.ArgumentList.Add($argument)
}
# No installed Java or developer tools are available on this process's PATH.
$startInfo.Environment['PATH'] = "$env:SystemRoot/System32;$env:SystemRoot"
foreach ($key in @($startInfo.Environment.Keys)) {
    if ($key -match '^(JAVA_HOME|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS|DB_.+|ADMIN_.+|COS_.+|DELIVERY_.+|SPRING_.+|STRESS_EXECUTABLE|REST_EXECUTABLE|WORK_DIRECTORY|PORT)$') {
        $null = $startInfo.Environment.Remove($key)
    }
}
$process.StartInfo = $startInfo
$started = $false
$stdout = $null
$stderr = $null
try {
    $started = $process.Start()
    if (-not $started) { throw 'Cannot start the bundled Java process.' }
    $stdout = $process.StandardOutput.ReadToEndAsync()
    $stderr = $process.StandardError.ReadToEndAsync()
    $deadline = [DateTime]::UtcNow.AddSeconds(60)
    $baseUrl = "http://127.0.0.1:$port"
    $page = $null
    while ([DateTime]::UtcNow -lt $deadline -and -not $process.HasExited) {
        try { $page = Invoke-WebRequest -Uri "$baseUrl/" -TimeoutSec 2; break }
        catch { [Threading.Thread]::Sleep(300) }
    }
    if (-not $page -or $page.StatusCode -ne 200 -or $page.Content -notmatch '/i18n.js') { throw 'Packaged service did not serve the login page.' }
    $translations = Invoke-WebRequest -Uri "$baseUrl/i18n.js" -TimeoutSec 5
    if ($translations.StatusCode -ne 200 -or $translations.Content -notmatch 'navigator.languages') { throw 'Packaged language resources are missing.' }
    $unauthorized = Invoke-WebRequest -Uri "$baseUrl/api/exams/recent" -TimeoutSec 5 -SkipHttpErrorCheck
    if ($unauthorized.StatusCode -ne 401) { throw 'Packaged API authentication is not enforced.' }
    $login = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/auth/token" -ContentType 'application/json' `
        -Body '{"username":"release-tester","password":"release-smoke-password-12345"}' -TimeoutSec 5
    $exams = Invoke-RestMethod -Uri "$baseUrl/api/exams/recent" -Headers @{Authorization = "Bearer $($login.accessToken)"} -TimeoutSec 5
    if ($exams.Count) { throw 'Isolated release database unexpectedly contains exams.' }
    $delivery = Invoke-RestMethod -Uri "$baseUrl/api/deliveries" -Headers @{Authorization = "Bearer $($login.accessToken)"} -TimeoutSec 5
    if ($delivery.enabled -or $delivery.waiting -ne 0 -or $delivery.retrying -ne 0 -or $delivery.recent.Count) {
        throw 'Isolated release delivery state is not empty and disabled.'
    }
    $null = Invoke-WebRequest -Method Post -Uri "$baseUrl/api/auth/logout" -Headers @{Authorization = "Bearer $($login.accessToken)"} -TimeoutSec 5
    Write-Host 'PASS: bundled Java HTTP startup, migrations, login/logout, API authorization, exam delivery API, and language resources with a restricted PATH and isolated H2 database.'
} finally {
    if ($started) {
        if (-not $process.HasExited) { $process.Kill($true); $process.WaitForExit() }
        [IO.File]::WriteAllText((Join-Path $verificationDirectory 'service.log'),
            ($stdout.GetAwaiter().GetResult() + $stderr.GetAwaiter().GetResult()), [Text.Encoding]::UTF8)
    }
    $process.Dispose()
}
Write-Host "Verified extracted release: $releaseDirectory"
