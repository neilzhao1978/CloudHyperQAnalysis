$ErrorActionPreference = 'Stop'
$releaseDirectory = Split-Path $PSScriptRoot -Parent

function Get-ReleaseJavaSocketDirectory {
    # Avoid selector wakeup socket failures observed with the Windows system TEMP folder.
    $directory = Join-Path $releaseDirectory 'data/java-sockets'
    [IO.Directory]::CreateDirectory($directory) | Out-Null
    return $directory
}

function Test-ReleaseRequirements {
    if (-not [Environment]::Is64BitOperatingSystem -or [Environment]::OSVersion.Version.Major -lt 10) {
        throw 'This package requires 64-bit Windows 10/11 or Windows Server 2016 or newer.'
    }
    foreach ($relative in @(
        'runtime/bin/java.exe', 'app/workflow-api.jar',
        'executables/stress/bin/HyperQAnalysisCli.exe',
        'executables/stress/bin/HyperQReportCli.exe',
        'executables/stress/bin/HyperQAnalysis.exe',
        'executables/stress/bin/vcruntime140.dll',
        'executables/stress/bin/msvcp140.dll',
        'executables/stress/bin/Templates/Sprint_template.xlsx',
        'executables/stress/config/bsp.properties',
        'executables/rest/bin/HyperQAnalysisRestCli.exe',
        'executables/rest/bin/HyperQReportRestCli.exe',
        'executables/rest/bin/HyperQAnalysisRest.exe',
        'executables/rest/bin/vcruntime140.dll',
        'executables/rest/bin/msvcp140.dll',
        'executables/rest/bin/msvcr100.dll',
        'executables/rest/bin/Templates/Rprint_template.xlsx',
        'executables/rest/config/bsp.properties'
    )) {
        if (-not (Test-Path -LiteralPath (Join-Path $releaseDirectory $relative) -PathType Leaf)) {
            throw "Package file missing: $relative. Extract the entire ZIP before starting."
        }
    }
    $framework = Get-ItemProperty -LiteralPath 'HKLM:\SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full' -ErrorAction SilentlyContinue
    if (-not $framework -or $framework.Release -lt 528040) {
        throw 'The analyzers require Windows .NET Framework 4.8 or newer. Install it from Microsoft before starting.'
    }
    $spooler = Get-Service -Name Spooler -ErrorAction SilentlyContinue
    if (-not $spooler -or $spooler.Status -ne 'Running') {
        throw 'Windows Print Spooler must be running for PDF generation. Start it in Windows Services.'
    }
    $printer = Get-CimInstance -ClassName Win32_Printer -Filter "Name = 'Microsoft Print to PDF'"
    if (-not $printer) {
        throw 'Enable Microsoft Print to PDF in Windows Features before starting. Its printer must be named Microsoft Print to PDF.'
    }
}

function Import-ReleaseEnvironment {
    $allowed = @('DB_URL', 'DB_USER', 'DB_PASSWORD', 'ADMIN_USERNAME', 'ADMIN_PASSWORD',
        'COS_REGION', 'COS_BUCKET', 'COS_SECRET_ID', 'COS_SECRET_KEY', 'COS_PREFIX',
        'PORT', 'WORK_DIRECTORY', 'STRESS_EXECUTABLE', 'REST_EXECUTABLE', 'DELIVERY_ENDPOINT', 'DELIVERY_TOKEN')
    $configuration = Join-Path $releaseDirectory 'config/environment.json'
    if (Test-Path -LiteralPath $configuration -PathType Leaf) {
        try { $settings = Get-Content -LiteralPath $configuration -Raw -Encoding UTF8 | ConvertFrom-Json }
        catch { throw 'Cannot read config/environment.json. Use valid JSON and double backslashes in Windows paths.' }
        if ($null -eq $settings -or $settings -isnot [pscustomobject]) {
            throw 'config/environment.json must contain a JSON object.'
        }
        foreach ($setting in $settings.PSObject.Properties) {
            if ($setting.Name -notin $allowed) { throw "Unknown environment setting: $($setting.Name)" }
            if ($setting.Value -isnot [string]) { throw "Environment setting must be a JSON string: $($setting.Name)" }
            # Deployment environment wins over the optional local configuration file.
            if (-not [Environment]::GetEnvironmentVariable($setting.Name, 'Process') -and $setting.Value) {
                [Environment]::SetEnvironmentVariable($setting.Name, $setting.Value, 'Process')
            }
        }
    }
    $required = @('DB_URL', 'DB_USER', 'DB_PASSWORD', 'ADMIN_USERNAME', 'ADMIN_PASSWORD',
        'COS_REGION', 'COS_BUCKET', 'COS_SECRET_ID', 'COS_SECRET_KEY')
    $missing = @($required | Where-Object {
        [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($_, 'Process'))
    })
    if ($missing.Count) {
        throw "Configure these environment variables: $($missing -join ', '). You can copy config/environment.example.json to config/environment.json and fill in the values."
    }
    if ($env:ADMIN_PASSWORD.Length -lt 12 -or $env:ADMIN_PASSWORD.Length -gt 100) {
        throw 'ADMIN_PASSWORD must contain 12-100 characters.'
    }
    if ($env:PORT -and ($env:PORT -notmatch '^\d{1,5}$' -or [int]$env:PORT -lt 1 -or [int]$env:PORT -gt 65535)) {
        throw 'PORT must be a number from 1 to 65535.'
    }
}
