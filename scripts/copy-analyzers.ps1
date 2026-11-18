param(
    [string]$StressSource = 'E:\git\StressILSpy',
    [string]$RestSource = 'E:\git\RestILSpy',
    [ValidateSet('all', 'stress', 'rest')][string]$PackageType = 'all',
    [switch]$RefreshManifest,
    [switch]$RefreshConfigHashes,
    [switch]$RuntimeOnly,
    [string]$RuntimeDestination,
    [string]$VcRuntimeDirectory,
    [string]$LegacyRuntimeDirectory
)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
if ($RefreshConfigHashes -and -not $RefreshManifest) {
    throw 'RefreshConfigHashes requires RefreshManifest.'
}
if ($RefreshManifest) {
    $manifestPath = Join-Path $projectDirectory 'executables/manifest.json'
    $manifestEntries = @(Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json)
    $retainedEntries = @($manifestEntries | Where-Object { $_.file -notmatch '(^|/)log[^/]*\.txt$' })
    foreach ($entry in $retainedEntries) {
        $assetPath = Join-Path $projectDirectory $entry.file
        $assetHash = (Get-FileHash -LiteralPath $assetPath -Algorithm SHA256).Hash
        if ($RefreshConfigHashes -and $entry.file -match '^executables/(stress|rest)/config/bsp\.properties$') {
            $entry.bytes = (Get-Item -LiteralPath $assetPath).Length
            $entry.sha256 = $assetHash
        }
        if ($assetHash -ne $entry.sha256) {
            throw "Analyzer checksum mismatch: $($entry.file). Refresh the bundles from their source builds."
        }
    }
    $retainedEntries | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $manifestPath -Encoding utf8
    Write-Host "Verified $($retainedEntries.Count) analyzer assets; removed $($manifestEntries.Count - $retainedEntries.Count) runtime log entries."
    return
}
if ($RuntimeOnly) {
    if (-not $RuntimeDestination) { throw 'RuntimeOnly requires an explicit RuntimeDestination.' }
    if (-not $VcRuntimeDirectory) {
        $candidates = @(foreach ($installationRoot in @($env:ProgramFiles, ${env:ProgramFiles(x86)})) {
            Get-ChildItem -Path "$installationRoot/Microsoft Visual Studio/*/*/VC/Redist/MSVC/*/x86/Microsoft.VC*.CRT" `
                -Directory -ErrorAction SilentlyContinue
        })
        $selected = $candidates | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'vcruntime140.dll') } |
            Sort-Object { [version]$_.Parent.Parent.Name } -Descending | Select-Object -First 1
        if ($selected) { $VcRuntimeDirectory = $selected.FullName }
    }
    if (-not $VcRuntimeDirectory -or -not (Test-Path -LiteralPath (Join-Path $VcRuntimeDirectory 'msvcp140.dll'))) {
        throw 'Provide VcRuntimeDirectory pointing to the Microsoft Visual C++ x86 redistributable CRT directory.'
    }
    if (-not $LegacyRuntimeDirectory) { $LegacyRuntimeDirectory = Join-Path $env:SystemRoot 'SysWOW64' }
    $legacyRuntime = Get-Item -LiteralPath (Join-Path $LegacyRuntimeDirectory 'msvcr100.dll')
    $runtimeFiles = @(Get-ChildItem -LiteralPath $VcRuntimeDirectory -File -Filter '*.dll') + @($legacyRuntime)
    foreach ($runtimeFile in $runtimeFiles) {
        $signature = Get-AuthenticodeSignature -LiteralPath $runtimeFile.FullName
        if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Subject -notmatch 'O=Microsoft Corporation') {
            throw "Native runtime must have a valid Microsoft signature: $($runtimeFile.Name)"
        }
        $reader = [IO.BinaryReader]::new([IO.File]::OpenRead($runtimeFile.FullName))
        try {
            $reader.BaseStream.Position = 0x3c
            $peOffset = $reader.ReadInt32()
            $reader.BaseStream.Position = $peOffset
            if ($reader.ReadUInt32() -ne 0x00004550 -or $reader.ReadUInt16() -ne 0x014c) {
                throw "Native runtime must be an x86 Windows DLL: $($runtimeFile.Name)"
            }
        } finally { $reader.Dispose() }
        foreach ($type in @('stress', 'rest')) {
            $destination = Join-Path $RuntimeDestination "executables/$type/bin"
            New-Item -ItemType Directory -Force -Path $destination | Out-Null
            $copiedFile = Join-Path $destination $runtimeFile.Name
            Copy-Item -LiteralPath $runtimeFile.FullName -Destination $copiedFile -Force
            if ((Get-FileHash -LiteralPath $copiedFile -Algorithm SHA256).Hash -ne
                (Get-FileHash -LiteralPath $runtimeFile.FullName -Algorithm SHA256).Hash) { throw 'Native runtime copy checksum mismatch.' }
        }
    }
    $notice = @('Microsoft Visual C++ application-local runtime files.',
        'Copyright Microsoft Corporation. All rights reserved.',
        'VC++ redistribution information: https://learn.microsoft.com/cpp/windows/redistributing-visual-cpp-files',
        'The x86 CRT is copied from the Microsoft redistributable directory.',
        'The signed VC++ 2010 MSVCR100 runtime is required by the Rest BSPAccess library.', '')
    $notice += $runtimeFiles | ForEach-Object { "$($_.Name): $($_.VersionInfo.FileVersion)" }
    [IO.File]::WriteAllLines((Join-Path $RuntimeDestination 'native-runtime-notices.txt'), $notice, [Text.Encoding]::UTF8)
    Write-Host "Added $($runtimeFiles.Count) signed x86 Microsoft runtime DLLs beside each analyzer (no runtime installer needed)."
    return
}
$manifest = @()
$previousManifest = @(Get-Content -LiteralPath (Join-Path $projectDirectory 'executables/manifest.json') -Raw | ConvertFrom-Json)
if ($PackageType -ne 'all') {
    $manifest = @($previousManifest | Where-Object { $_.package -ne $PackageType })
}
foreach ($package in @(
    @{ Type = 'stress'; Root = $StressSource; Exe = 'HyperQAnalysisCli.exe'; ReportExe = 'HyperQReportCli.exe'; GuiExe = 'HyperQAnalysis.exe'; Template = 'Sprint_template.xlsx' },
    @{ Type = 'rest'; Root = $RestSource; Exe = 'HyperQAnalysisRestCli.exe'; ReportExe = 'HyperQReportRestCli.exe'; GuiExe = 'HyperQAnalysisRest.exe'; Template = 'Rprint_template.xlsx' }
)) {
    if ($PackageType -ne 'all' -and $package.Type -ne $PackageType) { continue }
    $candidates = Get-ChildItem -LiteralPath (Join-Path $package.Root 'bin') -Recurse -File -Filter $package.Exe |
        Where-Object { $_.DirectoryName -match '\\x86\\(Debug|Release)\\net48$' } |
        Sort-Object LastWriteTime -Descending
    $selected = $candidates | Select-Object -First 1
    if (-not $selected) { throw "No built x86 .NET 4.8 analyzer found in $($package.Root)" }
    foreach ($required in @($package.ReportExe, "$($package.ReportExe).config", $package.GuiExe,
            'PrintPlugin.dll', "Templates/$($package.Template)", 'Resources/Resources.cn.lang', '../Config/bsp.properties')) {
        if (-not (Test-Path -LiteralPath (Join-Path $selected.DirectoryName $required) -PathType Leaf)) {
            throw "The newest $($package.Type) bundle is incomplete: missing $required. Build the full solution with Platform=x86 first."
        }
    }
    $destination = Join-Path $projectDirectory "executables/$($package.Type)"
    $binDestination = Join-Path $destination 'bin'
    New-Item -ItemType Directory -Force -Path $binDestination | Out-Null
    foreach ($sourceFile in Get-ChildItem -LiteralPath $selected.DirectoryName -Recurse -File) {
        $relative = [IO.Path]::GetRelativePath($selected.DirectoryName, $sourceFile.FullName)
        if ($relative -match '^(log|logs|reports|licenses)[\\/]') { continue }
        if ($relative -match '(^|[\\/])log[^\\/]*\.txt$') { continue }
        if ($relative -match '(_bsp|_vis\.xml|\.ful|\.pdf|\.zip)$') { continue }
        if ($sourceFile.Extension -eq '.xlsx' -and $relative -notmatch '^Templates[\\/]') { continue }
        $targetFile = Join-Path $binDestination $relative
        New-Item -ItemType Directory -Force -Path (Split-Path $targetFile -Parent) | Out-Null
        Copy-Item -LiteralPath $sourceFile.FullName -Destination $targetFile -Force
        $sourceHash = (Get-FileHash -LiteralPath $sourceFile.FullName -Algorithm SHA256).Hash
        if ((Get-FileHash -LiteralPath $targetFile -Algorithm SHA256).Hash -ne $sourceHash) { throw 'Copy checksum mismatch' }
        $manifest += [pscustomobject]@{ package = $package.Type; source = $sourceFile.FullName; file = [IO.Path]::GetRelativePath($projectDirectory, $targetFile).Replace('\', '/'); bytes = $sourceFile.Length; sha256 = $sourceHash }
    }
    # BSPAppSettings resolves ../config from the executable directory.
    $configSource = Join-Path (Split-Path $selected.DirectoryName -Parent) 'Config'
    foreach ($sourceFile in Get-ChildItem -LiteralPath $configSource -File) {
        $targetDirectory = Join-Path $destination 'config'
        New-Item -ItemType Directory -Force -Path $targetDirectory | Out-Null
        $targetFile = Join-Path $targetDirectory $sourceFile.Name
        Copy-Item -LiteralPath $sourceFile.FullName -Destination $targetFile -Force
        $sourceHash = (Get-FileHash -LiteralPath $sourceFile.FullName -Algorithm SHA256).Hash
        if ((Get-FileHash -LiteralPath $targetFile -Algorithm SHA256).Hash -ne $sourceHash) { throw 'Config checksum mismatch' }
        $manifest += [pscustomobject]@{ package = $package.Type; source = $sourceFile.FullName; file = [IO.Path]::GetRelativePath($projectDirectory, $targetFile).Replace('\', '/'); bytes = $sourceFile.Length; sha256 = $sourceHash }
    }
    Write-Host "Copied $($package.Type) from $($selected.DirectoryName)"
}
$positions = @{}
foreach ($entry in $previousManifest) { $positions[$entry.file] = $positions.Count }
$manifest = @($manifest | Sort-Object @{ Expression = {
    if ($positions.ContainsKey($_.file)) { $positions[$_.file] } else { [int]::MaxValue }
} }, file)
$manifest | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $projectDirectory 'executables/manifest.json') -Encoding utf8
Write-Host "Verified $($manifest.Count) executable-package files."
