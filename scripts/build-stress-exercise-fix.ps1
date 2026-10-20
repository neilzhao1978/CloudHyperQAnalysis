param(
    [string]$StressSource = 'E:\git\StressILSpy',
    [string]$BaseRef = 'cc58a55',
    [string]$MsBuild = 'C:\Program Files\Microsoft Visual Studio\2022\Community\MSBuild\Current\Bin\MSBuild.exe'
)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
$snapshot = Join-Path $projectDirectory "target/stress-exercise-fix-$([Guid]::NewGuid())"
$bundle = Join-Path $projectDirectory 'executables/stress'
$output = Join-Path $snapshot 'bin/x86/Debug/net48'

# Isolate this fix from unrelated edits or dependencies in the source checkout.
& git -C $StressSource worktree add --detach $snapshot $BaseRef
if ($LASTEXITCODE -ne 0) { throw 'Cannot create the isolated Stress source snapshot.' }
& git -C $snapshot apply (Join-Path $PSScriptRoot 'analyzer-patches/stress-exercise-window.patch')
if ($LASTEXITCODE -ne 0) { throw "Patch could not be applied in $snapshot" }
New-Item -ItemType Directory -Force -Path $output | Out-Null
Copy-Item -Path (Join-Path $bundle 'bin/*') -Destination $output -Recurse -Force
Copy-Item -LiteralPath (Join-Path $bundle 'config') -Destination (Join-Path $snapshot 'bin/x86/Debug/Config') -Recurse

# The CLI compiles shared GUI sources. Rebuild that CLI using the exact packaged
# dependencies, rather than building newer/unrelated projects in the solution.
$projectFile = Join-Path $snapshot 'HyperQAnalysisCli/HyperQAnalysisCli.csproj'
[xml]$project = Get-Content -LiteralPath $projectFile -Raw
foreach ($reference in @($project.SelectNodes('//ProjectReference'))) {
    $assemblyName = [IO.Path]::GetFileNameWithoutExtension($reference.Include)
    $dependency = Join-Path $bundle "bin/$assemblyName.dll"
    if (-not (Test-Path -LiteralPath $dependency -PathType Leaf)) { throw "Packaged dependency missing: $assemblyName" }
    $replacement = $project.CreateElement('Reference')
    $replacement.SetAttribute('Include', $assemblyName)
    $hint = $project.CreateElement('HintPath')
    $hint.InnerText = $dependency
    $replacement.AppendChild($hint) | Out-Null
    $reference.ParentNode.ReplaceChild($replacement, $reference) | Out-Null
}
$project.Save($projectFile)
& $MsBuild $projectFile /restore /t:Rebuild /p:Configuration=Debug /p:Platform=x86 /nologo /verbosity:minimal
if ($LASTEXITCODE -ne 0) { throw "CLI build failed in $snapshot" }

# A dependency rebuild would invalidate this narrowly scoped bundle refresh.
foreach ($asset in Get-ChildItem -LiteralPath $output -Recurse -File) {
    $relative = [IO.Path]::GetRelativePath($output, $asset.FullName)
    if ($relative -in @('HyperQAnalysisCli.exe', 'HyperQAnalysisCli.pdb')) { continue }
    $baseline = Join-Path $bundle "bin/$relative"
    if (-not (Test-Path -LiteralPath $baseline) -or
        (Get-FileHash -LiteralPath $baseline).Hash -ne (Get-FileHash -LiteralPath $asset.FullName).Hash) {
        throw "Unexpected dependency change: $relative. The packaged bundle was not refreshed."
    }
}
Write-Host "Built patched CLI in $snapshot"
Write-Host "Refresh after validation: ./scripts/copy-analyzers.ps1 -PackageType stress -StressSource '$snapshot'"
Write-Host 'The detached source snapshot is retained for review; the original source checkout is unchanged.'
