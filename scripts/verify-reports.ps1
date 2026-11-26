param(
    [Parameter(Mandatory = $true)][string]$StressBsp,
    [Parameter(Mandatory = $true)][string]$RestBsp,
    [string]$BundleDirectory
)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
if (-not $BundleDirectory) { $BundleDirectory = $projectDirectory }
$BundleDirectory = (Get-Item -LiteralPath $BundleDirectory).FullName
$verificationDirectory = Join-Path $projectDirectory "target/report-verification/$([Guid]::NewGuid())"
New-Item -ItemType Directory -Path $verificationDirectory -Force | Out-Null

function Invoke-ReportCli {
    param([string]$Executable, [string[]]$Arguments, [string]$WorkingDirectory, [string]$LogPath)
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $Executable
    $startInfo.WorkingDirectory = $WorkingDirectory
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.WindowStyle = [Diagnostics.ProcessWindowStyle]::Hidden
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.StandardOutputEncoding = [Text.Encoding]::UTF8
    $startInfo.StandardErrorEncoding = [Text.Encoding]::UTF8
    foreach ($argument in $Arguments) { $startInfo.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    $started = $false
    try {
        $started = $process.Start()
        if (-not $started) { throw "Cannot start $Executable" }
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit(180000)) {
            $process.Kill($true)
            $process.WaitForExit()
            throw "Report verification timed out: $Executable"
        }
        $output = $stdout.GetAwaiter().GetResult() + $stderr.GetAwaiter().GetResult()
        [IO.File]::WriteAllText($LogPath, $output, [Text.Encoding]::UTF8)
        if ($process.ExitCode -ne 0) { throw "Report CLI exited with code $($process.ExitCode). See $LogPath" }
        return $output
    } finally {
        if ($started -and -not $process.HasExited) { $process.Kill($true) }
        $process.Dispose()
    }
}

if (-not (Get-Printer | Where-Object Name -eq 'Microsoft Print to PDF')) { throw 'Microsoft Print to PDF is not installed.' }
if ((Get-Service Spooler).Status -ne 'Running') { throw 'The Windows Print Spooler is not running.' }

if (Test-Path -LiteralPath (Join-Path $BundleDirectory 'release-manifest.json')) {
    # An extracted release: check every packaged file against its manifest.
    $manifest = (Get-Content -LiteralPath (Join-Path $BundleDirectory 'release-manifest.json') -Raw | ConvertFrom-Json).files
    foreach ($entry in $manifest) {
        $bundleFile = Join-Path $BundleDirectory $entry.file
        if (-not (Test-Path -LiteralPath $bundleFile -PathType Leaf) -or
                (Get-FileHash -LiteralPath $bundleFile -Algorithm SHA256).Hash -ne $entry.sha256) {
            throw "Release package checksum mismatch: $($entry.file)"
        }
    }
    Write-Host "Verified $($manifest.Count) release-package checksums."
} else {
    # A checkout: the desktop suite is whatever scripts/update-desktop.ps1 copied and git tracks.
    $changed = @(& git -C $BundleDirectory status --porcelain -- HyperQDesktop)
    if ($changed.Count) { Write-Warning "HyperQDesktop differs from the committed copy ($($changed.Count) paths)." }
}

