$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$projectPath = Join-Path $repoRoot 'windows\ClipBridge.App\ClipBridge.App.csproj'
$outDir = Join-Path $repoRoot 'dist\windows'

Write-Host "Publishing ClipBridge.App (Release, win-x64, framework-dependent)..."
dotnet publish $projectPath -c Release -r win-x64 --self-contained false -o $outDir

if ($LASTEXITCODE -ne 0) {
    throw "dotnet publish failed with exit code $LASTEXITCODE"
}

Write-Host "Published successfully to: $outDir"
Get-ChildItem $outDir -Filter "ClipBridge.App*" | Select-Object Name, Length
