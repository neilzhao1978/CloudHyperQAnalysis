. (Join-Path $PSScriptRoot 'common.ps1')
try {
    Test-ReleaseRequirements
    $manifest = Get-Content -LiteralPath (Join-Path $releaseDirectory 'release-manifest.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $rootPrefix = [IO.Path]::GetFullPath($releaseDirectory).TrimEnd('\') + '\'
    # Windows PowerShell and the .NET Framework analyzers cannot open paths of 260+ characters
    # unless long paths are enabled; the desktop suite nests files about 100 characters deep.
    $longest = ($manifest.files | ForEach-Object { $_.file.Length } | Measure-Object -Maximum).Maximum
    if ($rootPrefix.Length + $longest -ge 260) {
        throw "The package folder path is too long ($($rootPrefix.Length) characters). Extract the ZIP to a shorter folder, such as D:\HyperQAnalysis, so file paths stay under 260 characters."
    }
    foreach ($entry in $manifest.files) {
        $file = [IO.Path]::GetFullPath((Join-Path $releaseDirectory $entry.file))
        if (-not $file.StartsWith($rootPrefix, [StringComparison]::OrdinalIgnoreCase) -or
            -not (Test-Path -LiteralPath $file -PathType Leaf) -or
            (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $entry.sha256) {
            throw "Package checksum mismatch: $($entry.file). Extract a fresh copy of the release ZIP."
        }
    }
    & (Join-Path $releaseDirectory 'runtime/bin/java.exe') '-version'
    if ($LASTEXITCODE -ne 0) { throw 'The bundled Java runtime could not start.' }
    Write-Host "PASS: $($manifest.files.Count) package checksums, bundled Java, .NET Framework, Print Spooler, and Microsoft Print to PDF."
    Write-Host 'Database/COS connectivity must also be available when processing recordings.'
    exit 0
} catch {
    Write-Host "Check failed: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