foreach ($product in @(
    @{ Type = 'stress'; Folder = 'Analyzer Stress'; Bsp = $StressBsp; Exe = 'HyperQReportCli.exe'; Suffix = '-S'; Element = 'HQTrends' },
    @{ Type = 'rest'; Folder = 'Analyzer Rest'; Bsp = $RestBsp; Exe = 'HyperQReportRestCli.exe'; Suffix = '-R'; Element = 'RestHQDatas' }
)) {
    $sourceBsp = (Get-Item -LiteralPath $product.Bsp).FullName
    if (-not $sourceBsp.EndsWith('_bsp', [StringComparison]::OrdinalIgnoreCase)) { throw "Expected an _bsp file: $sourceBsp" }
    $readerSettings = [Xml.XmlReaderSettings]::new()
    $readerSettings.DtdProcessing = [Xml.DtdProcessing]::Prohibit
    $readerSettings.XmlResolver = $null
    $reader = [Xml.XmlReader]::Create($sourceBsp, $readerSettings)
    $matchesProduct = $false
    try {
        while ($reader.Read()) {
            if ($reader.NodeType -eq [Xml.XmlNodeType]::Element -and $reader.Depth -eq 1 -and $reader.Name -eq $product.Element) {
                $matchesProduct = $true
                break
            }
        }
    } finally { $reader.Dispose() }
    if (-not $matchesProduct) { throw "The selected _bsp is not a $($product.Type) result: $sourceBsp" }

    $sourceStem = $sourceBsp.Substring(0, $sourceBsp.Length - 4)
    if ($product.Type -eq 'stress' -and -not (Test-Path -LiteralPath "$sourceStem.xml")) {
        throw 'Stress verification requires the original same-stem XML to identify the device.'
    }
    $sourceHash = (Get-FileHash -LiteralPath $sourceBsp -Algorithm SHA256).Hash
    $workingDirectory = Join-Path $verificationDirectory "$($product.Type) saved test"
    New-Item -ItemType Directory -Path $workingDirectory | Out-Null
    Copy-Item -LiteralPath $sourceBsp -Destination $workingDirectory
    foreach ($extension in @('.xml', '.ful')) {
        if (Test-Path -LiteralPath "$sourceStem$extension") { Copy-Item -LiteralPath "$sourceStem$extension" -Destination $workingDirectory }
    }
    $copiedBsp = Join-Path $workingDirectory (Split-Path $sourceBsp -Leaf)
    $executable = Join-Path $BundleDirectory "HyperQDesktop/$($product.Folder)/bin/$($product.Exe)"
    $null = Invoke-ReportCli $executable @('--help') $workingDirectory (Join-Path $workingDirectory 'help.log')
    Write-Host "Generating $($product.Type) reports from a temporary saved-test copy..."
    $arguments = @('-force', '-lang', 'cn', '-out', $workingDirectory, $copiedBsp)
    $null = Invoke-ReportCli $executable $arguments $workingDirectory (Join-Path $workingDirectory 'report.log')

    $stem = [IO.Path]::GetFileName($sourceStem)
    $pdf = Join-Path $workingDirectory "$stem$($product.Suffix).pdf"
    $excel = Join-Path $workingDirectory "$stem$($product.Suffix).xlsx"
    foreach ($output in @($pdf, $excel)) {
        if (-not (Test-Path -LiteralPath $output -PathType Leaf) -or (Get-Item -LiteralPath $output).Length -eq 0) { throw "Missing or empty report: $output" }
    }
    $pdfHeader = [IO.File]::ReadAllBytes($pdf)
    if ([Text.Encoding]::ASCII.GetString($pdfHeader, 0, [Math]::Min(5, $pdfHeader.Length)) -ne '%PDF-') { throw "Invalid PDF: $pdf" }
    $workbook = [IO.Compression.ZipFile]::OpenRead($excel)
    try {
        if (-not $workbook.GetEntry('xl/workbook.xml')) { throw "Invalid Excel report: $excel" }
    } finally { $workbook.Dispose() }
    if ((Get-FileHash -LiteralPath $sourceBsp -Algorithm SHA256).Hash -ne $sourceHash -or
            (Get-FileHash -LiteralPath $copiedBsp -Algorithm SHA256).Hash -ne $sourceHash) { throw 'Report generation changed a BSP input.' }

    $pdfHash = (Get-FileHash -LiteralPath $pdf -Algorithm SHA256).Hash
    $excelHash = (Get-FileHash -LiteralPath $excel -Algorithm SHA256).Hash
    $skipOutput = Invoke-ReportCli $executable @('-lang', 'cn', '-out', $workingDirectory, $copiedBsp) $workingDirectory (Join-Path $workingDirectory 'skip.log')
    if ($skipOutput -notmatch 'SKIP \(exists\)' -or
            (Get-FileHash -LiteralPath $pdf -Algorithm SHA256).Hash -ne $pdfHash -or
            (Get-FileHash -LiteralPath $excel -Algorithm SHA256).Hash -ne $excelHash) { throw 'Existing-report skip verification failed.' }
    Write-Host "PASS: $($product.Type) PDF and Excel generated; BSP preserved; existing reports skipped."
}
Write-Host "Verification artifacts: $verificationDirectory"
