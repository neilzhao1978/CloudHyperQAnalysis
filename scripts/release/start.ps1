. (Join-Path $PSScriptRoot 'common.ps1')
try {
    Test-ReleaseRequirements
    Import-ReleaseEnvironment
    Push-Location $releaseDirectory
    try {
        New-Item -ItemType Directory -Force -Path 'logs' | Out-Null
        $servicePort = if ($env:PORT) { $env:PORT } else { '8080' }
        Write-Host "Starting HyperQ Analysis at http://localhost:$servicePort/"
        Write-Host 'Uses the bundled Java runtime. Press Ctrl+C to stop. Logs: logs/service.log'
        & (Join-Path $releaseDirectory 'runtime/bin/java.exe') '-Dfile.encoding=UTF-8' '-jar' `
            (Join-Path $releaseDirectory 'app/workflow-api.jar') `
            '--spring.config.location=classpath:/application.yml' '--logging.file.name=./logs/service.log'
        exit $LASTEXITCODE
    } finally { Pop-Location }
} catch {
    Write-Host "Cannot start: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
