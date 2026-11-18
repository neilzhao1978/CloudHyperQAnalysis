param([string]$JdkDirectory, [string]$VcRuntimeDirectory, [string]$LegacyRuntimeDirectory, [switch]$SkipTests)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
Add-Type -AssemblyName System.IO.Compression.FileSystem

if (-not $JdkDirectory) {
    $jdk = Get-ChildItem -LiteralPath (Join-Path $projectDirectory '.tools') -Directory -Filter 'jdk-27*' -ErrorAction SilentlyContinue |
        Select-Object -First 1
    $JdkDirectory = if ($jdk) { $jdk.FullName } else { $env:JAVA_HOME }
}
if (-not $JdkDirectory -or -not (Test-Path -LiteralPath (Join-Path $JdkDirectory 'bin/jlink.exe'))) {
    throw 'Building requires a Windows x64 JDK 27 with jlink. Use -JdkDirectory or JAVA_HOME.'
}
$JdkDirectory = (Get-Item -LiteralPath $JdkDirectory).FullName
$jdkMetadata = Get-Content -LiteralPath (Join-Path $JdkDirectory 'release') -Raw
if ($jdkMetadata -notmatch '(?m)^JAVA_VERSION="27(?:[.+-][^"]*)?"' -or
    $jdkMetadata -notmatch '(?m)^OS_ARCH="(x86_64|amd64)"' -or $jdkMetadata -notmatch '(?m)^OS_NAME="Windows"') {
    throw 'The release runtime must be built from a Windows x64 JDK 27.'
}
[xml]$pom = Get-Content -LiteralPath (Join-Path $projectDirectory 'pom.xml') -Raw
$version = $pom.project.version -replace '-SNAPSHOT$', ''
if ($version -notmatch '^\d+\.\d+\.\d+(?:[.-][A-Za-z0-9.-]+)?$') { throw 'Unexpected application version.' }
$packageName = "HyperQAnalysis-$version-windows-x64"
$releaseOutput = Join-Path $projectDirectory 'target/releases'
$buildLog = Join-Path $projectDirectory 'target/release-build.log'
$stagingDirectory = Join-Path $projectDirectory "target/release-staging/$([Guid]::NewGuid())/$packageName"
New-Item -ItemType Directory -Force -Path $releaseOutput, $stagingDirectory | Out-Null

