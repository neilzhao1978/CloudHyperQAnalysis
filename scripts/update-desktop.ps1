param(
    # The packaged desktop suite: the "HyperBio HyperQ Analyzer" folder of a HyperQDesktop release package.
    # Default: that folder in the newest HyperQ-*-Release-x64 package of the sibling HyperQDesktop checkout.
    [string]$Source
)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
$destination = Join-Path $projectDirectory 'HyperQDesktop'

if (-not $Source) {
    $packageRoot = Join-Path (Split-Path $projectDirectory -Parent) 'HyperQDesktop/package'
    $newest = Get-ChildItem -LiteralPath $packageRoot -Directory -Filter 'HyperQ-*-Release-x64' -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $newest) { throw "No HyperQ-*-Release-x64 package found in $packageRoot. Pass -Source." }
    $Source = Join-Path $newest.FullName 'HyperBio HyperQ Analyzer'
}
$Source = (Get-Item -LiteralPath $Source).FullName
foreach ($required in @(
    'Analyzer Stress/bin/HyperQAnalysisCli.exe', 'Analyzer Stress/bin/HyperQReportCli.exe',
    'Analyzer Stress/bin/HyperQReportCli.exe.config', 'Analyzer Stress/bin/PrintPlugin.dll',
    'Analyzer Stress/bin/Templates/Sprint_template.xlsx', 'Analyzer Stress/bin/Resources/Resources.cn.lang',
    'Analyzer Stress/Config/bsp.properties',
    'Analyzer Rest/bin/HyperQAnalysisRestCli.exe', 'Analyzer Rest/bin/HyperQReportRestCli.exe',
    'Analyzer Rest/bin/HyperQReportRestCli.exe.config', 'Analyzer Rest/bin/PrintPlugin.dll',
    'Analyzer Rest/bin/Templates/Rprint_template.xlsx', 'Analyzer Rest/bin/Resources/Resources.cn.lang',
    'Analyzer Rest/Config/bsp.properties')) {
    if (-not (Test-Path -LiteralPath (Join-Path $Source $required) -PathType Leaf)) {
        throw "Not a complete HyperQ desktop package: missing $required in $Source"
    }
}

# Copy into a staging folder first, so a failed copy leaves the current folder in place.
$staging = Join-Path $projectDirectory "target/desktop-staging-$([Guid]::NewGuid())"
New-Item -ItemType Directory -Force -Path $staging | Out-Null
$copied = 0
try {
    foreach ($sourceFile in Get-ChildItem -LiteralPath $Source -Recurse -File -Force) {
        $relative = [IO.Path]::GetRelativePath($Source, $sourceFile.FullName)
        # Never bring runtime data from a used installation: logs, licences, recordings, results.
        if ($relative -match '(^|[\\/])(log|logs|licenses)[\\/]') { continue }
        if ($relative -match '(^|[\\/])reports?[\\/]' -and $sourceFile.Name -ne '.gitkeep') { continue }
        if ($relative -match '(_bsp|_vis\.xml|\.ful|\.dat|\.lic|\.v2c|\.c2v|user\.db)$') { continue }
        $target = Join-Path $staging $relative
        New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
        Copy-Item -LiteralPath $sourceFile.FullName -Destination $target
        if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne
                (Get-FileHash -LiteralPath $sourceFile.FullName -Algorithm SHA256).Hash) {
            throw "Copy checksum mismatch: $relative"
        }
        $copied++
    }
    if (Test-Path -LiteralPath $destination) { Remove-Item -LiteralPath $destination -Recurse -Force }
    Move-Item -LiteralPath $staging -Destination $destination
} finally {
    if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging -Recurse -Force }
}
Write-Host "Replaced HyperQDesktop with $copied files from $Source"
