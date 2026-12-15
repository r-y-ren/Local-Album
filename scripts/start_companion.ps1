<#
.SYNOPSIS
Launch LocalAlbum PC Companion natively on Windows (PowerShell).
#>
param(
  [Parameter(ValueFromRemainingArguments = $true)]
  [string[]]$ExtraArgs
)

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $RepoRoot

$env:PYTHONUTF8 = "1"
$env:PYTHONIOENCODING = "utf-8"

# Activate local virtual environment if present
$VenvCandidates = @(
  (Join-Path $RepoRoot ".venv\Scripts\python.exe"),
  (Join-Path $RepoRoot "venv\Scripts\python.exe"),
  (Join-Path $RepoRoot "pc_scanner\.venv\Scripts\python.exe")
)
$PythonExe = $null
foreach ($cand in $VenvCandidates) {
  if (Test-Path $cand) {
    $PythonExe = $cand
    break
  }
}
if (-not $PythonExe) {
  $cmd = Get-Command python -ErrorAction SilentlyContinue
  if (-not $cmd) { $cmd = Get-Command py -ErrorAction SilentlyContinue }
  if (-not $cmd) {
    Write-Error "未找到 Python 解释器，请先安装 Python 3.10+ 或创建 .venv。"
    exit 1
  }
  $PythonExe = $cmd.Source
}

# Surface common CUDA & ffmpeg paths before Python starts
if ($env:CUDA_PATH -and (Test-Path (Join-Path $env:CUDA_PATH "bin"))) {
  $env:PATH = "$(Join-Path $env:CUDA_PATH 'bin');$env:PATH"
}
foreach ($ffDir in @("C:\ffmpeg\bin", "C:\Program Files\ffmpeg\bin", "$env:USERPROFILE\scoop\shims")) {
  if (Test-Path $ffDir) {
    $env:PATH = "$ffDir;$env:PATH"
  }
}

Write-Host "[LocalAlbum] 使用 Python: $PythonExe"
& $PythonExe (Join-Path $RepoRoot "LocalAlbum.py") @ExtraArgs
exit $LASTEXITCODE