Push-Location $projectDirectory
try {
    # This profile builds in an isolated directory and excludes private local properties.
    Write-Host $(if ($SkipTests) { 'Building the release JAR without tests (private development configuration excluded)...' }
        else { 'Building and testing the release JAR (private development configuration excluded)...' })
    $previousJavaHome = $env:JAVA_HOME
    try {
        $env:JAVA_HOME = $JdkDirectory
        $mavenArguments = @('-B', '-ntp', '-Prelease')
        if ($SkipTests) {
            $mavenArguments += @('-Dmaven.test.skip=true', 'clean', 'package')
        } else {
            $testSocketDirectory = Join-Path $projectDirectory 'target/java-sockets'
            [IO.Directory]::CreateDirectory($testSocketDirectory) | Out-Null
            $mavenArguments += @("-DargLine=-Djdk.net.unixdomain.tmpdir=`"$testSocketDirectory`"", 'clean', 'verify')
        }
        & mvn.cmd @mavenArguments *> $buildLog
        if ($LASTEXITCODE -ne 0) { throw "Release build failed. See $buildLog" }
    } finally { $env:JAVA_HOME = $previousJavaHome }
    $jarPath = Join-Path $projectDirectory "target/release-build/workflow-api-$($pom.project.version).jar"
    $jar = [IO.Compression.ZipFile]::OpenRead($jarPath)
    try {
        $privateEntries = @($jar.Entries | Where-Object {
            $_.FullName -match '^BOOT-INF/classes/(application\.properties|application-local\.[^/]+)$'
        })
        if ($privateEntries.Count) { throw 'Private development configuration was included in the release JAR.' }
        if (-not $jar.GetEntry('BOOT-INF/classes/application.yml')) { throw 'Release application configuration is missing.' }
    } finally { $jar.Dispose() }
    New-Item -ItemType Directory -Path (Join-Path $stagingDirectory 'app') | Out-Null
    Copy-Item -LiteralPath $jarPath -Destination (Join-Path $stagingDirectory 'app/workflow-api.jar')

    Write-Host $(if ($SkipTests) { 'Packaging the Windows Upload Agent without tests...' }
        else { 'Testing and packaging the Windows Upload Agent...' })
    if (-not $SkipTests) {
        Push-Location (Join-Path $projectDirectory 'upload-agent')
        try {
            & go test './...'
            if ($LASTEXITCODE -ne 0) { throw 'Upload Agent tests failed.' }
        } finally { Pop-Location }
    }
    $agentOutput = Join-Path $projectDirectory "target/release-agent-build/$([Guid]::NewGuid())"
    & (Join-Path $projectDirectory 'upload-agent/installer/build-package.ps1') -Output $agentOutput
    $agentArchives = @(Get-ChildItem -LiteralPath $agentOutput -File -Filter 'HyperQUploadAgent-*-windows-x64.zip')
    if ($agentArchives.Count -ne 1) { throw 'Expected one Upload Agent installer package.' }
    $agentArchive = $agentArchives[0]
    $agentExtracted = Join-Path $agentOutput 'extracted'
    [IO.Compression.ZipFile]::ExtractToDirectory($agentArchive.FullName, $agentExtracted)
    Copy-Item -LiteralPath (Join-Path $agentExtracted $agentArchive.BaseName) `
        -Destination (Join-Path $stagingDirectory 'upload-agent') -Recurse
    Copy-Item -LiteralPath (Join-Path $projectDirectory 'docs/upload-agent-guide.md') `
        -Destination (Join-Path $stagingDirectory 'upload-agent/USER-GUIDE.md')

    Write-Host 'Building the bundled Java runtime...'
    $runtimeDirectory = Join-Path $stagingDirectory 'runtime'
    # Modern JDKs can link from their runtime image instead of shipping jmods.
    $modules = @(& (Join-Path $JdkDirectory 'bin/java.exe') '--list-modules')
    if ($LASTEXITCODE -ne 0 -or -not $modules.Count) { throw 'Cannot inspect the Java runtime modules.' }
    $moduleNames = ($modules | ForEach-Object { ($_ -split '@')[0] } |
        Where-Object { $_ -notin @('jdk.jlink', 'jdk.jpackage') }) -join ','
    & (Join-Path $JdkDirectory 'bin/jlink.exe') '--add-modules' $moduleNames `
        '--strip-debug' '--no-header-files' '--no-man-pages' '--compress=zip-6' '--output' $runtimeDirectory
    if ($LASTEXITCODE -ne 0) { throw 'Java runtime creation failed.' }
    Copy-Item -LiteralPath (Join-Path $JdkDirectory 'NOTICE') -Destination $runtimeDirectory

    Write-Host 'Verifying and packaging the Windows analyzer bundles...'
    $analyzerManifest = @(Get-Content -LiteralPath 'executables/manifest.json' -Raw | ConvertFrom-Json)
    $rootPrefix = $projectDirectory.TrimEnd('\') + '\'
    foreach ($entry in $analyzerManifest) {
        if ($entry.file -notmatch '^executables/(stress|rest)/(bin|config)/') {
            throw "Unexpected analyzer manifest path: $($entry.file)"
        }
        # Copy only declared bundle assets, never whole live executable directories.
        if ($entry.file -match '/(log|logs|reports|licenses)/|/log[^/]*\.txt$|\.(pdb|cs|xml|dylib)$') { continue }
        if ($entry.file -match '(_bsp|_vis\.xml|\.ful|\.pdf|\.zip|\.lic|\.v2c|\.c2v)$' -or
            ($entry.file -match '\.xlsx$' -and $entry.file -notmatch '/Templates/')) {
            throw 'Recording, report, or license data appeared in the analyzer manifest.'
        }
        $sourceFile = [IO.Path]::GetFullPath((Join-Path $projectDirectory $entry.file))
        if (-not $sourceFile.StartsWith($rootPrefix, [StringComparison]::OrdinalIgnoreCase)) { throw 'Analyzer path is outside the project.' }
        if (-not (Test-Path -LiteralPath $sourceFile -PathType Leaf) -or
            (Get-FileHash -LiteralPath $sourceFile -Algorithm SHA256).Hash -ne $entry.sha256) {
            throw "Analyzer checksum mismatch: $($entry.file). Refresh using scripts/copy-analyzers.ps1."
        }
        $destination = Join-Path $stagingDirectory $entry.file
        New-Item -ItemType Directory -Force -Path (Split-Path $destination -Parent) | Out-Null
        Copy-Item -LiteralPath $sourceFile -Destination $destination
        if ($entry.file -match '/config/bsp\.properties$') {
            # CLI inputs and report destinations are explicit; remove this workstation's GUI defaults.
            $properties = [IO.File]::ReadAllText($destination)
            $properties = [regex]::Replace($properties, '(?m)^FILES_DIRECTORY[^\r\n]*', 'FILES_DIRECTORY .')
            $properties = [regex]::Replace($properties, '(?m)^PDF_DIRECTORY[^\r\n]*', 'PDF_DIRECTORY .')
            [IO.File]::WriteAllText($destination, $properties, [Text.UTF8Encoding]::new($false))
        }
    }
    foreach ($product in @(
        @{ Type = 'stress'; Analysis = 'HyperQAnalysisCli.exe'; Report = 'HyperQReportCli.exe'; Gui = 'HyperQAnalysis.exe'; Template = 'Sprint_template.xlsx' },
        @{ Type = 'rest'; Analysis = 'HyperQAnalysisRestCli.exe'; Report = 'HyperQReportRestCli.exe'; Gui = 'HyperQAnalysisRest.exe'; Template = 'Rprint_template.xlsx' }
    )) {
        foreach ($required in @($product.Analysis, "$($product.Analysis).config", $product.Report,
            "$($product.Report).config", $product.Gui, 'PrintPlugin.dll', 'BSP_Engine_Algorithm.dll',
            "Templates/$($product.Template)", 'Resources/Resources.cn.lang', '../config/bsp.properties')) {
            if (-not (Test-Path -LiteralPath (Join-Path $stagingDirectory "executables/$($product.Type)/bin/$required") -PathType Leaf)) {
                throw "Incomplete $($product.Type) runtime bundle: $required"
            }
        }
    }

    & (Join-Path $PSScriptRoot 'copy-analyzers.ps1') -RuntimeOnly -RuntimeDestination $stagingDirectory `
        -VcRuntimeDirectory $VcRuntimeDirectory -LegacyRuntimeDirectory $LegacyRuntimeDirectory

    $launcherSource = Join-Path $PSScriptRoot 'release'
    New-Item -ItemType Directory -Path (Join-Path $stagingDirectory 'scripts'), (Join-Path $stagingDirectory 'config') | Out-Null
    foreach ($script in @('common.ps1', 'start.ps1', 'check.ps1')) {
        Copy-Item -LiteralPath (Join-Path $launcherSource $script) -Destination (Join-Path $stagingDirectory 'scripts')
    }
    foreach ($document in @('start.cmd', 'check.cmd', 'README.txt')) {
        Copy-Item -LiteralPath (Join-Path $launcherSource $document) -Destination $stagingDirectory
    }
    Copy-Item -LiteralPath (Join-Path $launcherSource 'environment.example.json') -Destination (Join-Path $stagingDirectory 'config')
    $fileManifest = @(Get-ChildItem -LiteralPath $stagingDirectory -Recurse -File | Sort-Object FullName | ForEach-Object {
        [pscustomobject]@{
            file = [IO.Path]::GetRelativePath($stagingDirectory, $_.FullName).Replace('\', '/')
            bytes = $_.Length
            sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
        }
    })
    $manifest = [pscustomobject]@{
        name = $packageName
        version = $version
        builtAt = [DateTimeOffset]::UtcNow.ToString('o')
        testsSkipped = [bool]$SkipTests
        javaVersion = '27'
        architecture = 'windows-x64 (analyzers: x86)'
        files = $fileManifest
    }
    [IO.File]::WriteAllText((Join-Path $stagingDirectory 'release-manifest.json'),
        ($manifest | ConvertTo-Json -Depth 5), [Text.UTF8Encoding]::new($false))
    $archivePath = Join-Path $releaseOutput "$packageName-$(Get-Date -Format 'yyyyMMdd-HHmmss').zip"
    [IO.Compression.ZipFile]::CreateFromDirectory((Split-Path $stagingDirectory -Parent), $archivePath,
        [IO.Compression.CompressionLevel]::Optimal, $false)
    $archiveHash = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash
    [IO.File]::WriteAllText("$archivePath.sha256", "$archiveHash  $([IO.Path]::GetFileName($archivePath))`r`n", [Text.Encoding]::ASCII)
    Write-Host "Release ZIP: $archivePath"
    Write-Host "Package files: $($fileManifest.Count); ZIP size: $([Math]::Round((Get-Item -LiteralPath $archivePath).Length / 1MB, 1)) MB"
    Write-Host "Unpacked release: $stagingDirectory"
    Write-Host 'Java/Maven/Excel are not required on the destination. Windows .NET Framework, Print to PDF, licensing, MySQL, and COS remain necessary.'
} finally { Pop-Location }
